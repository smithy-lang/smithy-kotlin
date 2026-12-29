/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.awsprotocol

import aws.smithy.kotlin.runtime.ErrorMetadata
import aws.smithy.kotlin.runtime.SdkBaseException
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ProtocolResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.collections.AttributeKey
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.collections.takeOrNull
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.http.response.header
import aws.smithy.kotlin.runtime.telemetry.logging.logger
import aws.smithy.kotlin.runtime.time.Clock
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.ParseException
import aws.smithy.kotlin.runtime.time.until
import kotlinx.atomicfu.AtomicRef
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * An interceptor used to detect clock skew (difference between client and server clocks) and apply a correction.
 */
public class ClockSkewInterceptor(private val clock: Clock) : HttpInterceptor {
    /**
     * Initialize a new clock skew interceptor.
     */
    public constructor() : this(Clock.System)

    public companion object {
        /**
         * A clock-skew error is eligible for retry only when the response candidate exceeds this magnitude.
         */
        public val CLOCK_SKEW_THRESHOLD: Duration = 4.minutes

        /**
         * The longest request duration for which a skew measurement is trusted.
         */
        internal val MAXIMUM_TRUSTED_REQUEST_DURATION: Duration = 15.minutes

        /**
         * Determine whether the service error is retryable due to clock skew.
         *
         * @return true if [errorCode] is a clock skew error and this duration exceeds [CLOCK_SKEW_THRESHOLD].
         * @param errorCode the server's error code
         */
        internal fun Duration.isRetryableClockSkew(errorCode: String): Boolean = errorCode in CLOCK_SKEW_ERROR_CODES && absoluteValue > CLOCK_SKEW_THRESHOLD

        private val CLOCK_SKEW_ERROR_CODES = setOf(
            "InvalidSignatureException",
            "SignatureDoesNotMatch",
            "AuthFailure",
            "RequestTimeTooSkewed",
            "AccessDeniedException",
            "RequestExpired",
            "RequestInTheFuture",
        )

        private val AttemptClockSkew: AttributeKey<AttemptSkewCandidate> =
            AttributeKey("aws.smithy.kotlin#AttemptClockSkew")
    }

    private data class AttemptSkewCandidate(
        val response: HttpResponse,
        val skew: Duration,
        val attemptSkew: Duration,
    )

    private data class ClockSkewState(
        val responseTime: Instant,
        val skew: Duration,
    )

    // Clock skew shared by all operations on this client, ordered by response arrival.
    private val _currentSkew: AtomicRef<ClockSkewState?> = atomic(null)

    /**
     * Seed this operation's skew from the client skew before entering the retry loop.
     */
    public override suspend fun modifyBeforeRetryLoop(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HttpRequest {
        val logger = coroutineContext.logger<ClockSkewInterceptor>()

        val skew = _currentSkew.value?.skew ?: Duration.ZERO
        context.executionContext[HttpOperationContext.ClockSkew] = skew
        if (skew != Duration.ZERO) {
            logger.debug { "applying clock skew $skew to operation" }
        }

        return context.protocolRequest
    }

    /**
     * Publish a clock which always combines raw local time with this operation's current skew.
     */
    public override suspend fun modifyBeforeSigning(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HttpRequest {
        val executionContext = context.executionContext
        if (executionContext.getOrNull(AwsSigningAttributes.SigningClock) == null) {
            executionContext[AwsSigningAttributes.SigningClock] = object : Clock {
                override fun now(): Instant = clock.now() + (executionContext.getOrNull(HttpOperationContext.ClockSkew) ?: Duration.ZERO)
            }
        }

        return context.protocolRequest
    }

    /**
     * Calculate and store a skew candidate after response headers are available.
     */
    public override suspend fun modifyBeforeDeserialization(
        context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>,
    ): HttpResponse {
        val logger = coroutineContext.logger<ClockSkewInterceptor>()
        val response = context.protocolResponse

        if (response.headers.contains("Age")) {
            logger.debug { "service response contained an \"Age\" header, skipping skew calculation" }
            return response
        }

        val serverTime = response.header("Date")?.let {
            try {
                Instant.fromRfc5322(it)
            } catch (e: ParseException) {
                logger.debug(e) { "Error while parsing \"Date\" header from service response" }
                logger.warn { "Service returned malformed \"Date\" header value \"$it\", skipping skew calculation" }
                return response
            }
        } ?: run {
            logger.debug { "service did not return \"Date\" header, skipping skew calculation" }
            return response
        }

        val call = context.executionContext
            .getOrNull(HttpOperationContext.HttpCallList)
            ?.lastOrNull()
            ?: run {
                logger.debug { "HTTP call timing was unavailable, skipping skew calculation" }
                return response
            }

        val elapsed = call.requestTime.until(call.responseTime)
        if (elapsed > MAXIMUM_TRUSTED_REQUEST_DURATION) {
            logger.debug { "request duration $elapsed exceeded the trusted limit, skipping skew calculation" }
            return response
        }

        val attemptSkew = context.executionContext.getOrNull(HttpOperationContext.ClockSkew) ?: Duration.ZERO
        val skew = call.responseTime.until(serverTime)
        context.executionContext[AttemptClockSkew] = AttemptSkewCandidate(call.response, skew, attemptSkew)
        context.executionContext[HttpOperationContext.ClockSkew] = skew
        val candidate = ClockSkewState(call.responseTime, skew)
        _currentSkew.update { current ->
            // Equal receipt times cannot be ordered, so keep the value that was stored first.
            if (current == null || candidate.responseTime > current.responseTime) candidate else current
        }
        logger.debug {
            "updated operation clock skew to $skew using response receipt time ${call.responseTime} and server time $serverTime"
        }

        return response
    }

    /**
     * Mark a service error retryable when this attempt produced a qualifying skew candidate.
     */
    public override suspend fun modifyBeforeAttemptCompletion(context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>): Result<Any> {
        val logger = coroutineContext.logger<ClockSkewInterceptor>()
        val candidate = context.executionContext.takeOrNull(AttemptClockSkew)
            ?.takeIf { it.response === context.protocolResponse }
            ?: return context.response
        val ex = (context.response.exceptionOrNull() as? SdkBaseException) ?: return context.response
        val errorCode = ex.sdkErrorMetadata.attributes.getOrNull(ServiceErrorMetadata.ErrorCode)
        val signingError = candidate.skew - candidate.attemptSkew
        if (errorCode != null && signingError.isRetryableClockSkew(errorCode)) {
            logger.warn { "client signing time is skewed $signingError from the server; marking $errorCode retryable" }
            ex.sdkErrorMetadata.attributes[ErrorMetadata.Retryable] = true
        }

        return context.response
    }
}
