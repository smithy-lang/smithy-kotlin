/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.awsprotocol

import aws.smithy.kotlin.runtime.SdkBaseException
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ProtocolResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.*
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.request.toBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.http.response.copy
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import aws.smithy.kotlin.runtime.retries.StandardRetryStrategy
import aws.smithy.kotlin.runtime.retries.delay.DelayProvider
import aws.smithy.kotlin.runtime.retries.policy.StandardRetryPolicy
import aws.smithy.kotlin.runtime.time.Clock
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.TimestampFormat
import aws.smithy.kotlin.runtime.time.until
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class ClockSkewTooGreatException : SdkBaseException()

/**
 * Integration tests for clock skew detection and correction.
 *
 * Uses a mock HTTP engine that simulates a skew-aware server: it checks the signing timestamp on each request and
 * returns `RequestTimeTooSkewed` if the request time is more than 4 minutes from the server's time, otherwise 200. The
 * server always returns its time in the `Date` header.
 */
class ClockSkewIntegrationTest {
    private val clientTime = Instant.fromEpochSeconds(1000)
    private val testClock = object : Clock {
        override fun now(): Instant = clientTime
    }

    /**
     * Simulates signing by reading the same signing clock used by the real signer and sharing its time with the mock
     * engine via [SkewServer.lastSigningTime].
     */
    private class MockSigningInterceptor(
        private val clock: Clock,
        private val server: SkewServer,
    ) : HttpInterceptor {
        override suspend fun modifyBeforeSigning(
            context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
        ): HttpRequest {
            server.lastSigningTime = context.executionContext
                .getOrNull(AwsSigningAttributes.SigningClock)
                ?.now()
                ?: clock.now()
            return context.protocolRequest.toBuilder().apply {
                headers["x-amz-date"] = server.lastSigningTime.format(TimestampFormat.ISO_8601_CONDENSED)
            }.build()
        }
    }

    /**
     * Inspects the HTTP response and, if it's an error, returns a [Result.failure] with the appropriate error code.
     * Simulates what the real deserialization/error-handling middleware does.
     */
    private class MockErrorInterceptor : HttpInterceptor {
        override suspend fun modifyBeforeAttemptCompletion(
            context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>,
        ): Result<Any> {
            val response = context.protocolResponse ?: return context.response
            if (response.status.value in 200..299) return context.response
            val ex = ClockSkewTooGreatException()
            ex.sdkErrorMetadata.attributes[ServiceErrorMetadata.ErrorCode] = "RequestTimeTooSkewed"
            return Result.failure(ex)
        }
    }

    private class SkewServer(
        private val clientTime: Instant,
        var serverTime: Instant,
        var responseTime: Instant = clientTime,
    ) {
        var acceptAll: Boolean = false
        var attempts = 0
            private set
        var lastSigningTime: Instant = Instant.fromEpochSeconds(0)

        fun reset() {
            attempts = 0
        }

        fun buildClient(): SdkHttpClient {
            val server = this
            val engine = TestEngine { _, request ->
                server.attempts++
                val reqTime = server.lastSigningTime
                val diff = reqTime.until(server.serverTime)

                val dateHeader = server.serverTime.format(TimestampFormat.RFC_5322)
                val (status, body) = if (!server.acceptAll && diff.absoluteValue > 4.minutes) {
                    HttpStatusCode(403, "Forbidden") to """{"__type":"RequestTimeTooSkewed","message":"skewed"}"""
                } else {
                    HttpStatusCode.OK to "{}"
                }

                val responseBody = body.encodeToByteArray()
                val httpBody = object : HttpBody.SourceContent() {
                    override val contentLength: Long = responseBody.size.toLong()
                    override fun readFrom(): SdkSource = responseBody.source()
                    override val isOneShot: Boolean get() = false
                }
                val resp = HttpResponse(status, Headers { append("Date", dateHeader) }, httpBody)
                HttpCall(request, resp, clientTime, responseTime)
            }
            return SdkHttpClient(engine)
        }
    }

