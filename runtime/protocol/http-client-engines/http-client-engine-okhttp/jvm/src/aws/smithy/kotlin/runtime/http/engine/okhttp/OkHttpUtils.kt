/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine.okhttp

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.HttpCall
import aws.smithy.kotlin.runtime.http.engine.ProxyConfig
import aws.smithy.kotlin.runtime.http.engine.internal.HttpClientMetrics
import aws.smithy.kotlin.runtime.http.engine.internal.requireHttpProxyScheme
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.internal.toSdk
import aws.smithy.kotlin.runtime.net.*
import aws.smithy.kotlin.runtime.net.url.Url
import aws.smithy.kotlin.runtime.net.url.UserInfo
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.Authenticator
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.internal.http.HttpMethod
import java.io.EOFException
import java.io.IOException
import java.net.*
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import aws.smithy.kotlin.runtime.http.engine.ProxySelector as SdkProxySelector
import okhttp3.Headers as OkHttpHeaders
import okhttp3.Request as OkHttpRequest
import okhttp3.Response as OkHttpResponse

/**
 * SDK specific "tag" attached to an [okhttp3.Request] instance
 */
internal data class SdkRequestTag(val execContext: ExecutionContext, val callContext: CoroutineContext, val metrics: HttpClientMetrics)

/**
 * Convert SDK [HttpRequest] to an [okhttp3.Request] instance
 */
@InternalApi
public fun HttpRequest.toOkHttpRequest(
    execContext: ExecutionContext,
    callContext: CoroutineContext,
    metrics: HttpClientMetrics,
): OkHttpRequest {
    val builder = OkHttpRequest.Builder()
    builder.tag(SdkRequestTag::class.java, SdkRequestTag(execContext, callContext, metrics))
    builder.url(url.toString())
    builder.headers(headers.toOkHttpHeaders())

    val engineBody = if (HttpMethod.permitsRequestBody(method.name)) {
        when (val body = body) {
            is HttpBody.Empty -> ByteArray(0).toRequestBody(null, 0, 0)
            is HttpBody.Bytes -> body.bytes().let { it.toRequestBody(null, 0, it.size) }
            is HttpBody.SourceContent, is HttpBody.ChannelContent -> {
                val updatedBody: HttpBody = headers["Content-Length"]?.let {
                    if (body.contentLength == null || body.contentLength == -1L) {
                        when (body) {
                            is HttpBody.SourceContent -> body.readFrom().toHttpBody(it.toLong())
                            is HttpBody.ChannelContent -> body.readFrom().toHttpBody(it.toLong())
                        }
                    } else {
                        null
                    }
                } ?: body
                StreamingRequestBody(updatedBody, callContext)
            }
        }
    } else {
        // assert we don't silently ignore a body even though one is unexpected here
        check(body is HttpBody.Empty) { "unexpected HTTP body for method $method" }
        null
    }

    builder.method(method.name, engineBody)

    return builder.build()
}

@InternalApi
public fun Headers.toOkHttpHeaders(): OkHttpHeaders = OkHttpHeaders.Builder().also { okHeaders ->
    forEach { key, values ->
        values.forEach { value ->
            assertValidHeader(key, value)
            okHeaders.addUnsafeNonAscii(key, value)
        }
    }

    if ("Accept-Encoding" !in this) {
        // Disable OkHttp transparent response decompression. See https://github.com/smithy-lang/smithy-kotlin/issues/1041
        okHeaders.addUnsafeNonAscii("Accept-Encoding", "identity")
    }
}.build()

private fun assertValidHeader(key: String, value: String) = require('\r' !in value && '\n' !in value) {
    "Invalid header value for \"$key\": must not contain CR or LF characters"
}

/**
 * Convert an [okhttp3.Response] to an SDK [HttpResponse]
 */
