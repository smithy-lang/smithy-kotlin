/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.awsprotocol

import aws.smithy.kotlin.runtime.SdkBaseException
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpCall
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.SdkHttpClient
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpDeserializer
import aws.smithy.kotlin.runtime.http.operation.HttpSerializer
import aws.smithy.kotlin.runtime.http.operation.SdkHttpOperation
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import aws.smithy.kotlin.runtime.retries.StandardRetryStrategy
import aws.smithy.kotlin.runtime.retries.delay.DelayProvider
import aws.smithy.kotlin.runtime.retries.policy.StandardRetryPolicy
import aws.smithy.kotlin.runtime.time.Clock
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.TimestampFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Exercises the accepted clock-skew behavior through the real interceptor and retry pipeline. */
class ClockSkewConformanceTest {
    @Test
    fun testAcceptedCases() = runTest {
        acceptedCases.forEach { testCase ->
            val clock = FixtureClock()
            val interceptor = ClockSkewInterceptor(clock)
            if (testCase.initialClientSkew != Duration.ZERO) seedClientSkew(interceptor, clock, testCase.initialClientSkew)

            testCase.operations.forEachIndexed { operationIndex, operation ->
                val label = "${testCase.description}, operation ${operationIndex + 1}"
                val server = FixtureServer(operation.attempts)
                val sdkOperation = buildOperation(interceptor, clock, server, operation.maxAttempts)

                when (operation.expectedOutcome) {
                    Outcome.Success -> sdkOperation.roundTrip(server.buildClient(), Unit)
                    Outcome.Error -> assertFailsWith<SdkBaseException>(label) {
                        sdkOperation.roundTrip(server.buildClient(), Unit)
                    }
                }

                assertEquals(operation.attempts.size, server.attemptCount, "$label attempt count")
                assertEquals(
                    operation.attempts.map(FixtureAttempt::expectedSigningTime),
                    server.signingTimes,
                    "$label signing times",
                )
                assertClientSkew(interceptor, clock, operation.expectedClientSkew, "$label ClientSkew")
            }
        }
    }

    @Test
    fun testAllClockSkewErrorCodes() = runTest {
        clockSkewErrorCodes.forEach { errorCode ->
            val clock = FixtureClock()
            val interceptor = ClockSkewInterceptor(clock)
            val attempts = retryingAttempts(301.seconds, errorCode)
            val server = FixtureServer(attempts)

            buildOperation(interceptor, clock, server, maxAttempts = 2).roundTrip(server.buildClient(), Unit)

            assertEquals(2, server.attemptCount, "$errorCode should be retried")
            assertEquals(attempts.map(FixtureAttempt::expectedSigningTime), server.signingTimes)
            assertClientSkew(interceptor, clock, 301.seconds, "$errorCode ClientSkew")
        }
    }

    @Test
    fun testClientSkewIsNotSharedAcrossClients() = runTest {
        val firstClock = FixtureClock()
        val firstClient = ClockSkewInterceptor(firstClock)
        seedClientSkew(firstClient, firstClock, 5.minutes)

        val secondClock = FixtureClock()
        val secondClient = ClockSkewInterceptor(secondClock)

        assertClientSkew(firstClient, firstClock, 5.minutes, "first client")
        assertClientSkew(secondClient, secondClock, Duration.ZERO, "second client")
    }

    private suspend fun seedClientSkew(
        interceptor: ClockSkewInterceptor,
        clock: FixtureClock,
        skew: Duration,
    ) {
        val attempt = FixtureAttempt(
            requestTime = ORIGIN,
            responseTime = ORIGIN + 1.seconds,
            expectedSigningTime = ORIGIN,
            response = FixtureResponse.success(serverTime = ORIGIN + 1.seconds + skew),
        )
        val server = FixtureServer(listOf(attempt))
        buildOperation(interceptor, clock, server, maxAttempts = 1).roundTrip(server.buildClient(), Unit)
    }

