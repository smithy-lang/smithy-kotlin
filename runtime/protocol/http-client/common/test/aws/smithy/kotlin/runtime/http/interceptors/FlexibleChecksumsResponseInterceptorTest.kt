/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.HttpCall
import aws.smithy.kotlin.runtime.http.interceptors.FlexibleChecksumsResponseInterceptor.Companion.ChecksumHeaderValidated
import aws.smithy.kotlin.runtime.http.operation.*
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.*

data class TestInput(val value: String)
data class TestOutput(val body: HttpBody)

inline fun <reified I> newTestOperation(serialized: HttpRequestBuilder): SdkHttpOperation<I, TestOutput> = SdkHttpOperation.build<I, TestOutput> {
    serializeWith = object : HttpSerializer.NonStreaming<I> {
        override fun serialize(context: ExecutionContext, input: I): HttpRequestBuilder = serialized
    }

    deserializeWith = object : HttpDeserializer.Streaming<TestOutput> {
        override suspend fun deserialize(context: ExecutionContext, call: HttpCall): TestOutput = TestOutput(call.response.body)
    }

    context {
        // required operation context
        operationName = "TestOperation"
        serviceName = "TestService"
    }
}

class FlexibleChecksumsResponseInterceptorTest {

    private val response = "abc".repeat(1024).encodeToByteArray()

    private val checksums: List<Pair<String, String>> = listOf(
        "crc32c" to "wS3hug==",
        "crc32" to "UClbrQ==",
        "sha1" to "vwFegy8gsWrablgsmDmpvWqf1Yw=",
        "sha256" to "Z7AuR1ssOIhqbjhaKBn3S0hvPhIm27zu9jqT/1SMjNY=",
    )

    private fun getMockClient(
        response: ByteArray,
        responseHeaders: Headers = Headers.Empty,
        useChannel: Boolean = false,
    ): SdkHttpClient {
        val mockEngine = TestEngine { _, request ->
            val body = if (useChannel) {
                object : HttpBody.ChannelContent() {
                    override val contentLength: Long = response.size.toLong()
                    override fun readFrom(): SdkByteReadChannel = SdkByteReadChannel(response)
                    override val isOneShot: Boolean get() = false
                }
            } else {
                object : HttpBody.SourceContent() {
                    override val contentLength: Long = response.size.toLong()
                    override fun readFrom(): SdkSource = response.source()
                    override val isOneShot: Boolean get() = false
                }
            }

            val resp = HttpResponse(HttpStatusCode.OK, responseHeaders, body)

            HttpCall(request, resp, Instant.now(), Instant.now())
        }
        return SdkHttpClient(mockEngine)
    }

    @Test
    fun testResponseChecksumValid() = runTest {
        checksums.forEach { (checksumAlgorithmName, expectedChecksum) ->
            val req = HttpRequestBuilder()
            val op = newTestOperation<TestInput>(req)

            op.interceptors.add(
                FlexibleChecksumsResponseInterceptor(
                    responseValidationRequired = true,
                    responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_SUPPORTED,
                ),
            )

            val responseChecksumHeaderName = "x-amz-checksum-$checksumAlgorithmName"

            val responseHeaders = Headers {
                append(responseChecksumHeaderName, expectedChecksum)
            }

            val client = getMockClient(response, responseHeaders)

            val output = op.roundTrip(client, TestInput("input"))
            output.body.readAll()
            assertEquals(responseChecksumHeaderName, op.context[ChecksumHeaderValidated])
        }
    }

    @Test
    fun testRepeatedEofReadsFromSource() = runTest {
        checksums.forEach { (checksumAlgorithmName, expectedChecksum) ->
            val output = roundTripWithChecksum(checksumAlgorithmName, expectedChecksum, useChannel = false)
            val source = assertIs<HttpBody.SourceContent>(output.body).readFrom()
            val sink = SdkBuffer()

            while (source.read(sink, 8192) != -1L) { }
            assertEquals(response.size.toLong(), sink.size)

            assertEquals(-1L, source.read(sink, 8192))
            assertEquals(-1L, source.read(sink, 8192))
        }
    }

