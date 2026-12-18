/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.businessmetrics.emitBusinessMetric
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.config.RequestHttpChecksumConfig
import aws.smithy.kotlin.runtime.hashing.*
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.request.toBuilder
import aws.smithy.kotlin.runtime.io.*
import aws.smithy.kotlin.runtime.io.internal.SdkDispatchers
import aws.smithy.kotlin.runtime.telemetry.logging.logger
import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private const val HASH_BUFFER_SIZE: Long = 8192

/**
 * Handles request checksums for operations with the [HttpChecksumTrait] applied.
 *
 * If a user supplies a checksum via an HTTP header no calculation will be done.
 *
 * If the request configuration and model requires checksum calculation:
 * - Check if the user configured a checksum algorithm for the request and attempt to use that. Algorithms which are
 *   not supported for flexible checksums (e.g., MD5) are rejected.
 * - If no checksum is configured for the request then use the default checksum algorithm to calculate a checksum, and
 *   send the name of the default algorithm in the header bound to the request algorithm member (if any).
 *
 * If the request will be streamed with `aws-chunked` content encoding:
 * - The checksum calculation is done during transmission using a hashing & completing body.
 * - The checksum will be sent in a trailing header, once the request is consumed.
 *
 * Otherwise:
 * - The checksum calculation is done before transmission
 * - The checksum will be sent in a header
 *
 * A checksum calculated during one attempt is reused by later attempts of the same operation.
 *
 * Business metrics MUST be emitted for the checksum algorithm used.
 *
 * @param requestChecksumRequired Model sourced flag indicating if checksum calculation is mandatory.
 * @param requestChecksumCalculation Configuration option that determines when checksum calculation should be done.
 * @param requestChecksumAlgorithm The checksum algorithm that the user selected for the request, may be null.
 * @param requestAlgorithmHeaderName The name of the HTTP header bound to the request algorithm member, may be null.
 * @param awsChunkedEnabled Whether eligible request bodies are sent with `aws-chunked` content encoding. When false,
 * checksums are always sent in a header.
 */
