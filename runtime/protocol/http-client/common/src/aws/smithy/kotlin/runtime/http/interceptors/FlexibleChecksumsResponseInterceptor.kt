/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ProtocolResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.collections.AttributeKey
import aws.smithy.kotlin.runtime.hashing.toHashFunctionOrThrow
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.readAll
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.http.response.copy
import aws.smithy.kotlin.runtime.http.toHashingBody
import aws.smithy.kotlin.runtime.http.toHttpBody
import aws.smithy.kotlin.runtime.io.*
import aws.smithy.kotlin.runtime.telemetry.logging.logger
import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import kotlin.coroutines.coroutineContext

// The priority to validate response checksums, if multiple are present (fastest to calculate first)
internal val CHECKSUM_HEADER_VALIDATION_PRIORITY_LIST: List<String> = listOf(
    "x-amz-checksum-crc32c",
    "x-amz-checksum-crc32",
    "x-amz-checksum-crc64nvme",
    "x-amz-checksum-xxhash64",
    "x-amz-checksum-xxhash3",
    "x-amz-checksum-xxhash128",
    "x-amz-checksum-sha1",
    "x-amz-checksum-sha256",
    "x-amz-checksum-sha512",
)

/**
 * Execution context attributes which describe response checksum validation
 */
public object ResponseChecksumAttributes {
    /**
     * The name of the response header (e.g., `x-amz-checksum-crc32`) holding the checksum which the SDK validates
     * the response body against. Absent if the response was not validated.
     *
     * Streaming response bodies are validated when they are read to the end, after the operation returns. A
     * [ChecksumMismatchException] is thrown at that point if the checksums do not match.
     */
    public val ValidatedChecksumHeader: AttributeKey<String> = AttributeKey("ChecksumHeaderValidated")
}

/**
 * Handles response checksums.
 *
 * If it's a streaming response, it wraps the response in a hashing body, calculating the checksum as the response is
 * streamed to the user. The checksum is validated after the user has consumed the entire body using a checksum validating body.
 * Otherwise, the checksum if calculated all at once.
 *
 * Users can check which checksum was validated by reading [ResponseChecksumAttributes.ValidatedChecksumHeader] from the
 * execution context.
 *
 * @param responseValidationRequired Model sourced flag indicating if the checksum validation is mandatory.
 * @param responseChecksumValidation Configuration option that determines when checksum validation should be done.
 * @param responseAlgorithms The checksum algorithms modeled for the operation's responses (e.g., `CRC32`). If null,
 * every algorithm supported by the SDK may be validated.
 */
@InternalApi
public open class FlexibleChecksumsResponseInterceptor(
    private val responseValidationRequired: Boolean,
    private val responseChecksumValidation: ResponseHttpChecksumConfig?,
    responseAlgorithms: Set<String>?,
) : HttpInterceptor {
    public constructor(
        responseValidationRequired: Boolean,
        responseChecksumValidation: ResponseHttpChecksumConfig?,
    ) : this(responseValidationRequired, responseChecksumValidation, null)

    @InternalApi
    public companion object {
        // The name of the checksum header which was validated. If `null`, validation was not performed.
        public val ChecksumHeaderValidated: AttributeKey<String> = ResponseChecksumAttributes.ValidatedChecksumHeader
    }

    private val candidateHeaders: List<String> = responseAlgorithms
        ?.map { "x-amz-checksum-${it.lowercase()}" }
        ?.toSet()
        ?.let { modeled -> CHECKSUM_HEADER_VALIDATION_PRIORITY_LIST.filter { it in modeled } }
        ?: CHECKSUM_HEADER_VALIDATION_PRIORITY_LIST

    // Each attempt reports only its own validation, even when it fails before a response is received
    override fun readBeforeAttempt(context: ProtocolRequestInterceptorContext<Any, HttpRequest>) {
        context.executionContext.remove(ChecksumHeaderValidated)
    }

    override suspend fun modifyBeforeDeserialization(context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>): HttpResponse {
        val configuredToVerifyChecksum = responseValidationRequired || responseChecksumValidation == ResponseHttpChecksumConfig.WHEN_SUPPORTED
        if (!configuredToVerifyChecksum) return context.protocolResponse

        val logger = coroutineContext.logger<FlexibleChecksumsResponseInterceptor>()

        val checksumHeader = candidateHeaders.firstOrNull { header ->
            val value = context.protocolResponse.headers[header]
            !value.isNullOrBlank() && !ignoreChecksum(value, context)
        } ?: run {
            logger.info { "Checksum validation was requested but the response headers didn't contain a valid checksum." }
            return context.protocolResponse
        }

        val serviceChecksumValue = context.protocolResponse.headers[checksumHeader]!!

        val checksumAlgorithm = checksumHeader
            .removePrefix("x-amz-checksum-")
            .toHashFunctionOrThrow()

        when (context.protocolResponse.body) {
            is HttpBody.Bytes, is HttpBody.Empty -> {
                logger.debug { "Validating checksum before deserialization from $checksumHeader" }

                checksumAlgorithm.update(
                    context.protocolResponse.body.readAll() ?: byteArrayOf(),
                )
                val sdkChecksumValue = checksumAlgorithm.digest().encodeBase64String()

                validateAndThrow(
                    serviceChecksumValue,
                    sdkChecksumValue,
                )

                context.executionContext[ChecksumHeaderValidated] = checksumHeader
                return context.protocolResponse
            }
            is HttpBody.SourceContent, is HttpBody.ChannelContent -> {
                logger.debug { "Validating checksum after deserialization from $checksumHeader" }

                context.executionContext[ChecksumHeaderValidated] = checksumHeader

                return context.protocolResponse.copy(
                    body = context.protocolResponse.body
                        .toHashingBody(checksumAlgorithm, context.protocolResponse.body.contentLength)
                        .toChecksumValidatingBody(serviceChecksumValue),
                )
            }
        }
    }

    /**
     * Additional check on the checksum itself to see if it should be validated
     */
    public open fun ignoreChecksum(
        checksum: String,
        context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>,
    ): Boolean = false
}