    @Test
    fun testRepeatedEofReadsFromChannel() = runTest {
        checksums.forEach { (checksumAlgorithmName, expectedChecksum) ->
            val output = roundTripWithChecksum(checksumAlgorithmName, expectedChecksum, useChannel = true)
            val channel = assertIs<HttpBody.ChannelContent>(output.body).readFrom()
            val sink = SdkBuffer()

            while (channel.read(sink, 8192) != -1L) { }
            assertEquals(response.size.toLong(), sink.size)

            assertEquals(-1L, channel.read(sink, 8192))
            assertEquals(-1L, channel.read(sink, 8192))
        }
    }

    // The empty-input checksum is what a second digest would compute, so a re-validation would wrongly pass
    private val emptyInputChecksums: Map<String, String> = mapOf(
        "crc32c" to "AAAAAA==",
        "crc32" to "AAAAAA==",
        "sha1" to "2jmj7l5rSw0yVb/vlWAYkK/YBwk=",
        "sha256" to "47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=",
    )

    @Test
    fun testRepeatedEofReadsAfterMismatchFromSource() = runTest {
        checksums.forEach { (checksumAlgorithmName, actualChecksum) ->
            val emptyChecksum = emptyInputChecksums.getValue(checksumAlgorithmName)
            val output = roundTripWithChecksum(checksumAlgorithmName, emptyChecksum, useChannel = false)
            val source = assertIs<HttpBody.SourceContent>(output.body).readFrom()
            val sink = SdkBuffer()

            val first = assertFailsWith<ChecksumMismatchException> {
                while (source.read(sink, 8192) != -1L) { }
            }
            assertEquals("Checksum mismatch. Expected $emptyChecksum but was $actualChecksum", first.message)

            val second = assertFailsWith<ChecksumMismatchException> { source.read(sink, 8192) }
            assertEquals(first.message, second.message)
        }
    }

    @Test
    fun testRepeatedEofReadsAfterMismatchFromChannel() = runTest {
        checksums.forEach { (checksumAlgorithmName, actualChecksum) ->
            val emptyChecksum = emptyInputChecksums.getValue(checksumAlgorithmName)
            val output = roundTripWithChecksum(checksumAlgorithmName, emptyChecksum, useChannel = true)
            val channel = assertIs<HttpBody.ChannelContent>(output.body).readFrom()
            val sink = SdkBuffer()

            val first = assertFailsWith<ChecksumMismatchException> {
                while (channel.read(sink, 8192) != -1L) { }
            }
            assertEquals("Checksum mismatch. Expected $emptyChecksum but was $actualChecksum", first.message)

            val second = assertFailsWith<ChecksumMismatchException> { channel.read(sink, 8192) }
            assertEquals(first.message, second.message)
        }
    }

    private suspend fun roundTripWithChecksum(
        checksumAlgorithmName: String,
        expectedChecksum: String,
        useChannel: Boolean,
    ): TestOutput {
        val op = newTestOperation<TestInput>(HttpRequestBuilder())
        op.interceptors.add(
            FlexibleChecksumsResponseInterceptor(
                responseValidationRequired = true,
                responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_SUPPORTED,
            ),
        )

        val responseHeaders = Headers {
            append("x-amz-checksum-$checksumAlgorithmName", expectedChecksum)
        }
        val client = getMockClient(response, responseHeaders, useChannel)

        return op.roundTrip(client, TestInput("input"))
    }

    @Test
    fun testResponseServiceChecksumInvalid() = runTest {
        checksums.forEach { (checksumAlgorithmName, _) ->
            val req = HttpRequestBuilder()
            val op = newTestOperation<TestInput>(req)

            op.interceptors.add(
                FlexibleChecksumsResponseInterceptor(
                    responseValidationRequired = true,
                    responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_SUPPORTED,
                ),
            )

            val responseChecksumHeaderName = "x-amz-checksum-$checksumAlgorithmName"

            val responseHeaders = Headers {
                append(responseChecksumHeaderName, "incorrect-$checksumAlgorithmName-checksum-from-service")
            }
            val client = getMockClient(response, responseHeaders)

            assertFailsWith<ChecksumMismatchException> {
                val output = op.roundTrip(client, TestInput("input"))
                output.body.readAll()
            }

            assertEquals(op.context[ChecksumHeaderValidated], responseChecksumHeaderName)
        }
    }

