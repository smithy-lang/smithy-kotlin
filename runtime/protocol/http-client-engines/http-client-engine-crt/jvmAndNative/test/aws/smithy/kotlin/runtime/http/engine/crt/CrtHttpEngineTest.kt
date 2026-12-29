/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine.crt

import aws.sdk.kotlin.crt.http.HttpClientConnection
import aws.sdk.kotlin.crt.http.HttpHeader
import aws.sdk.kotlin.crt.http.HttpHeaderBlock
import aws.sdk.kotlin.crt.http.HttpStream
import aws.sdk.kotlin.crt.http.HttpStreamResponseHandler
import aws.sdk.kotlin.crt.http.HttpVersion
import aws.sdk.kotlin.crt.io.byteArrayBuffer
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.complete
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.net.url.Url
import aws.smithy.kotlin.runtime.time.Clock
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.ManualClock
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import aws.sdk.kotlin.crt.http.HttpRequest as CrtHttpRequest

class CrtHttpEngineTest {
    private val engine = CrtHttpEngine()

    @AfterTest
    fun closeEngine() = engine.close()

    private enum class ResponseMode {
        HeadersThenBody,
        CompleteWithoutHeaders,
    }

    private class RecordingClock(epoch: Instant) : Clock {
        private val delegate = ManualClock(epoch)

        var reads: Int = 0
            private set

        override fun now(): Instant = delegate.now().also { reads++ }

        fun advance(duration: Duration) = delegate.advance(duration)
    }

    private class TimingConnection(
        private val clock: RecordingClock,
        private val responseMode: ResponseMode,
    ) : HttpClientConnection {
        override val id: String = "<timing connection>"
        override val version: HttpVersion = HttpVersion.HTTP_1_1

        var clockReadsAtMakeRequest: Int = -1
            private set

        lateinit var stream: TimingStream
            private set

        override fun makeRequest(httpReq: CrtHttpRequest, handler: HttpStreamResponseHandler): HttpStream {
            clockReadsAtMakeRequest = clock.reads
            clock.advance(1.seconds)
            return TimingStream(clock, handler, responseMode).also { stream = it }
        }

        override fun close() {}

        override fun shutdown() {}
    }

    private class TimingStream(
        private val clock: RecordingClock,
        private val handler: HttpStreamResponseHandler,
        private val responseMode: ResponseMode,
    ) : HttpStream {
        override val responseStatusCode: Int = 200

        var clockReadsAtActivation: Int = -1
            private set

        override fun activate() {
            clockReadsAtActivation = clock.reads
            clock.advance(1.seconds)

            when (responseMode) {
                ResponseMode.HeadersThenBody -> {
                    handler.onResponseHeaders(
                        this,
                        responseStatusCode,
                        HttpHeaderBlock.MAIN.blockType,
                        listOf(HttpHeader("Transfer-Encoding", "chunked")),
                    )
                    handler.onResponseHeadersDone(this, HttpHeaderBlock.MAIN.blockType)

                    // The CRT handler waits for the first body byte before publishing an unknown-length response.
                    clock.advance(1.seconds)
                    handler.onResponseBody(this, byteArrayBuffer(byteArrayOf(1)))
                }

                ResponseMode.CompleteWithoutHeaders -> handler.onResponseComplete(this, 0)
            }
        }

        override suspend fun writeChunk(chunkData: ByteArray, isFinalChunk: Boolean) {}

        override fun close() {}

        override fun incrementWindow(size: Int) {}
    }

    private val request = HttpRequest(
        HttpMethod.GET,
        Url.parse("https://test.aws.com"),
        Headers.Empty,
        HttpBody.Empty,
    )

    @Test
    fun testCallTimingUsesActivationAndFinalHeaders() = runTest {
        val epoch = Instant.fromEpochSeconds(1)
        val clock = RecordingClock(epoch)
        val conn = TimingConnection(clock, ResponseMode.HeadersThenBody)
        val call = engine.executeCrtRequest(
            request,
            conn,
            coroutineContext + Job(),
            clock,
        )

        try {
            assertEquals(0, conn.clockReadsAtMakeRequest)
            assertEquals(1, conn.stream.clockReadsAtActivation)
            assertEquals(epoch + 1.seconds, call.requestTime)
            assertEquals(epoch + 2.seconds, call.responseTime)
            assertTrue(call.responseTime < epoch + 3.seconds)
            assertEquals(2, clock.reads)
        } finally {
            call.complete()
        }
    }

    @Test
    fun testCallTimingFallsBackWhenFinalHeaderTimeIsUnavailable() = runTest {
        val epoch = Instant.fromEpochSeconds(1)
        val clock = RecordingClock(epoch)
        val conn = TimingConnection(clock, ResponseMode.CompleteWithoutHeaders)
        val call = engine.executeCrtRequest(
            request,
            conn,
            coroutineContext + Job(),
            clock,
        )

        try {
            assertEquals(epoch + 1.seconds, call.requestTime)
            assertEquals(epoch + 2.seconds, call.responseTime)
            assertEquals(2, clock.reads)
        } finally {
            call.complete()
        }
    }
}