@InternalApi
public class FlexibleChecksumsRequestInterceptor(
    private val requestChecksumRequired: Boolean,
    private val requestChecksumCalculation: RequestHttpChecksumConfig?,
    private val requestChecksumAlgorithm: String?,
    private val requestAlgorithmHeaderName: String?,
    private val awsChunkedEnabled: Boolean,
) : CachingChecksumInterceptor() {
    public constructor(
        requestChecksumRequired: Boolean,
        requestChecksumCalculation: RequestHttpChecksumConfig?,
        requestChecksumAlgorithm: String?,
    ) : this(requestChecksumRequired, requestChecksumCalculation, requestChecksumAlgorithm, null, true)

    private var cachedChecksum: String? = null
    private var streamingChecksum: CompletableDeferred<String>? = null

    override suspend fun modifyBeforeSigning(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HttpRequest {
        val logger = coroutineContext.logger<FlexibleChecksumsRequestInterceptor>()

        context.protocolRequest.headers.names().firstOrNull(::isChecksumHeader)?.let {
            logger.debug { "Checksum was supplied via header $it: skipping checksum calculation" }

            val request = context.protocolRequest.toBuilder()
            request.headers.removeAllChecksumHeadersExcept(it)
            return request.build()
        }

        val checksumAlgorithm = resolveChecksumAlgorithm(context) ?: run {
            logger.debug { "Checksum wasn't provided, selected, or isn't required: skipping checksum calculation" }
            return context.protocolRequest
        }

        val request = context.protocolRequest.toBuilder()
        if (requestChecksumAlgorithm == null && requestAlgorithmHeaderName != null && requestAlgorithmHeaderName !in request.headers) {
            request.headers[requestAlgorithmHeaderName] = context.defaultChecksumAlgorithmName!!.uppercase()
        }

        val previousChecksum = previousChecksum()
        when {
            awsChunkedEnabled && request.body.isEligibleForAwsChunkedStreaming -> {
                if (previousChecksum != null) {
                    logger.debug { "Reusing checksum from a previous attempt in a trailing header" }
                    request.setTrailingChecksum(checksumAlgorithm, CompletableDeferred(previousChecksum))
                } else {
                    logger.debug { "Calculating checksum during transmission using: ${checksumAlgorithm::class.simpleName}" }
                    val deferred = CompletableDeferred<String>(context.executionContext.coroutineContext.job)
                    request.body = request.body
                        .toHashingBody(checksumAlgorithm, request.body.contentLength)
                        .toCompletingBody(deferred)
                    request.setTrailingChecksum(checksumAlgorithm, deferred)
                    streamingChecksum = deferred
                }
            }

            else -> {
                val checksum = previousChecksum ?: request.calculateChecksum(checksumAlgorithm).also { cachedChecksum = it }
                val checksumHeader = checksumAlgorithm.resolveChecksumAlgorithmHeaderName()
                request.headers[checksumHeader] = checksum
                request.headers.removeAllChecksumHeadersExcept(checksumHeader)
            }
        }

        context.executionContext.emitBusinessMetric(checksumAlgorithm.toBusinessMetric())
        return request.build()
    }

    /**
     * Determines what checksum algorithm to use, null if none is required
     */
    private fun resolveChecksumAlgorithm(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HashFunction? {
        requestChecksumAlgorithm?.let { name ->
            return name.toHashFunction()?.takeIf { it.isSupportedForFlexibleChecksums }
                ?: throw ClientException("Checksum algorithm is not supported for flexible checksums: $name")
        }

        val checksumRequested = requestChecksumRequired || requestChecksumCalculation == RequestHttpChecksumConfig.WHEN_SUPPORTED
        if (!checksumRequested) return null

        return context.defaultChecksumAlgorithmName
            ?.toHashFunctionOrThrow()
            ?.takeIf { it.isSupportedForFlexibleChecksums }
    }

    /**
     * The checksum calculated by an earlier attempt, if that attempt finished calculating it
     */
    private suspend fun previousChecksum(): String? {
        cachedChecksum?.let { return it }
        val deferred = streamingChecksum?.takeIf { it.isCompleted } ?: return null
        return runCatching { deferred.await() }.getOrNull()?.also { cachedChecksum = it }
    }

    /**
     * Calculates the checksum of the request body. A one-shot body is read into memory, because reading it consumes
     * it, and is replaced by the bytes read. Any other body is read as a stream and left as it is.
     */
    private suspend fun HttpRequestBuilder.calculateChecksum(checksumAlgorithm: HashFunction): String {
        if (body.isOneShot) {
            val bodyBytes = body.readAll() ?: byteArrayOf()
            body = bodyBytes.toHttpBody()
            return bodyBytes.hash(checksumAlgorithm).encodeBase64String()
        }

        val digest = when (val replayable = body) {
            is HttpBody.Empty -> checksumAlgorithm.digest()
            is HttpBody.Bytes -> replayable.bytes().hash(checksumAlgorithm)
            is HttpBody.SourceContent -> withContext(SdkDispatchers.IO) {
                replayable.readFrom().use { source ->
                    val buffer = SdkBuffer()
                    while (source.read(buffer, HASH_BUFFER_SIZE) != -1L) {
                        checksumAlgorithm.update(buffer.readToByteArray())
                    }
                }
                checksumAlgorithm.digest()
            }
            is HttpBody.ChannelContent -> {
                val channel = replayable.readFrom()
                try {
                    channel.rollingHash(checksumAlgorithm, HASH_BUFFER_SIZE)
                } finally {
                    if (!channel.isClosedForRead) channel.cancel(null)
                }
            }
        }
        return digest.encodeBase64String()
    }

    /**
     * Not used: this interceptor calculates and applies checksums in [modifyBeforeSigning]
     */
    override suspend fun calculateChecksum(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): String? = throw UnsupportedOperationException("FlexibleChecksumsRequestInterceptor calculates checksums in modifyBeforeSigning")

    /**
     * Not used: this interceptor calculates and applies checksums in [modifyBeforeSigning]
     */
    override fun applyChecksum(
        context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
        checksum: String,
    ): HttpRequest = throw UnsupportedOperationException("FlexibleChecksumsRequestInterceptor applies checksums in modifyBeforeSigning")

    private fun HttpRequestBuilder.setTrailingChecksum(checksumAlgorithm: HashFunction, checksum: CompletableDeferred<String>) {
        val checksumHeader = checksumAlgorithm.resolveChecksumAlgorithmHeaderName()
        headers.append("x-amz-trailer", checksumHeader)
        trailingHeaders.append(checksumHeader, checksum)
    }

    /**
     * Removes all checksum headers except [headerName]
     * @param headerName the checksum header name to keep
     */
    private fun HeadersBuilder.removeAllChecksumHeadersExcept(headerName: String) = names()
        .filter { isChecksumHeader(it) && !it.equals(headerName, ignoreCase = true) }
        .forEach { remove(it) }
}