    private fun buildOp(
        clockSkewInterceptor: ClockSkewInterceptor?,
        server: SkewServer,
        maxAttempts: Int = 3,
        beforeClockSkewInterceptor: HttpInterceptor? = null,
        afterClockSkewInterceptor: HttpInterceptor? = null,
    ): SdkHttpOperation<Unit, Unit> {
        val op = SdkHttpOperation.build<Unit, Unit> {
            serializeWith = object : HttpSerializer.NonStreaming<Unit> {
                override fun serialize(
                    context: ExecutionContext,
                    input: Unit,
                ): HttpRequestBuilder = HttpRequestBuilder()
            }
            deserializeWith = object : HttpDeserializer.NonStreaming<Unit> {
                override fun deserialize(context: ExecutionContext, call: HttpCall, payload: ByteArray?): Unit = Unit
            }
            operationName = "TestOperation"
            serviceName = "TestService"
        }

        op.execution.retryStrategy = StandardRetryStrategy {
            this.maxAttempts = maxAttempts
            delayProvider = object : DelayProvider {
                override val config = object : DelayProvider.Config {
                    override fun toBuilderApplicator(): DelayProvider.Config.Builder.() -> Unit = {}
                }
                override suspend fun backoff(attempt: Int) {}
            }
        }
        op.execution.retryPolicy = StandardRetryPolicy.Default

        // Order matters: MockErrorInterceptor must run before ClockSkewInterceptor in modifyBeforeAttemptCompletion so
        // the skew interceptor sees the error result. ClockSkewInterceptor must run before MockSigningInterceptor in
        // modifyBeforeSigning so the skew is applied to context before the mock signer captures the signing time.
        op.interceptors.add(MockErrorInterceptor())
        beforeClockSkewInterceptor?.let(op.interceptors::add)
        clockSkewInterceptor?.let(op.interceptors::add)
        afterClockSkewInterceptor?.let(op.interceptors::add)
        op.interceptors.add(MockSigningInterceptor(testClock, server))

        return op
    }

    /**
     * Test 1: Client time and server time are the same. A single request succeeds on the first attempt with no
     * correction.
     */
    @Test
    fun testNoSkew() = runTest {
        val server = SkewServer(clientTime, clientTime)
        val client = server.buildClient()
        val interceptor = ClockSkewInterceptor(testClock)

        buildOp(interceptor, server).roundTrip(client, Unit)
        assertEquals(1, server.attempts)
    }

    /**
     * Test 2: Server is offset by -5 minutes from the client. Retries enabled (`maxAttempts = 3`). Consists of 4 calls:
     * calls:
     *
     * 1. 2 attempts. First attempt is skewed, retry with corrected offset succeeds.
     * 2. 1 attempt. Stored offset from op 1 is applied, first attempt succeeds.
     * 3. Error. Server clock fixed, stale offset causes skew and is healed without a retry.
     * 4. 1 attempt. Healed offset sticks, first attempt succeeds.
     */
    @Test
    fun testSkewCorrectionWithRetries() = runTest {
        val server = SkewServer(clientTime, clientTime - 5.minutes)
        val client = server.buildClient()
        val interceptor = ClockSkewInterceptor(testClock)

        // Op 1: skew triggers retry, corrects on attempt 2
        buildOp(interceptor, server).roundTrip(client, Unit)
        assertEquals(2, server.attempts)

        // Op 2: stored offset lets first attempt succeed
        server.reset()
        buildOp(interceptor, server).roundTrip(client, Unit)
        assertEquals(1, server.attempts)

        // Op 3: server clock fixed, stale offset causes an error and is healed without a retry
        server.responseTime = clientTime + 1.minutes
        server.serverTime = server.responseTime
        server.reset()
        assertFailsWith<ClockSkewTooGreatException> {
            buildOp(interceptor, server).roundTrip(client, Unit)
        }
        assertEquals(1, server.attempts)

        // Op 4: healed offset sticks
        server.reset()
        buildOp(interceptor, server).roundTrip(client, Unit)
        assertEquals(1, server.attempts)
    }