    private suspend fun assertClientSkew(
        interceptor: ClockSkewInterceptor,
        clock: FixtureClock,
        expected: Duration,
        message: String,
    ) {
        val rawTime = ORIGIN + 10.seconds
        var observed: Instant? = null
        val observer = object : HttpInterceptor {
            override suspend fun modifyBeforeSigning(
                context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
            ): HttpRequest {
                clock.currentTime = rawTime
                observed = context.executionContext[AwsSigningAttributes.SigningClock].now()
                return context.protocolRequest
            }
        }
        val client = SdkHttpClient(
            TestEngine { _, request ->
                HttpCall(
                    request,
                    HttpResponse(HttpStatusCode.OK, Headers.Empty, HttpBody.Empty),
                    rawTime,
                    rawTime,
                )
            },
        )
        val operation = newOperation(maxAttempts = 1).apply {
            interceptors.add(interceptor)
            interceptors.add(observer)
        }

        operation.roundTrip(client, Unit)
        assertEquals(rawTime + expected, assertNotNull(observed, message), message)
    }

    private fun buildOperation(
        interceptor: ClockSkewInterceptor,
        clock: FixtureClock,
        server: FixtureServer,
        maxAttempts: Int,
    ): SdkHttpOperation<Unit, Unit> = newOperation(maxAttempts).apply {
        interceptors.add(FixtureErrorInterceptor(server))
        interceptors.add(interceptor)
        interceptors.add(FixtureSigningInterceptor(clock, server))
    }

    private fun newOperation(maxAttempts: Int): SdkHttpOperation<Unit, Unit> {
        val operation = SdkHttpOperation.build<Unit, Unit> {
            serializeWith = object : HttpSerializer.NonStreaming<Unit> {
                override fun serialize(
                    context: ExecutionContext,
                    input: Unit,
                ): HttpRequestBuilder = HttpRequestBuilder()
            }
            deserializeWith = object : HttpDeserializer.NonStreaming<Unit> {
                override fun deserialize(
                    context: ExecutionContext,
                    call: HttpCall,
                    payload: ByteArray?,
                ) = Unit
            }
            operationName = "ClockSkewConformance"
            serviceName = "ClockSkewConformance"
        }
        operation.execution.retryStrategy = StandardRetryStrategy {
            this.maxAttempts = maxAttempts
            delayProvider = NoDelayProvider
        }
        operation.execution.retryPolicy = StandardRetryPolicy.Default
        return operation
    }

    private class FixtureSigningInterceptor(
        private val clock: FixtureClock,
        private val server: FixtureServer,
    ) : HttpInterceptor {
        override suspend fun modifyBeforeSigning(
            context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
        ): HttpRequest {
            clock.currentTime = server.nextAttempt.requestTime
            server.signingTimes.add(context.executionContext[AwsSigningAttributes.SigningClock].now())
            return context.protocolRequest
        }
    }

    private class FixtureErrorInterceptor(private val server: FixtureServer) : HttpInterceptor {
        override suspend fun modifyBeforeAttemptCompletion(
            context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>,
        ): Result<Any> {
            val response = server.lastResponse ?: return context.response
            if (response.statusCode in 200..299) return context.response

            val exception = SdkBaseException()
            response.errorCode?.let {
                exception.sdkErrorMetadata.attributes[ServiceErrorMetadata.ErrorCode] = it
            }
            return Result.failure(exception)
        }
    }

    private class FixtureServer(private val attempts: List<FixtureAttempt>) {
        val signingTimes = mutableListOf<Instant>()
        var attemptCount: Int = 0
            private set
        var lastResponse: FixtureResponse? = null
            private set

        val nextAttempt: FixtureAttempt
            get() = attempts.getOrElse(attemptCount) {
                error("received unexpected attempt ${attemptCount + 1}")
            }

        fun buildClient(): SdkHttpClient = SdkHttpClient(
            TestEngine { _, request ->
                val attempt = nextAttempt
                attemptCount++
                lastResponse = attempt.response
                val headers = Headers {
                    attempt.response.dateHeader?.let { append("Date", it) }
                    attempt.response.age?.let { append("Age", it) }
                }
                HttpCall(
                    request,
                    HttpResponse(
                        HttpStatusCode(attempt.response.statusCode, "fixture"),
                        headers,
                        HttpBody.Empty,
                    ),
                    attempt.requestTime,
                    attempt.responseTime,
                )
            },
        )
    }

    private class FixtureClock : Clock {
        var currentTime: Instant = ORIGIN
        override fun now(): Instant = currentTime
    }