@InternalApi
public fun OkHttpResponse.toSdkResponse(): HttpResponse {
    val sdkHeaders = OkHttpHeadersAdapter(headers)
    val httpBody = if (body.contentLength() == 0L) {
        HttpBody.Empty
    } else {
        object : HttpBody.SourceContent() {
            override val isOneShot: Boolean = true

            // -1 is used by okhttp as transfer-encoding chunked
            override val contentLength: Long? = if (body.contentLength() >= 0L) body.contentLength() else null

            // Route lazy body reads through mapOkHttpExceptions so a body-phase IO fault surfaces as a retryable HttpException
            override fun readFrom(): SdkSource {
                val source = body.source().toSdk()
                return object : SdkSource by source {
                    override fun read(sink: SdkBuffer, limit: Long): Long = mapOkHttpExceptions { source.read(sink, limit) }
                }
            }
        }
    }

    return HttpResponse(HttpStatusCode.fromValue(code), sdkHeaders, httpBody)
}

@InternalApi
public class OkHttpProxyAuthenticator(
    private val selector: SdkProxySelector,
) : Authenticator {
    override fun authenticate(route: Route?, response: okhttp3.Response): okhttp3.Request? {
        if (response.request.header("Proxy-Authorization") != null) {
            // Give up, we've already failed to authenticate.
            return null
        }

        val url = response.request.url.let {
            Url {
                scheme = Scheme(it.scheme, it.port)
                host = Host.parse(it.host)
                port = it.port
            }
        }

        // NOTE: We will end up querying the proxy selector twice. We do this to allow
        // the url.userInfo be used for Basic auth scheme. Supporting other auth schemes
        // will require defining dedicated proxy auth configuration APIs that work
        // on a per/request basis (much like the okhttp interface we are implementing here...)
        val userInfo = when (val proxyConfig = selector.select(url)) {
            // Never send credentials belonging to a proxy URL that cannot be honored over a plaintext connection
            is ProxyConfig.Http -> proxyConfig.url.userInfo.takeIf { proxyConfig.url.scheme.protocolName.lowercase() == "http" }
            else -> null
        } ?: return null

        for (challenge in response.challenges()) {
            if (challenge.scheme.lowercase() == "okhttp-preemptive" || challenge.scheme == "Basic") {
                return response.request.newBuilder()
                    .header(
                        "Proxy-Authorization",
                        Credentials.basic(userInfo.userName.decoded, userInfo.password.decoded),
                    )
                    .build()
            }
        }

        return null
    }
}

@InternalApi
public class OkHttpDns(
    private val hr: HostResolver,
) : Dns {
    // we assume OkHttp is calling us on an IO thread already
    override fun lookup(hostname: String): List<InetAddress> = runBlocking {
        val results = hr.resolve(hostname)
        results.map { it.toInetAddress() }
    }
}

@InternalApi
public class OkHttpProxySelector(
    private val sdkSelector: SdkProxySelector,
) : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) return emptyList()
        val url = uri.toUrl()

        return when (val proxyConfig = sdkSelector.select(url)) {
            is ProxyConfig.Http -> {
                // Must not be an IllegalArgumentException, which OkHttp 5 treats as "no proxy", or an IOException,
                // which OkHttp 5 retries indefinitely when thrown during route planning
                try {
                    proxyConfig.requireHttpProxyScheme()
                } catch (ex: ClientException) {
                    throw UnsupportedProxySchemeException(ex)
                }
                val okProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyConfig.url.host.toString(), proxyConfig.url.port))
                return listOf(okProxy)
            }
            else -> emptyList()
        }
    }
    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
}

@InternalApi
public class OkHttpCall(
    request: HttpRequest,
    response: HttpResponse,
    requestTime: Instant,
    responseTime: Instant,
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
    public val call: Call,
) : HttpCall(request, response, requestTime, responseTime, coroutineContext) {
    override fun copy(request: HttpRequest, response: HttpResponse): HttpCall = OkHttpCall(request, response, requestTime, responseTime, coroutineContext, call)
    override fun cancelInFlight() {
        super.cancelInFlight()
        call.cancel()
    }
}