    /**
     * Test 3: Same as test 2 but with no retries (`maxAttempts = 1`). The offset should still be saved/healed even when
     * the operation itself fails. Consists of 4 calls:
     *
     * 1. Error. Skewed, no retry budget, but offset is saved.
     * 2. Success. Saved offset applied, first attempt succeeds.
     * 3. Error. Stale offset causes skew, no retry budget, but offset is healed.
     * 4. Success. Healed offset sticks, first attempt succeeds.
     */
    @Test
    fun testSkewCorrectionWithoutRetries() = runTest {
        val server = SkewServer(clientTime, clientTime - 5.minutes)
        val client = server.buildClient()
        val interceptor = ClockSkewInterceptor(testClock)

        // Op 1: skew detected, no retry budget, but offset is saved
        assertFailsWith<ClockSkewTooGreatException> {
            buildOp(interceptor, server, maxAttempts = 1).roundTrip(client, Unit)
        }
        assertEquals(1, server.attempts)

        // Op 2: saved offset applied, succeeds
        server.reset()
        buildOp(interceptor, server, maxAttempts = 1).roundTrip(client, Unit)
        assertEquals(1, server.attempts)

        // Op 3: server clock fixed, stale offset causes skew, fails but heals
        server.responseTime = clientTime + 1.minutes
        server.serverTime = server.responseTime
        server.reset()
        assertFailsWith<ClockSkewTooGreatException> {
            buildOp(interceptor, server, maxAttempts = 1).roundTrip(client, Unit)
        }
        assertEquals(1, server.attempts)

        // Op 4: healed offset sticks
        server.reset()
        buildOp(interceptor, server, maxAttempts = 1).roundTrip(client, Unit)
        assertEquals(1, server.attempts)
    }

    @Test
    fun testSuccessfulResponseSilentlyHealsStaleSkew() = runTest {
        val server = SkewServer(clientTime, clientTime - 5.minutes)
        val client = server.buildClient()
        val interceptor = ClockSkewInterceptor(testClock)

        buildOp(interceptor, server).roundTrip(client, Unit)

        server.responseTime = clientTime + 1.minutes
        server.serverTime = server.responseTime
        server.acceptAll = true
        server.reset()
        buildOp(interceptor, server).roundTrip(client, Unit)
        assertEquals(clientTime - 5.minutes, server.lastSigningTime)
        assertEquals(1, server.attempts)

        server.acceptAll = false
        server.reset()
        buildOp(interceptor, server).roundTrip(client, Unit)
        assertEquals(clientTime, server.lastSigningTime)
        assertEquals(1, server.attempts)
    }

    @Test
    fun testClockSkewCorrectionCanBeDisabled() = runTest {
        val server = SkewServer(clientTime, clientTime - 5.minutes)
        val client = server.buildClient()

        assertFailsWith<ClockSkewTooGreatException> {
            buildOp(null, server).roundTrip(client, Unit)
        }
        assertEquals(1, server.attempts)
        assertEquals(clientTime, server.lastSigningTime)
    }

    @Test
    fun testLatestResponseHeadersWinAcrossConcurrentOperations() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        val earlierResponseReachedClockSkew = CompletableDeferred<Unit>()
        val releaseEarlierResponse = CompletableDeferred<Unit>()
        val pauseBeforeClockSkew = object : HttpInterceptor {
            override suspend fun modifyBeforeDeserialization(
                context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>,
            ): HttpResponse {
                earlierResponseReachedClockSkew.complete(Unit)
                releaseEarlierResponse.await()
                return context.protocolResponse
            }
        }

        val earlierServer = SkewServer(clientTime, clientTime + 5.minutes).apply { acceptAll = true }
        val earlierOperation = async {
            buildOp(interceptor, earlierServer, beforeClockSkewInterceptor = pauseBeforeClockSkew)
                .roundTrip(earlierServer.buildClient(), Unit)
        }
        earlierResponseReachedClockSkew.await()

        val latestResponseTime = clientTime + 1.minutes
        val latestServer = SkewServer(
            clientTime,
            serverTime = latestResponseTime + 7.minutes,
            responseTime = latestResponseTime,
        ).apply { acceptAll = true }
        buildOp(interceptor, latestServer).roundTrip(latestServer.buildClient(), Unit)

        releaseEarlierResponse.complete(Unit)
        earlierOperation.await()

