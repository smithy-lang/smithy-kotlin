/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.client.ProtocolResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.operation.RetryableServiceTestException
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class FlexibleChecksumsResponseInterceptorSepTest {
    private val payload = "Hello world".encodeToByteArray()

    private val validChecksums = mapOf(
        "x-amz-checksum-crc32" to "i9aeUg==",
        "x-amz-checksum-crc32c" to "crUfeA==",
        "x-amz-checksum-crc64nvme" to "OOJZ0D8xKts=",
        "x-amz-checksum-sha1" to "e1AsOh9IyGCa4hLN+2Od7jlnP14=",
        "x-amz-checksum-sha256" to "ZOyIygCyaOW6GjVnihtTFtIS9PNmskdyMlNKiuyjfzw=",
        "x-amz-checksum-sha512" to
            "t/eDuu2Cl/DbkXRiGE/08I5pwtXl95qUJgD5cl9Yzh8pwYE5v4CwbA//K900c4RS7PQMSIwip+PYDN9vnBwNRw==",
        "x-amz-checksum-xxhash64" to "xQCwyRKzdtg=",
        "x-amz-checksum-xxhash3" to "tqy52Eo4/3Q=",
        "x-amz-checksum-xxhash128" to "c1H4mBL5c4K5HQWzHgTdfw==",
    )

    private fun client(headers: Headers, streaming: Boolean) = SdkHttpClient(
        TestEngine { _, request ->
            val body = if (streaming) {
                object : HttpBody.SourceContent() {
                    override val contentLength: Long = payload.size.toLong()
                    override fun readFrom(): SdkSource = payload.source()
                    override val isOneShot: Boolean = false
                }
            } else {
                HttpBody.fromBytes(payload)
            }
            HttpCall(request, HttpResponse(HttpStatusCode.OK, headers, body), Instant.now(), Instant.now())
        },
    )

    /**
     * Returns the validated checksum header, or null if no checksum was validated
     */
    private suspend fun receive(
        headers: Headers,
        streaming: Boolean = true,
        responseAlgorithms: Set<String>? = null,
        interceptor: FlexibleChecksumsResponseInterceptor = FlexibleChecksumsResponseInterceptor(
            false,
            ResponseHttpChecksumConfig.WHEN_SUPPORTED,
            responseAlgorithms,
        ),
    ): String? {
        val op = newTestOperation<TestInput>(HttpRequestBuilder())
        op.interceptors.add(interceptor)
        val output = op.roundTrip(client(headers, streaming), TestInput("input"))
        output.body.readAll()
        return op.context.getOrNull(ResponseChecksumAttributes.ValidatedChecksumHeader)
    }

    @Test
    fun itValidatesEachSupportedAlgorithm() = runTest {
        for (streaming in listOf(true, false)) {
            validChecksums.forEach { (header, value) ->
                assertEquals(header, receive(Headers { append(header, value) }, streaming), header)
            }
        }
    }

    @Test
    fun itFailsOnMismatchForEachSupportedAlgorithm() = runTest {
        for (streaming in listOf(true, false)) {
            validChecksums.forEach { (header, value) ->
                val ex = assertFailsWith<ChecksumMismatchException>(header) {
                    receive(Headers { append(header, "bm90LWEtY2hlY2tzdW0=") }, streaming)
                }
                assertContains(ex.message!!, "bm90LWEtY2hlY2tzdW0=")
                assertContains(ex.message!!, value)
            }
        }
    }

    @Test
    fun itSkipsMd5() = runTest {
        assertNull(receive(Headers { append("x-amz-checksum-md5", "PiWWCnnbxptnTNTsZ6csYg==") }))
    }

    @Test
    fun itPrefersTheFastestAlgorithm() = runTest {
        val headers = Headers { validChecksums.forEach { (k, v) -> append(k, v) } }
        assertEquals("x-amz-checksum-crc32c", receive(headers))
    }

    @Test
    fun itOnlyValidatesModeledAlgorithms() = runTest {
        val headers = Headers {
            append("x-amz-checksum-crc32c", validChecksums.getValue("x-amz-checksum-crc32c"))
            append("x-amz-checksum-sha256", validChecksums.getValue("x-amz-checksum-sha256"))
        }
        assertEquals("x-amz-checksum-sha256", receive(headers, responseAlgorithms = setOf("SHA256", "SHA1")))
        assertNull(receive(headers, responseAlgorithms = setOf("XXHASH3")))
    }

    @Test
    fun itMovesOnWhenAChecksumCannotBeUsed() = runTest {
        val skipComposite = object : FlexibleChecksumsResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED) {
            override fun ignoreChecksum(
                checksum: String,
                context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>,
            ): Boolean = checksum.endsWith("-5")
        }
        val headers = Headers {
            append("x-amz-checksum-crc32c", "rand-5")
            append("x-amz-checksum-crc32", "")
            append("x-amz-checksum-sha1", validChecksums.getValue("x-amz-checksum-sha1"))
        }
        assertEquals("x-amz-checksum-sha1", receive(headers, interceptor = skipComposite))
    }

    @Test
    fun itValidatesEmptyBodies() = runTest {
        val emptyClient = { headers: Headers ->
            SdkHttpClient(
                TestEngine { _, request ->
                    HttpCall(request, HttpResponse(HttpStatusCode.OK, headers, HttpBody.Empty), Instant.now(), Instant.now())
                },
            )
        }
        suspend fun receiveEmpty(checksum: String): String? {
            val op = newTestOperation<TestInput>(HttpRequestBuilder())
            op.interceptors.add(FlexibleChecksumsResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, null))
            op.roundTrip(emptyClient(Headers { append("x-amz-checksum-crc32", checksum) }), TestInput("input"))
            return op.context.getOrNull(ResponseChecksumAttributes.ValidatedChecksumHeader)
        }

        // CRC32 of no bytes
        assertEquals("x-amz-checksum-crc32", receiveEmpty("AAAAAA=="))
        assertFailsWith<ChecksumMismatchException> { receiveEmpty("i9aeUg==") }
    }

    @Test
    fun itDoesNotReportAFailedValidation() = runTest {
        val op = newTestOperation<TestInput>(HttpRequestBuilder())
        op.interceptors.add(FlexibleChecksumsResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, null))
        val headers = Headers { append("x-amz-checksum-crc32", "bm90LWEtY2hlY2tzdW0=") }
        assertFailsWith<ChecksumMismatchException> { op.roundTrip(client(headers, streaming = false), TestInput("input")) }
        assertNull(op.context.getOrNull(ResponseChecksumAttributes.ValidatedChecksumHeader))
    }

    @Test
    fun itDoesNotReportAValidationFromAnEarlierAttemptWhenTheLastFailsInTransmit() = runTest {
        var attempts = 0
        val engine = SdkHttpClient(
            TestEngine { _, request ->
                if (++attempts > 1) error("Connection failed")
                val headers = Headers { append("x-amz-checksum-crc32", "i9aeUg==") }
                HttpCall(request, HttpResponse(HttpStatusCode.OK, headers, HttpBody.fromBytes(payload)), Instant.now(), Instant.now())
            },
        )
        val failFirstAttempt = object : HttpInterceptor {
            override suspend fun modifyBeforeAttemptCompletion(
                context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>,
            ): Result<Any> = if (attempts == 1) Result.failure(RetryableServiceTestException) else context.response
        }

        val op = newTestOperation<TestInput>(HttpRequestBuilder())
        op.interceptors.add(FlexibleChecksumsResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, null))
        op.interceptors.add(failFirstAttempt)
        assertFails { op.roundTrip(engine, TestInput("input")) }

        assertEquals(2, attempts)
        assertNull(op.context.getOrNull(ResponseChecksumAttributes.ValidatedChecksumHeader))
    }

    @Test
    fun itReportsOnlyTheLastAttempt() = runTest {
        var attempts = 0
        val engine = SdkHttpClient(
            TestEngine { _, request ->
                // Only the first attempt's response carries a checksum
                val headers = if (++attempts == 1) Headers { append("x-amz-checksum-crc32", "i9aeUg==") } else Headers.Empty
                HttpCall(request, HttpResponse(HttpStatusCode.OK, headers, HttpBody.fromBytes(payload)), Instant.now(), Instant.now())
            },
        )
        val failFirstAttempt = object : HttpInterceptor {
            override suspend fun modifyBeforeAttemptCompletion(
                context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>,
            ): Result<Any> = if (attempts == 1) Result.failure(RetryableServiceTestException) else context.response
        }

        val op = newTestOperation<TestInput>(HttpRequestBuilder())
        op.interceptors.add(FlexibleChecksumsResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, null))
        op.interceptors.add(failFirstAttempt)
        op.roundTrip(engine, TestInput("input"))

        assertEquals(2, attempts)
        assertNull(op.context.getOrNull(ResponseChecksumAttributes.ValidatedChecksumHeader))
    }

    @Test
    fun itDoesNotValidateWhenRequiredOnlyAndNotEnabled() = runTest {
        val interceptor = FlexibleChecksumsResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_REQUIRED, null)
        assertNull(receive(Headers { append("x-amz-checksum-crc32", "bm90LWEtY2hlY2tzdW0=") }, interceptor = interceptor))
    }
}