    private companion object {
        val ORIGIN: Instant = Instant.fromIso8601("2026-01-01T00:00:00Z")

        val NoDelayProvider = object : DelayProvider {
            override val config = object : DelayProvider.Config {
                override fun toBuilderApplicator(): DelayProvider.Config.Builder.() -> Unit = {}
            }

            override suspend fun backoff(attempt: Int) {}
        }

        val clockSkewErrorCodes = listOf(
            "InvalidSignatureException",
            "SignatureDoesNotMatch",
            "AuthFailure",
            "RequestTimeTooSkewed",
            "AccessDeniedException",
            "RequestExpired",
            "RequestInTheFuture",
        )

        val acceptedCases: List<FixtureCase> = listOf(
            FixtureCase(
                description = "response receipt time determines the candidate",
                operations = listOf(
                    FixtureOperation(
                        attempts = listOf(
                            FixtureAttempt(
                                requestTime = ORIGIN,
                                responseTime = ORIGIN + 620.seconds,
                                expectedSigningTime = ORIGIN,
                                response = FixtureResponse.success(ORIGIN + 620.seconds),
                            ),
                        ),
                        expectedClientSkew = Duration.ZERO,
                    ),
                ),
            ),
            FixtureCase(
                description = "a retry learns skew and the next operation reuses it",
                operations = listOf(
                    FixtureOperation(
                        attempts = retryingAttempts(5.minutes, "RequestTimeTooSkewed"),
                        expectedClientSkew = 5.minutes,
                    ),
                    FixtureOperation(
                        attempts = listOf(
                            FixtureAttempt(
                                requestTime = ORIGIN + 60.seconds,
                                responseTime = ORIGIN + 62.seconds,
                                expectedSigningTime = ORIGIN + 360.seconds,
                                response = FixtureResponse.success(ORIGIN + 362.seconds),
                            ),
                        ),
                        expectedClientSkew = 5.minutes,
                    ),
                ),
            ),
            FixtureCase(
                description = "no retry budget still updates ClientSkew",
                operations = listOf(
                    FixtureOperation(
                        maxAttempts = 1,
                        attempts = listOf(clockSkewErrorAttempt(5.minutes)),
                        expectedClientSkew = 5.minutes,
                        expectedOutcome = Outcome.Error,
                    ),
                ),
            ),
            thresholdCase(4.minutes, shouldRetry = false),
            thresholdCase(-4.minutes, shouldRetry = false),
            thresholdCase(241.seconds, shouldRetry = true),
            thresholdCase((-241).seconds, shouldRetry = true),
            FixtureCase(
                description = "Age zero rejects the candidate and preserves ClientSkew",
                initialClientSkew = 2.minutes,
                operations = listOf(
                    FixtureOperation(
                        attempts = listOf(
                            FixtureAttempt(
                                requestTime = ORIGIN,
                                responseTime = ORIGIN + 1.seconds,
                                expectedSigningTime = ORIGIN + 2.minutes,
                                response = FixtureResponse.success(ORIGIN + 6.minutes, age = "0"),
                            ),
                        ),
                        expectedClientSkew = 2.minutes,
                    ),
                ),
            ),
            durationBoundaryCase(elapsed = 15.minutes, expectedSkew = 5.minutes),
            durationBoundaryCase(elapsed = 15.minutes + 1.seconds, expectedSkew = 2.minutes),
            FixtureCase(
                description = "negative elapsed time is accepted",
                operations = listOf(
                    FixtureOperation(
                        attempts = listOf(
                            FixtureAttempt(
                                requestTime = ORIGIN + 10.seconds,
                                responseTime = ORIGIN,
                                expectedSigningTime = ORIGIN + 10.seconds,
                                response = FixtureResponse.success(ORIGIN + 5.minutes),
                            ),
                        ),
                        expectedClientSkew = 5.minutes,
                    ),
                ),
            ),
            FixtureCase(
                description = "an invalid Date preserves the existing skew",
                initialClientSkew = 2.minutes,
                operations = listOf(
                    FixtureOperation(
                        attempts = listOf(
                            FixtureAttempt(
                                requestTime = ORIGIN,
                                responseTime = ORIGIN + 1.seconds,
                                expectedSigningTime = ORIGIN + 2.minutes,
                                response = FixtureResponse(statusCode = 200, dateHeader = "not-a-date"),
                            ),
                        ),
                        expectedClientSkew = 2.minutes,
                    ),
                ),
            ),
            FixtureCase(
                description = "the previous attempt candidate is cleared",
                operations = listOf(
                    FixtureOperation(
                        attempts = listOf(
                            clockSkewErrorAttempt(5.minutes),
                            FixtureAttempt(
                                requestTime = ORIGIN + 2.seconds,
                                responseTime = ORIGIN + 4.seconds,
                                expectedSigningTime = ORIGIN + 302.seconds,
                                response = FixtureResponse(
                                    statusCode = 403,
                                    errorCode = "RequestTimeTooSkewed",
                                ),
                            ),
                        ),
                        expectedClientSkew = 5.minutes,
                        expectedOutcome = Outcome.Error,
                    ),
                ),
            ),
        )

        fun thresholdCase(skew: Duration, shouldRetry: Boolean): FixtureCase {
            val attempts = if (shouldRetry) {
                retryingAttempts(skew, "InvalidSignatureException")
            } else {
                listOf(clockSkewErrorAttempt(skew, "InvalidSignatureException"))
            }
            return FixtureCase(
                description = "${skew.inWholeSeconds}-second skew ${if (shouldRetry) "is" else "is not"} retried",
                operations = listOf(
                    FixtureOperation(
                        attempts = attempts,
                        expectedClientSkew = skew,
                        expectedOutcome = if (shouldRetry) Outcome.Success else Outcome.Error,
                    ),
                ),
            )
        }

        fun durationBoundaryCase(elapsed: Duration, expectedSkew: Duration): FixtureCase = FixtureCase(
            description = "${elapsed.inWholeSeconds}-second request duration boundary",
            initialClientSkew = 2.minutes,
            operations = listOf(
                FixtureOperation(
                    attempts = listOf(
                        FixtureAttempt(
                            requestTime = ORIGIN,
                            responseTime = ORIGIN + elapsed,
                            expectedSigningTime = ORIGIN + 2.minutes,
                            response = FixtureResponse.success(ORIGIN + elapsed + 5.minutes),
                        ),
                    ),
                    expectedClientSkew = expectedSkew,
                ),
            ),
        )

        fun retryingAttempts(skew: Duration, errorCode: String): List<FixtureAttempt> = listOf(
            clockSkewErrorAttempt(skew, errorCode),
            FixtureAttempt(
                requestTime = ORIGIN + 2.seconds,
                responseTime = ORIGIN + 4.seconds,
                expectedSigningTime = ORIGIN + 2.seconds + skew,
                response = FixtureResponse.success(ORIGIN + 4.seconds + skew),
            ),
        )

        fun clockSkewErrorAttempt(
            skew: Duration,
            errorCode: String = "RequestTimeTooSkewed",
        ): FixtureAttempt = FixtureAttempt(
            requestTime = ORIGIN,
            responseTime = ORIGIN + 2.seconds,
            expectedSigningTime = ORIGIN,
            response = FixtureResponse.error(ORIGIN + 2.seconds + skew, errorCode),
        )
    }
}

private data class FixtureCase(
    val description: String,
    val initialClientSkew: Duration = Duration.ZERO,
    val operations: List<FixtureOperation>,
)

private data class FixtureOperation(
    val maxAttempts: Int = 3,
    val attempts: List<FixtureAttempt>,
    val expectedClientSkew: Duration,
    val expectedOutcome: Outcome = Outcome.Success,
)

private data class FixtureAttempt(
    val requestTime: Instant,
    val responseTime: Instant,
    val expectedSigningTime: Instant,
    val response: FixtureResponse,
)

private data class FixtureResponse(
    val statusCode: Int,
    val dateHeader: String? = null,
    val age: String? = null,
    val errorCode: String? = null,
) {
    companion object {
        fun success(serverTime: Instant, age: String? = null): FixtureResponse = FixtureResponse(200, serverTime.format(TimestampFormat.RFC_5322), age)

        fun error(serverTime: Instant, errorCode: String): FixtureResponse = FixtureResponse(403, serverTime.format(TimestampFormat.RFC_5322), errorCode = errorCode)
    }
}

private enum class Outcome { Success, Error }