        val observer = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(interceptor, observer).roundTrip(observer.buildClient(), Unit)
        assertEquals(clientTime + 7.minutes, observer.lastSigningTime)
    }

    @Test
    fun testOperationSkewIsSeededBeforeRetryLoopContinues() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        val warmupServer = SkewServer(clientTime, clientTime + 5.minutes).apply { acceptAll = true }
        buildOp(interceptor, warmupServer).roundTrip(warmupServer.buildClient(), Unit)

        var skewSeenInRetryLoop: Duration? = null
        val captureSkew = object : HttpInterceptor {
            override suspend fun modifyBeforeRetryLoop(
                context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
            ): HttpRequest {
                skewSeenInRetryLoop = context.executionContext.getOrNull(HttpOperationContext.ClockSkew)
                return context.protocolRequest
            }
        }
        val observer = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(interceptor, observer, afterClockSkewInterceptor = captureSkew)
            .roundTrip(observer.buildClient(), Unit)

        assertEquals(5.minutes, skewSeenInRetryLoop)
    }

    @Test
    fun testConcurrentOperationCannotChangeSnapshot() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        val warmupServer = SkewServer(clientTime, clientTime + 5.minutes).apply { acceptAll = true }
        buildOp(interceptor, warmupServer).roundTrip(warmupServer.buildClient(), Unit)

        val snapshotTaken = CompletableDeferred<Unit>()
        val releaseOperation = CompletableDeferred<Unit>()
        val pauseAfterSnapshot = object : HttpInterceptor {
            override suspend fun modifyBeforeRetryLoop(
                context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
            ): HttpRequest {
                assertEquals(5.minutes, context.executionContext[HttpOperationContext.ClockSkew])
                snapshotTaken.complete(Unit)
                releaseOperation.await()
                return context.protocolRequest
            }
        }

        val firstServer = SkewServer(clientTime, clientTime + 5.minutes).apply { acceptAll = true }
        val firstOperation = async {
            buildOp(interceptor, firstServer, afterClockSkewInterceptor = pauseAfterSnapshot)
                .roundTrip(firstServer.buildClient(), Unit)
        }
        snapshotTaken.await()

        val concurrentResponseTime = clientTime + 1.minutes
        val concurrentServer = SkewServer(
            clientTime,
            serverTime = concurrentResponseTime + 7.minutes,
            responseTime = concurrentResponseTime,
        ).apply { acceptAll = true }
        buildOp(interceptor, concurrentServer).roundTrip(concurrentServer.buildClient(), Unit)

        releaseOperation.complete(Unit)
        firstOperation.await()
        assertEquals(clientTime + 5.minutes, firstServer.lastSigningTime)

        val observer = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(interceptor, observer).roundTrip(observer.buildClient(), Unit)
        assertEquals(clientTime + 7.minutes, observer.lastSigningTime)
    }

    @Test
    fun testClientSkewIsNotSharedAcrossInterceptorInstances() = runTest {
        val firstInterceptor = ClockSkewInterceptor(testClock)
        val skewedServer = SkewServer(clientTime, clientTime + 5.minutes).apply { acceptAll = true }
        buildOp(firstInterceptor, skewedServer).roundTrip(skewedServer.buildClient(), Unit)

        val secondInterceptor = ClockSkewInterceptor(testClock)
        val observer = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(secondInterceptor, observer).roundTrip(observer.buildClient(), Unit)

        assertEquals(clientTime, observer.lastSigningTime)
    }

    @Test
    fun testInvalidCandidatePreservesOperationAndClientSkew() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        val warmupServer = SkewServer(clientTime, clientTime + 5.minutes).apply { acceptAll = true }
        buildOp(interceptor, warmupServer).roundTrip(warmupServer.buildClient(), Unit)

        val invalidServer = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        val invalidClient = SdkHttpClient(
            TestEngine { _, request ->
                val headers = Headers {
                    append("Date", (clientTime + 7.minutes).format(TimestampFormat.RFC_5322))
                    append("Age", "0")
                }
                HttpCall(request, HttpResponse(HttpStatusCode.OK, headers, HttpBody.Empty), clientTime, clientTime)
            },
        )
        val invalidOperation = buildOp(interceptor, invalidServer)
        invalidOperation.roundTrip(invalidClient, Unit)
        assertEquals(5.minutes, invalidOperation.context[HttpOperationContext.ClockSkew])

        val observer = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(interceptor, observer).roundTrip(observer.buildClient(), Unit)
        assertEquals(clientTime + 5.minutes, observer.lastSigningTime)
    }

    @Test
    fun testAttemptCandidateDoesNotLeakIntoRetry() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        val signingObserver = SkewServer(clientTime, clientTime)
        var attempts = 0
        val client = SdkHttpClient(
            TestEngine { _, request ->
                attempts++
                val headers = if (attempts == 1) {
                    Headers { append("Date", (clientTime + 5.minutes).format(TimestampFormat.RFC_5322)) }
                } else {
                    Headers.Empty
                }
                HttpCall(
                    request,
                    HttpResponse(HttpStatusCode.Forbidden, headers, HttpBody.Empty),
                    clientTime,
                    clientTime,
                )
            },
        )
        val operation = buildOp(interceptor, signingObserver)

        assertFailsWith<ClockSkewTooGreatException> {
            operation.roundTrip(client, Unit)
        }
        assertEquals(2, attempts)
        assertEquals(5.minutes, operation.context[HttpOperationContext.ClockSkew])
    }

    @Test
    fun testCandidateFromModifiedResponseIsUsedForRetry() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        val copyResponse = object : HttpInterceptor {
            override suspend fun modifyBeforeDeserialization(
                context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>,
            ): HttpResponse = context.protocolResponse.copy()
        }
        val server = SkewServer(clientTime, clientTime - 5.minutes)

        buildOp(interceptor, server, beforeClockSkewInterceptor = copyResponse)
            .roundTrip(server.buildClient(), Unit)

        assertEquals(2, server.attempts)
    }

    @Test
    fun testSigningClockObservesOperationSkewUpdates() = runTest {
        val interceptor = ClockSkewInterceptor(testClock)
        var initialSigningTime: Instant? = null
        var updatedSigningTime: Instant? = null
        val observeSigningClock = object : HttpInterceptor {
            override suspend fun modifyBeforeSigning(
                context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
            ): HttpRequest {
                val signingClock = context.executionContext[AwsSigningAttributes.SigningClock]
                initialSigningTime = signingClock.now()
                context.executionContext[HttpOperationContext.ClockSkew] = 5.minutes
                updatedSigningTime = signingClock.now()
                return context.protocolRequest
            }
        }

        val server = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(interceptor, server, afterClockSkewInterceptor = observeSigningClock)
            .roundTrip(server.buildClient(), Unit)

        assertEquals(clientTime, initialSigningTime)
        assertEquals(clientTime + 5.minutes, updatedSigningTime)
    }

    @Test
    fun testCallerProvidedSigningClockTakesPrecedence() = runTest {
        val explicitTime = clientTime + 7.minutes
        val explicitClock = object : Clock {
            override fun now(): Instant = explicitTime
        }
        val setExplicitClock = object : HttpInterceptor {
            override suspend fun modifyBeforeSigning(
                context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
            ): HttpRequest {
                context.executionContext[AwsSigningAttributes.SigningClock] = explicitClock
                return context.protocolRequest
            }
        }
        val verifyExplicitClock = object : HttpInterceptor {
            override suspend fun modifyBeforeSigning(
                context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
            ): HttpRequest {
                assertEquals(explicitTime, context.executionContext[AwsSigningAttributes.SigningClock].now())
                assertNull(context.executionContext.getOrNull(HttpOperationContext.ClockSkewApproximateSigningTime))
                return context.protocolRequest
            }
        }

        val interceptor = ClockSkewInterceptor(testClock)
        val server = SkewServer(clientTime, clientTime).apply { acceptAll = true }
        buildOp(
            interceptor,
            server,
            beforeClockSkewInterceptor = setExplicitClock,
            afterClockSkewInterceptor = verifyExplicitClock,
        ).roundTrip(server.buildClient(), Unit)
    }
}
