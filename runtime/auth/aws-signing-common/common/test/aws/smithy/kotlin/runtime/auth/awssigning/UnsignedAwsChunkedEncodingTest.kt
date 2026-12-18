/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.auth.awssigning

import aws.smithy.kotlin.runtime.auth.awssigning.internal.setUnsignedAwsChunkedEncoding
import aws.smithy.kotlin.runtime.http.DeferredHeaders
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.readAll
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.toHttpBody
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnsignedAwsChunkedEncodingTest {
    private val payload = "Hello world".encodeToByteArray()
    private val expected = "b\r\nHello world\r\n0\r\nx-amz-checksum-crc32:i9aeUg==\r\n\r\n"

    private fun trailers() = DeferredHeaders { append("x-amz-checksum-crc32", CompletableDeferred("i9aeUg==")) }

    private suspend fun encode(body: HttpBody): HttpRequestBuilder = HttpRequestBuilder().apply {
        this.body = body
        setUnsignedAwsChunkedEncoding(trailers(), coroutineContext)
    }

    private fun assertHeaders(request: HttpRequestBuilder) {
        assertEquals("aws-chunked", request.headers["Content-Encoding"])
        assertEquals("STREAMING-UNSIGNED-PAYLOAD-TRAILER", request.headers["x-amz-content-sha256"])
        assertEquals("11", request.headers["X-Amz-Decoded-Content-Length"])
        assertNull(request.headers["Content-Length"])
    }

    @Test
    fun testSourceBody() = runTest {
        val body = object : HttpBody.SourceContent() {
            override val contentLength: Long = payload.size.toLong()
            override val isOneShot: Boolean = true
            override fun readFrom(): SdkSource = payload.source()
        }
        val request = encode(body)
        assertHeaders(request)
        assertEquals(expected, request.body.readAll()?.decodeToString())
    }

    @Test
    fun testChannelBody() = runTest {
        val request = encode(SdkByteReadChannel(payload).toHttpBody(payload.size.toLong()))
        assertHeaders(request)
        assertEquals(expected, request.body.readAll()?.decodeToString())
    }
}