    @Test
    fun testMultipleChecksumsReturned() = runTest {
        val req = HttpRequestBuilder()
        val op = newTestOperation<TestInput>(req)

        op.interceptors.add(
            FlexibleChecksumsResponseInterceptor(
                responseValidationRequired = true,
                responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_SUPPORTED,
            ),
        )

        val responseHeaders = Headers {
            append("x-amz-checksum-crc32c", "wS3hug==")
            append("x-amz-checksum-sha1", "vwFegy8gsWrablgsmDmpvWqf1Yw=")
            append("x-amz-checksum-crc32", "UClbrQ==")
        }

        val client = getMockClient(response, responseHeaders)
        op.roundTrip(client, TestInput("input"))

        // CRC32C validation should be prioritized
        assertEquals("x-amz-checksum-crc32c", op.context[ChecksumHeaderValidated])
    }

    @Test
    fun testSkipsValidationOfMultipartChecksum() = runTest {
        val req = HttpRequestBuilder()
        val op = newTestOperation<TestInput>(req)

        op.interceptors.add(
            FlexibleChecksumsResponseInterceptor(
                responseValidationRequired = true,
                responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_SUPPORTED,
            ),
        )

        val responseHeaders = Headers {
            append("x-amz-checksum-crc32c-1", "incorrect-checksum-would-throw-if-validated")
        }

        val client = getMockClient(response, responseHeaders)

        op.roundTrip(client, TestInput("input"))
    }

    @Test
    fun testSkipsValidationWhenDisabled() = runTest {
        val req = HttpRequestBuilder()
        val op = newTestOperation<TestInput>(req)

        op.interceptors.add(
            FlexibleChecksumsResponseInterceptor(
                responseValidationRequired = false,
                responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_REQUIRED,
            ),
        )

        val responseChecksumHeaderName = "x-amz-checksum-crc32"

        val responseHeaders = Headers {
            append(responseChecksumHeaderName, "incorrect-checksum-would-throw-if-validated")
        }

        val client = getMockClient(response, responseHeaders)

        val output = op.roundTrip(client, TestInput("input"))
        output.body.readAll()

        assertNull(op.context.getOrNull(ChecksumHeaderValidated))
    }

    @Test
    fun testResponseValidationConfiguration() = runTest {
        setOf(
            ResponseChecksumValidationTest(true, ResponseHttpChecksumConfig.WHEN_SUPPORTED, true),
            ResponseChecksumValidationTest(true, ResponseHttpChecksumConfig.WHEN_REQUIRED, true),
            ResponseChecksumValidationTest(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, true),
            ResponseChecksumValidationTest(false, ResponseHttpChecksumConfig.WHEN_REQUIRED, false),
        ).forEach { runResponseChecksumValidationTest(it) }
    }

    private data class ResponseChecksumValidationTest(
        val responseValidationRequired: Boolean,
        val responseChecksumValidation: ResponseHttpChecksumConfig,
        val checksumValidationExpected: Boolean,
    )

    private fun runResponseChecksumValidationTest(
        testCase: ResponseChecksumValidationTest,
    ) = runTest {
        checksums.forEach { (checksumAlgorithmName, expectedChecksum) ->
            val req = HttpRequestBuilder()
            val op = newTestOperation<TestInput>(req)

            op.interceptors.add(
                FlexibleChecksumsResponseInterceptor(
                    responseValidationRequired = testCase.responseValidationRequired,
                    responseChecksumValidation = testCase.responseChecksumValidation,
                ),
            )

            val responseChecksumHeaderName = "x-amz-checksum-$checksumAlgorithmName"

            val responseHeaders = Headers {
                append(responseChecksumHeaderName, expectedChecksum)
            }

            val client = getMockClient(response, responseHeaders)

            val output = op.roundTrip(client, TestInput("input"))
            output.body.readAll()

            when (testCase.checksumValidationExpected) {
                true -> assertEquals(responseChecksumHeaderName, op.context[ChecksumHeaderValidated])
                false -> assertNull(op.context.getOrNull(ChecksumHeaderValidated))
            }
        }
    }
}
