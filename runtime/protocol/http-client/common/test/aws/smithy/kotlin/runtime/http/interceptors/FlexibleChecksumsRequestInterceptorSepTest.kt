/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.client.config.RequestHttpChecksumConfig
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.hashing.Crc32
import aws.smithy.kotlin.runtime.hashing.hash
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.operation.RetryableServiceTestException
import aws.smithy.kotlin.runtime.http.operation.newTestOperation
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.request.headers
import aws.smithy.kotlin.runtime.http.request.url
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.net.url.Url
import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private const val ALGORITHM_HEADER = "x-amz-request-algorithm"

class FlexibleChecksumsRequestInterceptorSepTest {
    private val okClient = SdkHttpClient(TestEngine())

    private fun bytesRequest(block: HttpRequestBuilder.() -> Unit = {}) = HttpRequestBuilder().apply {
        body = HttpBody.fromBytes("Hello world".encodeToByteArray())
        block()
    }

    private suspend fun send(
        req: HttpRequestBuilder,
        algorithm: String? = null,
        required: Boolean = true,
        calculation: RequestHttpChecksumConfig = RequestHttpChecksumConfig.WHEN_SUPPORTED,
        client: SdkHttpClient = okClient,
        awsChunked: Boolean = true,
    ): HttpRequest {
        val op = newTestOperation<Unit, Unit>(req, Unit)
        op.context.attributes[HttpOperationContext.DefaultChecksumAlgorithm] = "CRC32"
        op.interceptors.add(FlexibleChecksumsRequestInterceptor(required, calculation, algorithm, ALGORITHM_HEADER, awsChunked))
        op.roundTrip(client, Unit)
        return op.context.attributes[HttpOperationContext.HttpCallList].last().request
    }

    @Test
    fun itCalculatesEachSupportedAlgorithm() = runTest {
        mapOf(
            "CRC32" to ("x-amz-checksum-crc32" to "i9aeUg=="),
            "CRC32C" to ("x-amz-checksum-crc32c" to "crUfeA=="),
            "CRC64NVME" to ("x-amz-checksum-crc64nvme" to "OOJZ0D8xKts="),
            "SHA1" to ("x-amz-checksum-sha1" to "e1AsOh9IyGCa4hLN+2Od7jlnP14="),
            "SHA256" to ("x-amz-checksum-sha256" to "ZOyIygCyaOW6GjVnihtTFtIS9PNmskdyMlNKiuyjfzw="),
            "SHA512" to (
                "x-amz-checksum-sha512" to
                    "t/eDuu2Cl/DbkXRiGE/08I5pwtXl95qUJgD5cl9Yzh8pwYE5v4CwbA//K900c4RS7PQMSIwip+PYDN9vnBwNRw=="
                ),
            "XXHASH64" to ("x-amz-checksum-xxhash64" to "xQCwyRKzdtg="),
            "XXHASH3" to ("x-amz-checksum-xxhash3" to "tqy52Eo4/3Q="),
            "XXHASH128" to ("x-amz-checksum-xxhash128" to "c1H4mBL5c4K5HQWzHgTdfw=="),
        ).forEach { (algorithm, expected) ->
            val request = send(bytesRequest(), algorithm = algorithm)
            assertEquals(expected.second, request.headers[expected.first], algorithm)
        }
    }

    @Test
    fun itRejectsMd5AsARequestedAlgorithm() = runTest {
        assertFailsWith<ClientException> { send(bytesRequest(), algorithm = "MD5") }
        assertFailsWith<ClientException> {
            send(bytesRequest(), algorithm = "MD5", required = false, calculation = RequestHttpChecksumConfig.WHEN_REQUIRED)
        }
    }

    @Test
    fun itSendsTheDefaultAlgorithmInTheAlgorithmHeader() = runTest {
        val request = send(bytesRequest())
        assertEquals("CRC32", request.headers[ALGORITHM_HEADER])
        assertEquals("i9aeUg==", request.headers["x-amz-checksum-crc32"])
    }

    @Test
    fun itDoesNotSendTheAlgorithmHeaderWhenNoChecksumIsCalculated() = runTest {
        val request = send(bytesRequest(), required = false, calculation = RequestHttpChecksumConfig.WHEN_REQUIRED)
        assertNull(request.headers[ALGORITHM_HEADER])
        assertFalse(request.headers.names().any(::isChecksumHeader))
    }

    @Test
    fun itPassesThroughUserProvidedChecksums() = runTest {
        listOf(
            "x-amz-checksum-md5" to "randomvalue",
            "x-amz-checksum-xxhash128" to "randomvalue",
            "x-amz-checksum-foo" to "This-is-not-a-real-checksum",
        ).forEach { (header, value) ->
            val request = send(bytesRequest { headers { append(header, value) } })
            assertEquals(value, request.headers[header], header)
            assertNull(request.headers[ALGORITHM_HEADER], header)
            assertNull(request.headers["x-amz-checksum-crc32"], header)
        }
    }