public class ChecksumMismatchException(message: String?) : ClientException(message)

/**
 * An [SdkSource] which validates the underlying [hashingSource]'s checksum against an [expectedChecksum].
 */
private class ChecksumValidatingSource(
    expectedChecksum: String,
    private val hashingSource: HashingSource,
) : SdkSource by hashingSource {
    private val validator = MemoizingChecksumValidator(expectedChecksum)

    override fun read(sink: SdkBuffer, limit: Long): Long = hashingSource.read(sink, limit).also {
        if (it == -1L) {
            validator.validate { hashingSource.digest().encodeBase64String() }
        }
    }
}

/**
 * An [SdkByteReadChannel] which validates the underlying [hashingChan]'s checksum against an [expectedChecksum].
 */
private class ChecksumValidatingByteReadChannel(
    expectedChecksum: String,
    private val hashingChan: HashingByteReadChannel,
) : SdkByteReadChannel by hashingChan {
    private val validator = MemoizingChecksumValidator(expectedChecksum)

    override suspend fun read(sink: SdkBuffer, limit: Long): Long = hashingChan.read(sink, limit).also {
        if (it == -1L) {
            validator.validate { hashingChan.digest().encodeBase64String() }
        }
    }
}

/**
 * Validates a checksum against [expectedChecksum] on the first call to [validate] and replays that outcome on every
 * later call. Computing a digest resets the hash, so a second computation would only see an empty input.
 */
private class MemoizingChecksumValidator(private val expectedChecksum: String) {
    private var validated = false
    private var mismatch: ChecksumMismatchException? = null

    fun validate(computeActualChecksum: () -> String) {
        mismatch?.let { throw it }
        if (validated) return

        try {
            validateAndThrow(expectedChecksum, computeActualChecksum())
        } catch (e: ChecksumMismatchException) {
            mismatch = e
            throw e
        }
        validated = true
    }
}

/**
 * Convert an [HttpBody] with an underlying [HashingSource] or [HashingByteReadChannel]
 * to a [ChecksumValidatingSource] or [ChecksumValidatingByteReadChannel], respectively.
 */
private fun HttpBody.toChecksumValidatingBody(expectedChecksum: String) = when (this) {
    is HttpBody.SourceContent -> ChecksumValidatingSource(expectedChecksum, (readFrom() as HashingSource)).toHttpBody(contentLength)
    is HttpBody.ChannelContent -> ChecksumValidatingByteReadChannel(expectedChecksum, (readFrom() as HashingByteReadChannel)).toHttpBody(contentLength)
    else -> throw ClientException("HttpBody type is not supported")
}

/**
 * Validate the checksums, throwing [ChecksumMismatchException] if they do not match
 */
private fun validateAndThrow(expected: String, actual: String) {
    if (expected != actual) {
        throw ChecksumMismatchException("Checksum mismatch. Expected $expected but was $actual")
    }
}