@InternalApi
public fun URI.toUrl(): Url {
    val uri = this
    return Url {
        scheme = Scheme.parse(uri.scheme)

        // OkHttp documentation calls out that v6 addresses will contain the []s
        host = Host.parse(if (uri.host.startsWith("[")) uri.host.substring(1 until uri.host.length - 1) else uri.host)

        port = uri.port.takeIf { it > 0 }
        path.encoded = uri.rawPath

        if (!uri.rawQuery.isNullOrBlank()) {
            parameters.encoded = uri.rawQuery
        }

        if (!uri.rawUserInfo.isNullOrBlank()) {
            userInfo.copyFrom(UserInfo.parseEncoded(uri.rawUserInfo))
        }

        encodedFragment = uri.rawFragment
    }
}

/**
 * Carries a non-retryable [ClientException] for an unsupported proxy URL out of OkHttp's proxy selection.
 * [UnsupportedProxySchemeInterceptor] rethrows it as the cause of an [IOException], which [mapOkHttpExceptions]
 * unwraps. Without that interceptor (e.g. a user-built client using [OkHttpProxySelector]), OkHttp cancels the call and
 * reports an [IOException] that carries this exception as its cause (OkHttp 5) or as a suppressed exception
 * (OkHttp 4), which [mapOkHttpExceptions] also unwraps.
 */
@InternalApi
public class UnsupportedProxySchemeException(override val cause: ClientException) : RuntimeException(cause.message, cause)

/**
 * Converts an [UnsupportedProxySchemeException] into an [IOException] so that OkHttp fails the call normally. OkHttp
 * rethrows any other exception type on its dispatcher thread, which reaches the thread's uncaught exception handler.
 * Must be installed as an application interceptor so that it runs outside OkHttp's retry handling.
 */
internal object UnsupportedProxySchemeInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): OkHttpResponse = try {
        chain.proceed(chain.request())
    } catch (ex: UnsupportedProxySchemeException) {
        throw IOException(ex.message, ex)
    }
}

@InternalApi
public inline fun <T> mapOkHttpExceptions(block: () -> T): T = try {
    block()
} catch (ex: IOException) {
    ex.findUnsupportedProxySchemeException()?.let { throw it.cause }
    throw HttpException(ex, ex.errCode(), retryable = true) // All IOExceptions are retryable
}

/**
 * Finds an [UnsupportedProxySchemeException] in this exception, its causes, or their suppressed exceptions. OkHttp may
 * wrap or suppress the original exception when it retries routes.
 */
@InternalApi
public fun Throwable.findUnsupportedProxySchemeException(): UnsupportedProxySchemeException? = findUnsupportedProxySchemeException(ancestors = emptySet())

// ancestors guards against cause/suppressed cycles
private fun Throwable.findUnsupportedProxySchemeException(ancestors: Set<Throwable>): UnsupportedProxySchemeException? {
    if (this is UnsupportedProxySchemeException) return this
    if (this in ancestors) return null
    val path = ancestors + this
    return (listOfNotNull(cause) + suppressed).firstNotNullOfOrNull { it.findUnsupportedProxySchemeException(path) }
}

@InternalApi
public fun Exception.errCode(): HttpErrorCode = when {
    isConnectTimeoutException() -> HttpErrorCode.CONNECT_TIMEOUT
    isConnectionClosedException() -> HttpErrorCode.CONNECTION_CLOSED
    isCauseOrSuppressed<SocketTimeoutException>() -> HttpErrorCode.SOCKET_TIMEOUT
    isCauseOrSuppressed<SSLHandshakeException>() -> HttpErrorCode.TLS_NEGOTIATION_ERROR
    else -> HttpErrorCode.SDK_UNKNOWN
}

private fun Exception.isConnectTimeoutException(): Boolean = findCauseOrSuppressed<SocketTimeoutException>()?.message?.contains("connect", ignoreCase = true) == true

private fun Exception.isConnectionClosedException(): Boolean = message?.contains("unexpected end of stream") == true &&
    (cause as? Exception)?.findCauseOrSuppressed<EOFException>()?.message?.contains("\\n not found: limit=0") == true

private inline fun <reified T> Exception.isCauseOrSuppressed(): Boolean = findCauseOrSuppressed<T>() != null
private inline fun <reified T> Exception.findCauseOrSuppressed(): T? {
    if (this is T) return this
    if (cause is T) return cause as T
    return suppressedExceptions.firstOrNull { it is T } as? T
}