    @Test
    fun itDoesNotTreatNonChecksumHeadersAsChecksums() = runTest {
        listOf("x-amz-checksum-type", "x-amz-checksum-mode", "X-Amz-Checksum-Algorithm").forEach { header ->
            val request = send(bytesRequest { headers { append(header, "FULL_OBJECT") } })
            assertEquals("i9aeUg==", request.headers["x-amz-checksum-crc32"], header)
            assertEquals("FULL_OBJECT", request.headers[header], header)
        }
    }

    @Test
    fun itReusesTheChecksumOnRetryForNonStreamingBodies() = runTest {
        var data = "Hello world".encodeToByteArray()
        val req = HttpRequestBuilder().apply {
            body = object : HttpBody.SourceContent() {
                override val contentLength: Long = data.size.toLong()
                override fun readFrom(): SdkSource = data.source()
                override val isOneShot: Boolean = false
            }
        }

        val sent = mutableListOf<String?>()
        val client = SdkHttpClient(
            TestEngine { _, request ->
                sent += request.headers["x-amz-checksum-crc32"]
                if (sent.size == 1) {
                    data = "Hello WORLD".encodeToByteArray()
                    throw RetryableServiceTestException
                }
                okCall(request)
            },
        )

        send(req, client = client)
        assertEquals(listOf<String?>("i9aeUg==", "i9aeUg=="), sent)
    }

    @Test
    fun itReusesTheChecksumOnRetryForStreamingBodies() = runTest {
        var data = ByteArray(65536 * 32) { 'a'.code.toByte() }
        val expected = data.hash(Crc32()).encodeBase64String()
        val req = HttpRequestBuilder().apply {
            body = object : HttpBody.SourceContent() {
                override val contentLength: Long = data.size.toLong()
                override fun readFrom(): SdkSource = data.source()
                override val isOneShot: Boolean = false
            }
        }

        val trailers = mutableListOf<String?>()
        val client = SdkHttpClient(
            TestEngine { _, request ->
                request.body.readAll()
                trailers += request.trailingHeaders["x-amz-checksum-crc32"]?.await()
                assertEquals("x-amz-checksum-crc32", request.headers["x-amz-trailer"])
                if (trailers.size == 1) {
                    data = ByteArray(65536 * 32) { 'b'.code.toByte() }
                    throw RetryableServiceTestException
                }
                okCall(request)
            },
        )

        val request = send(req, client = client)
        assertEquals(listOf<String?>(expected, expected), trailers)
        assertEquals("CRC32", request.headers[ALGORITHM_HEADER])
    }

    @Test
    fun itSendsAHeaderChecksumWhenAwsChunkedIsDisabled() = runTest {
        for (oneShot in listOf(true, false)) {
            val data = ByteArray(65536 * 32) { 'a'.code.toByte() }
            val req = HttpRequestBuilder().apply {
                body = object : HttpBody.SourceContent() {
                    override val contentLength: Long = data.size.toLong()
                    override fun readFrom(): SdkSource = data.source()
                    override val isOneShot: Boolean = oneShot
                }
            }

            var sentBody: ByteArray? = null
            val client = SdkHttpClient(
                TestEngine { _, request ->
                    sentBody = request.body.readAll()
                    okCall(request)
                },
            )

            val request = send(req, client = client, awsChunked = false)
            assertEquals(data.hash(Crc32()).encodeBase64String(), request.headers["x-amz-checksum-crc32"], "oneShot=$oneShot")
            assertNull(request.headers["x-amz-trailer"], "oneShot=$oneShot")
            assertTrue(request.trailingHeaders.isEmpty(), "oneShot=$oneShot")
            assertContentEquals(data, sentBody, "oneShot=$oneShot")
        }
    }

    @Test
    fun itRecalculatesWhenAStreamingAttemptFailsBeforeTheEnd() = runTest {
        var data = ByteArray(65536 * 32) { 'a'.code.toByte() }
        val req = HttpRequestBuilder().apply { body = replayableSource(data.size) { data } }

        var attempts = 0
        var sentTrailer: String? = null
        var sentData: ByteArray? = null
        val client = SdkHttpClient(
            TestEngine { _, request ->
                if (++attempts == 1) {
                    // Fail without reading the body, so the first attempt never finishes its checksum
                    data = ByteArray(65536 * 32) { 'b'.code.toByte() }
                    throw RetryableServiceTestException
                }
                sentData = request.body.readAll()
                sentTrailer = request.trailingHeaders["x-amz-checksum-crc32"]?.await()
                okCall(request)
            },
        )

        send(req, client = client)
        assertEquals(2, attempts)
        assertEquals(sentData!!.hash(Crc32()).encodeBase64String(), sentTrailer)
        assertEquals(data.hash(Crc32()).encodeBase64String(), sentTrailer)
    }

