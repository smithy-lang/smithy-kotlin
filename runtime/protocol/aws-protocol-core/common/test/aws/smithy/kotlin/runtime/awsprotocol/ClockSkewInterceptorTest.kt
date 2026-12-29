/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.awsprotocol

import aws.smithy.kotlin.runtime.SdkBaseException
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.awsprotocol.ClockSkewInterceptor.Companion.CLOCK_SKEW_THRESHOLD
import aws.smithy.kotlin.runtime.awsprotocol.ClockSkewInterceptor.Companion.MAXIMUM_TRUSTED_REQUEST_DURATION
import aws.smithy.kotlin.runtime.awsprotocol.ClockSkewInterceptor.Companion.isRetryableClockSkew
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.*
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.until
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val CLOCK_SKEW_ERROR_CODE = "InvalidSignatureException"

class ClockSkewInterceptorTest {
    @Test
    fun testClockSkewErrorCodes() {
        listOf(
            "InvalidSignatureException",
            "SignatureDoesNotMatch",
            "AuthFailure",
            "RequestTimeTooSkewed",
            "RequestExpired",
            "RequestInTheFuture",
            "AccessDeniedException",
        ).forEach {
            assertTrue(5.minutes.isRetryableClockSkew(it), "$it should be retryable")
        }

        listOf(
            "RequestThrottled",
        ).forEach {
            assertFalse(5.minutes.isRetryableClockSkew(it), "$it should not be retryable")
        }
    }

    @Test
    fun testSkewThreshold() {
        assertFalse(CLOCK_SKEW_THRESHOLD.isRetryableClockSkew(CLOCK_SKEW_ERROR_CODE))
        assertFalse((-CLOCK_SKEW_THRESHOLD).isRetryableClockSkew(CLOCK_SKEW_ERROR_CODE))
        assertFalse((CLOCK_SKEW_THRESHOLD - 1.seconds).isRetryableClockSkew(CLOCK_SKEW_ERROR_CODE))
        assertTrue((CLOCK_SKEW_THRESHOLD + 1.seconds).isRetryableClockSkew(CLOCK_SKEW_ERROR_CODE))
        assertTrue((-(CLOCK_SKEW_THRESHOLD + 1.seconds)).isRetryableClockSkew(CLOCK_SKEW_ERROR_CODE))

        listOf("RequestExpired", "RequestInTheFuture").forEach {
            assertFalse(CLOCK_SKEW_THRESHOLD.isRetryableClockSkew(it), "$it should require more than four minutes")
            assertTrue((CLOCK_SKEW_THRESHOLD + 1.seconds).isRetryableClockSkew(it), "$it should retry above four minutes")
        }
    }

    private suspend fun testRoundTrip(
        serverTimeString: String?,
        clientTimeString: String,
        httpStatusCode: HttpStatusCode,
        expectException: Boolean,
        errorCode: String = CLOCK_SKEW_ERROR_CODE,
        responseDelay: Duration = Duration.ZERO,
        age: String? = null,
    ) {
        val serverTime = serverTimeString?.let { runCatching { Instant.fromRfc5322(it) }.getOrNull() }
        val clientTime = Instant.fromIso8601(clientTimeString)

        val client = getMockClient(
            "bla".encodeToByteArray(),
            Headers {
                serverTimeString?.let { append("Date", it) }
                age?.let { append("Age", it) }
            },
            httpStatusCode,
            clientTime,
            clientTime + responseDelay,
        )

        val req = HttpRequestBuilder().apply {
            body = "<Foo>bar</Foo>".encodeToByteArray().toHttpBody()
        }
        req.headers.append("x-amz-date", clientTimeString)

        val op = newTestOperation<Unit, Unit>(req, Unit)

        val clockSkewException = SdkBaseException()
        clockSkewException.sdkErrorMetadata.attributes[ServiceErrorMetadata.ErrorCode] =
            errorCode
        op.interceptors.add(FailedResultInterceptor(clockSkewException))

        op.interceptors.add(ClockSkewInterceptor())

        if (expectException) {
            assertFailsWith<SdkBaseException> {
                op.roundTrip(client, Unit)
            }
        } else {
            op.roundTrip(client, Unit)
        }

        val expectedSkew = when {
            serverTime == null || age != null || responseDelay > MAXIMUM_TRUSTED_REQUEST_DURATION -> Duration.ZERO
            else -> (clientTime + responseDelay).until(serverTime)
        }
        assertEquals(expectedSkew, op.context.getOrNull(HttpOperationContext.ClockSkew))
    }

