/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine.crt

import aws.sdk.kotlin.crt.CRT
import aws.sdk.kotlin.crt.CrtRuntimeException
import aws.sdk.kotlin.crt.http.HeadersBuilder
import aws.sdk.kotlin.crt.http.HttpRequestBodyStream
import aws.sdk.kotlin.crt.http.HttpStream
import aws.sdk.kotlin.crt.io.Protocol
import aws.sdk.kotlin.crt.io.Uri
import aws.sdk.kotlin.crt.io.UserInfo
import aws.smithy.kotlin.runtime.crt.ReadChannelBodyStream
import aws.smithy.kotlin.runtime.crt.SdkSourceBodyStream
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.buffer
import aws.smithy.kotlin.runtime.io.readToByteArray
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import aws.sdk.kotlin.crt.http.HttpRequest as HttpRequestCrt

private const val CONTENT_LENGTH_HEADER: String = "Content-Length"

internal val HttpRequest.uri: Uri
    get() {
        val sdkUrl = this.url
        return Uri.build {
            scheme = Protocol.createOrDefault(sdkUrl.scheme.protocolName)
            host = sdkUrl.host.toString()
            port = sdkUrl.port
            userInfo = sdkUrl
                .userInfo
                .takeIf { it.isNotEmpty }
                ?.let { UserInfo(it.userName.decoded, it.password.decoded) }
            // the rest is part of each individual request, manager only needs the host info
        }
    }

internal fun HttpRequest.toCrtRequest(callContext: CoroutineContext): aws.sdk.kotlin.crt.http.HttpRequest {
    val body = this.body
    val bodyStream = if (isChunked) {
        null
    } else {
        when (body) {
            is HttpBody.Empty -> null
            is HttpBody.Bytes -> HttpRequestBodyStream.fromByteArray(body.bytes())
            is HttpBody.ChannelContent -> ReadChannelBodyStream(body.readFrom(), callContext)
            is HttpBody.SourceContent -> {
                val source = body.readFrom()
                callContext.job.invokeOnCompletion {
                    source.close()
                }
                SdkSourceBodyStream(source)
            }
        }
    }

    val crtHeaders = HeadersBuilder()
    with(crtHeaders) {
        headers.forEach { key, values -> appendAll(key, values) }
    }

    val contentLength = body.contentLength?.takeIf { it >= 0 }?.toString() ?: headers[CONTENT_LENGTH_HEADER]
    contentLength?.let { crtHeaders[CONTENT_LENGTH_HEADER] = it }

    return aws.sdk.kotlin.crt.http.HttpRequest(method.name, url.requestRelativePath, crtHeaders.build(), bodyStream)
}

internal fun HttpRequest.toHttp2Request(callContext: CoroutineContext): HttpRequestCrt {
    val body = this.body
    val bodyStream = when (body) {
        is HttpBody.Empty -> null
        is HttpBody.Bytes -> HttpRequestBodyStream.fromByteArray(body.bytes())
        is HttpBody.ChannelContent -> ReadChannelBodyStream(body.readFrom(), callContext)
        is HttpBody.SourceContent -> {
            val source = body.readFrom()
            callContext.job.invokeOnCompletion { source.close() }
            SdkSourceBodyStream(source)
        }
    }

    return HttpRequestCrt.build {
        method = this@toHttp2Request.method.name
        encodedPath = url.requestRelativePath

        // Add HTTP/2 pseudo-headers first
        headers.append(":method", this@toHttp2Request.method.name)
        headers.append(":path", url.requestRelativePath)
        headers.append(":scheme", url.scheme.protocolName)
        headers.append(":authority", url.host.toString() + if (url.port != url.scheme.defaultPort) ":${url.port}" else "")

        // Regular headers
        this@toHttp2Request.headers.forEach { key, values ->
            values.forEach { value ->
                headers.append(key, value)
            }
        }

        this.body = bodyStream
    }
}

/**
 * @return whether this HttpRequest is a chunked request.
 * Specifically, this means return `true` if a request contains a `Transfer-Encoding` header with the value `chunked`,
 * and the body is either [HttpBody.SourceContent] or [HttpBody.ChannelContent].
 */
internal val HttpRequest.isChunked: Boolean get() = (this.body is HttpBody.SourceContent || this.body is HttpBody.ChannelContent) &&
    headers.contains("Transfer-Encoding", "chunked")

/**
 * Send a chunked body using the CRT writeChunk bindings.
 * @param body an HTTP body that has a chunked content encoding. Must be [HttpBody.SourceContent] or [HttpBody.ChannelContent]
 * @param writeTimeout the maximum time to wait for CRT to send each chunk
 * @param onWriteTimeout invoked when a chunk isn't sent within [writeTimeout]. It must shut down the connection, so
 * the pending write ends, and return the exception to throw.
 */
