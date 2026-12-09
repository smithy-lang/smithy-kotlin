/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.content.toInputStream
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class FlexibleChecksumsResponseInterceptorJVMTest {
    private val response = "abc".repeat(1024).encodeToByteArray()

    private val checksums: List<Pair<String, String>> = listOf(
        "crc32c" to "wS3hug==",
        "crc32" to "UClbrQ==",
        "sha1" to "vwFegy8gsWrablgsmDmpvWqf1Yw=",
        "sha256" to "Z7AuR1ssOIhqbjhaKBn3S0hvPhIm27zu9jqT/1SMjNY=",
    )

    @Test
    fun testRepeatedEofReadsFromInputStream() = runTest {
        checksums.forEach { (checksumAlgorithmName, expectedChecksum) ->
            val mockEngine = TestEngine { _, request ->
                val body = object : HttpBody.SourceContent() {
                    override val contentLength: Long = response.size.toLong()
                    override fun readFrom(): SdkSource = response.source()
                    override val isOneShot: Boolean get() = false
                }
                val headers = Headers { append("x-amz-checksum-$checksumAlgorithmName", expectedChecksum) }
                HttpCall(request, HttpResponse(HttpStatusCode.OK, headers, body), Instant.now(), Instant.now())
            }

            val op = newTestOperation<TestInput>(HttpRequestBuilder())
            op.interceptors.add(
                FlexibleChecksumsResponseInterceptor(
                    responseValidationRequired = true,
                    responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_SUPPORTED,
                ),
            )

            val output = op.roundTrip(SdkHttpClient(mockEngine), TestInput("input"))
            val input = checkNotNull(output.body.toByteStream()).toInputStream()

            assertEquals(response.size, input.readBytes().size)
            assertEquals(-1, input.read())
            assertEquals(-1, input.read())
        }
    }
}