    @Test
    fun itSendsNoTrailerWhenAStreamingBodyHasAUserChecksum() = runTest {
        val data = ByteArray(65536 * 32) { 'a'.code.toByte() }
        val req = HttpRequestBuilder().apply {
            body = object : HttpBody.SourceContent() {
                override val contentLength: Long = data.size.toLong()
                override fun readFrom(): SdkSource = data.source()
                override val isOneShot: Boolean = true
            }
            headers { append("x-amz-checksum-sha256", "user-value") }
        }

        val request = send(req)
        assertEquals("user-value", request.headers["x-amz-checksum-sha256"])
        assertNull(request.headers["x-amz-trailer"])
        assertNull(request.headers["x-amz-checksum-crc32"])
        assertTrue(request.trailingHeaders.isEmpty())
    }

    @Test
    fun itSendsAHeaderChecksumForSmallReplayableStreams() = runTest {
        val data = "Hello world".encodeToByteArray()
        val req = HttpRequestBuilder().apply { body = replayableSource(data.size) { data } }

        val request = send(req)
        assertEquals("i9aeUg==", request.headers["x-amz-checksum-crc32"])
        assertNull(request.headers["x-amz-trailer"])
        assertTrue(request.body is HttpBody.SourceContent, "body should still be streamed")
    }

    @Test
    fun itStreamsReplayableBodiesWhenAwsChunkedIsDisabled() = runTest {
        val data = ByteArray(65536 * 32) { 'a'.code.toByte() }
        var reads = 0
        val req = HttpRequestBuilder().apply {
            body = replayableSource(data.size) {
                reads++
                data
            }
        }

        var sentBody: ByteArray? = null
        val client = SdkHttpClient(
            TestEngine { _, request ->
                sentBody = request.body.readAll()
                okCall(request)
            },
        )

        val request = send(req, client = client, awsChunked = false)
        assertEquals(data.hash(Crc32()).encodeBase64String(), request.headers["x-amz-checksum-crc32"])
        assertTrue(request.body is HttpBody.SourceContent, "body should not be replaced by a buffered copy")
        assertContentEquals(data, sentBody)
        assertEquals(2, reads, "the body should be read once to hash it and once to send it")
    }

    @Test
    fun itStreamsReplayableChannelBodiesWhenAwsChunkedIsDisabled() = runTest {
        val data = ByteArray(65536 * 32) { 'a'.code.toByte() }
        var reads = 0
        var largestHashingRead = 0L
        val req = HttpRequestBuilder().apply {
            body = object : HttpBody.ChannelContent() {
                override val contentLength: Long = data.size.toLong()
                override val isOneShot: Boolean = false
                override fun readFrom(): SdkByteReadChannel {
                    val channel = SdkByteReadChannel(data)
                    // The first read is for hashing. Record its read sizes, which buffering the whole body would make unbounded.
                    if (++reads > 1) return channel
                    return object : SdkByteReadChannel by channel {
                        override suspend fun read(sink: SdkBuffer, limit: Long): Long {
                            largestHashingRead = maxOf(largestHashingRead, limit)
                            return channel.read(sink, limit)
                        }
                    }
                }
            }
        }

        var sentBody: ByteArray? = null
        val client = SdkHttpClient(
            TestEngine { _, request ->
                sentBody = request.body.readAll()
                okCall(request)
            },
        )

        val request = send(req, client = client, awsChunked = false)
        assertEquals(data.hash(Crc32()).encodeBase64String(), request.headers["x-amz-checksum-crc32"])
        assertTrue(request.body is HttpBody.ChannelContent, "body should not be replaced by a buffered copy")
        assertContentEquals(data, sentBody)
        assertEquals(2, reads, "the body should be read once to hash it and once to send it")
        assertTrue(largestHashingRead in 1..8192, "hashing should read in bounded chunks, but read up to $largestHashingRead bytes")
    }

    private fun replayableSource(size: Int, data: () -> ByteArray) = object : HttpBody.SourceContent() {
        override val contentLength: Long = size.toLong()
        override fun readFrom(): SdkSource = data().source()
        override val isOneShot: Boolean = false
    }

    private fun okCall(request: HttpRequest): HttpCall {
        val now = Instant.now()
        return HttpCall(request, HttpResponse(HttpStatusCode.OK, Headers.Empty, HttpBody.Empty), now, now)
    }
}