internal suspend fun HttpStream.sendChunkedBody(
    body: HttpBody,
    writeTimeout: Duration = Duration.INFINITE,
    onWriteTimeout: () -> Throwable = { error("unreachable with an infinite write timeout") },
) {
    when (body) {
        is HttpBody.SourceContent -> {
            val source = body.readFrom()
            val bufferedSource = source.buffer()

            while (!bufferedSource.exhausted()) {
                bufferedSource.request(CHUNK_BUFFER_SIZE)
                writeChunk(bufferedSource.buffer.readByteArray(), bufferedSource.exhausted(), writeTimeout, onWriteTimeout)
            }
        }
        is HttpBody.ChannelContent -> {
            val chan = body.readFrom()
            val buffer = SdkBuffer()

            while (!chan.isClosedForRead) {
                val bytesRead = chan.read(buffer, CHUNK_BUFFER_SIZE)
                if (bytesRead == -1L) break

                val chunk = buffer.readToByteArray()
                writeChunk(chunk, chan.isClosedForRead, writeTimeout, onWriteTimeout)
            }
        }
        else -> error("sendChunkedBody should not be called for non-chunked body types")
    }
}

/**
 * [HttpStream.writeChunk] can't be cancelled, so on timeout [onTimeout] shuts down the connection to end the write.
 */
private suspend fun HttpStream.writeChunk(
    chunk: ByteArray,
    isFinalChunk: Boolean,
    timeout: Duration,
    onTimeout: () -> Throwable,
) {
    if (timeout.isInfinite()) return writeChunk(chunk, isFinalChunk)

    coroutineScope {
        val timedOut = TimeoutResult()
        val timer = launch {
            delay(timeout)
            timedOut.cause = onTimeout()
        }
        try {
            writeChunk(chunk, isFinalChunk)
        } catch (ex: Throwable) {
            // the timer may still be shutting down the connection that failed this write
            timer.cancelAndJoin()
            throw timedOut.cause ?: ex
        }
        timer.cancelAndJoin()
        timedOut.cause?.let { throw it }
    }
}

private class TimeoutResult {
    private val _cause = atomic<Throwable?>(null)
    var cause: Throwable?
        get() = _cause.value
        set(value) {
            _cause.value = value
        }
}

internal fun crtException(errorCode: Int, errorName: String? = CRT.errorName(errorCode), cause: Throwable? = null) = HttpException(
    message = fmtCrtErrorMessage(errorCode),
    cause = cause,
    errorCode = mapCrtErrorCode(errorName),
    retryable = isRetryable(errorCode, errorName),
)

internal inline fun <T> mapCrtException(block: () -> T): T = try {
    block()
} catch (ex: CrtRuntimeException) {
    throw crtException(ex.errorCode, ex.errorName, ex)
}

internal fun fmtCrtErrorMessage(errorCode: Int): String {
    val errorDescription = CRT.errorString(errorCode)
    val errName = CRT.errorName(errorCode)
    return "$errName: $errorDescription; crtErrorCode=$errorCode"
}

// do this by name rather than error code as it's difficult to map error codes on JVM side and would be prone to breaking
// if new errors are added to the various aws-c-* lib enum blocks.
//
// See:
// IO Errors: https://github.com/awslabs/aws-c-io/blob/v0.13.19/include/aws/io/io.h#L89
// HTTP Errors: https://github.com/awslabs/aws-c-http/blob/v0.7.6/include/aws/http/http.h#L15
private fun mapCrtErrorCode(errorName: String?) = when (errorName) {
    "AWS_IO_SOCKET_TIMEOUT" -> HttpErrorCode.SOCKET_TIMEOUT
    "AWS_ERROR_HTTP_UNSUPPORTED_PROTOCOL" -> HttpErrorCode.PROTOCOL_NEGOTIATION_ERROR
    "AWS_IO_SOCKET_NOT_CONNECTED" -> HttpErrorCode.CONNECT_TIMEOUT
    "AWS_IO_TLS_NEGOTIATION_TIMEOUT" -> HttpErrorCode.TLS_NEGOTIATION_TIMEOUT
    in tlsNegotiationErrors -> HttpErrorCode.TLS_NEGOTIATION_ERROR
    in connectionClosedErrors -> HttpErrorCode.CONNECTION_CLOSED
    else -> HttpErrorCode.SDK_UNKNOWN
}

internal fun mapCrtErrorCode(code: Int) = mapCrtErrorCode(CRT.errorName(code))

internal fun isRetryable(errorCode: Int, errorName: String?) = errorName?.let {
    when {
        // All IO errors are retryable
        it.startsWith("AWS_IO_") || it.startsWith("AWS_ERROR_IO_") -> true

        // Any connection closure is retryable
        it in connectionClosedErrors -> true

        // Specific HTTP errors are retryable
        it.startsWith("AWS_ERROR_HTTP_") -> CRT.isHttpErrorRetryable(errorCode)

        // Any other errors are not retryable
        else -> false
    }
} ?: false // Unknown error codes are not retryable

private val tlsNegotiationErrors = setOf(
    "AWS_IO_TLS_ERROR_NEGOTIATION_FAILURE",
    "AWS_IO_TLS_ERROR_NOT_NEGOTIATED",
    "AWS_IO_TLS_DIGEST_ALGORITHM_UNSUPPORTED",
    "AWS_IO_TLS_SIGNATURE_ALGORITHM_UNSUPPORTED",
)

private val connectionClosedErrors = setOf(
    "AWS_ERROR_HTTP_CONNECTION_CLOSED",
    "AWS_ERROR_HTTP_SERVER_CLOSED",
    "AWS_IO_BROKEN_PIPE",
    "AWS_IO_SOCKET_CLOSED",
)