    @Test
    fun testClockSkewApplied() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 14 Sep 2023 16:20:50 -0400", // Big skew
            clientTimeString = "20231006T131604Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = false,
        )
    }

    @Test
    fun testClockSkewNotApplied_NoSkew() = runTest {
        testRoundTrip(
            serverTimeString = "Wed, 06 Oct 2023 13:16:04 -0000", // No skew
            clientTimeString = "20231006T131604Z",
            httpStatusCode = HttpStatusCode(403, CLOCK_SKEW_ERROR_CODE),
            expectException = true,
        )
    }

    @Test
    fun testClockSkewNotApplied_BadDate() = runTest {
        testRoundTrip(
            serverTimeString = "Wed, 06 Oct 23 13:16:04 -0000", // Two digit year == ☠️
            clientTimeString = "20231006T131604Z",
            httpStatusCode = HttpStatusCode(403, CLOCK_SKEW_ERROR_CODE),
            expectException = true,
        )
    }

    @Test
    fun testClockSkewUsesResponseReceiptTime() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:05:01 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = false,
            responseDelay = 2.seconds,
        )
    }

    @Test
    fun testLongRunningRequestDoesNotAttributeServerProcessingTimeToSkew() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:10:20 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = true,
            responseDelay = 10.minutes + 20.seconds,
        )
    }

    @Test
    fun testResponseLatencyIsAttributedToClockSkew() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:00:01 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = true,
            responseDelay = 2.seconds,
        )
    }

    @Test
    fun testSlowResponseSkewIsNotTrusted() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:20:00 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = true,
            errorCode = "RequestTimeTooSkewed",
            responseDelay = MAXIMUM_TRUSTED_REQUEST_DURATION + 1.seconds,
        )
    }

    @Test
    fun testExactMaximumRequestDurationIsTrusted() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:20:00 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = false,
            responseDelay = MAXIMUM_TRUSTED_REQUEST_DURATION,
        )
    }

    @Test
    fun testNegativeElapsedTimeIsTrusted() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:04:59 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = false,
            responseDelay = -1.seconds,
        )
    }

    @Test
    fun testCachedResponseSkewIsNotTrusted() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:05:00 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = true,
            errorCode = "RequestTimeTooSkewed",
            age = "1",
        )
    }

    @Test
    fun testAgeZeroResponseSkewIsNotTrusted() = runTest {
        testRoundTrip(
            serverTimeString = "Thu, 01 Jan 2026 00:05:00 GMT",
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = true,
            errorCode = "RequestTimeTooSkewed",
            age = "0",
        )
    }

    @Test
    fun testClockSkewErrorWithoutDateIsNotRetried() = runTest {
        testRoundTrip(
            serverTimeString = null,
            clientTimeString = "20260101T000000Z",
            httpStatusCode = HttpStatusCode.Forbidden,
            expectException = true,
            errorCode = "RequestTimeTooSkewed",
        )
    }

    /**
     * An interceptor which returns a [Result.failure] with the given [exception] for the first [timesToFail] times its invoked.
     * This simulates a service returning a clock skew exception and then successfully processing any successive requests.
     */
    private class FailedResultInterceptor(val exception: SdkBaseException, val timesToFail: Int = 1) : HttpInterceptor {
        var failuresSent = 0

        override suspend fun modifyBeforeAttemptCompletion(context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>): Result<Any> {
            if (failuresSent == timesToFail) {
                return context.response
            }
            failuresSent += 1
            return Result.failure(exception)
        }
    }

    private fun getMockClient(
        response: ByteArray,
        responseHeaders: Headers = Headers.Empty,
        httpStatusCode: HttpStatusCode = HttpStatusCode.OK,
        requestTime: Instant = Instant.now(),
        responseTime: Instant = Instant.now(),
    ): SdkHttpClient {
        val mockEngine = TestEngine { _, request ->
            val body = object : HttpBody.SourceContent() {
                override val contentLength: Long = response.size.toLong()
                override fun readFrom(): SdkSource = response.source()
                override val isOneShot: Boolean get() = false
            }
            val resp = HttpResponse(httpStatusCode, responseHeaders, body)
            HttpCall(request, resp, requestTime, responseTime)
        }
        return SdkHttpClient(mockEngine)
    }

    /**
     * Create a new test operation using [serialized] as the already serialized version of the input type [I]
     * and [deserialized] as the result of "deserialization" from an HTTP response.
     */
    inline fun <reified I, reified O> newTestOperation(serialized: HttpRequestBuilder, deserialized: O): SdkHttpOperation<I, O> = SdkHttpOperation.build<I, O> {
        serializeWith = object : HttpSerializer.NonStreaming<I> {
            override fun serialize(context: ExecutionContext, input: I): HttpRequestBuilder = serialized
        }
        deserializeWith = object : HttpDeserializer.NonStreaming<O> {
            override fun deserialize(context: ExecutionContext, call: HttpCall, payload: ByteArray?): O = deserialized
        }

        // required operation context
        operationName = "TestOperation"
        serviceName = "TestService"
    }
}
