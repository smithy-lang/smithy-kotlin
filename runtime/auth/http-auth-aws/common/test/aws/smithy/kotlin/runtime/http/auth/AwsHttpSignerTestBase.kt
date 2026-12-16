/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.http.auth

import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSignedBodyHeader
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigner
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.auth.awssigning.DefaultAwsSigner
import aws.smithy.kotlin.runtime.auth.awssigning.internal.AWS_CHUNKED_THRESHOLD
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.hashing.sha256
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.SdkHttpClient
import aws.smithy.kotlin.runtime.http.operation.*
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.identity.asIdentityProviderConfig
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.net.Host
import aws.smithy.kotlin.runtime.net.Scheme
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import aws.smithy.kotlin.runtime.text.encoding.encodeToHex
import aws.smithy.kotlin.runtime.time.Clock
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.ManualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class DefaultAwsHttpSignerTest : AwsHttpSignerTestBase(DefaultAwsSigner)

/**
 * Basic sanity tests. Signing (including `AwsHttpSigner`) is covered by the more exhaustive
 * test suite in the `aws-signing-tests` module.
 */
public abstract class AwsHttpSignerTestBase(
    private val signer: AwsSigner,
) {
    private val testCredentials = Credentials("AKID", "SECRET", "SESSION")

    private fun buildOperation(
        requestBody: String = "{\"TableName\": \"foo\"}",
        streaming: Boolean = false,
        replayable: Boolean = true,
        unsigned: Boolean = false,
        payloadSigningEnabled: Boolean? = null,
        scheme: Scheme = Scheme.HTTP,
        signedBodyHeader: AwsSignedBodyHeader = AwsSignedBodyHeader.NONE,
        eventStream: Boolean = false,
        signingDate: Instant? = Instant.fromIso8601("2020-10-16T19:56:00Z"),
        signingClock: Clock? = null,
        clockSkew: Duration? = null,
    ): SdkHttpOperation<Unit, HttpResponse> {
        val operation: SdkHttpOperation<Unit, HttpResponse> = SdkHttpOperation.build {
            serializeWith = when (streaming) {
                true -> StreamingSerializer(requestBody, replayable, scheme)
                false -> NonStreamingSerializer(requestBody, scheme)
            }
            deserializeWith = HttpDeserializer.Identity
            operationName = "testSigningOperation"
            serviceName = "testService"
            context {
                set(AwsSigningAttributes.SigningRegion, "us-east-1")
                signingDate?.let { set(AwsSigningAttributes.SigningDate, it) }
                signingClock?.let { set(AwsSigningAttributes.SigningClock, it) }
                clockSkew?.let { set(HttpOperationContext.ClockSkew, it) }
                set(AwsSigningAttributes.SigningService, "demo")
                set(AwsSigningAttributes.EnableAwsChunked, true)
                payloadSigningEnabled?.let { set(AwsSigningAttributes.PayloadSigningEnabled, it) }
                // event stream serializers set this so the signer can seed message signatures
                if (eventStream) set(AwsSigningAttributes.RequestSignature, CompletableDeferred())
            }
        }

        val idp = object : CredentialsProvider {
            override suspend fun resolve(attributes: Attributes): Credentials = testCredentials
        }

        val signerConfig = AwsHttpSigner.Config().apply {
            signer = this@AwsHttpSignerTestBase.signer
            service = "demo"
            isUnsignedPayload = unsigned
            this.signedBodyHeader = signedBodyHeader
        }

        operation.execution.auth = OperationAuthConfig.from(idp.asIdentityProviderConfig(), SigV4AuthScheme(signerConfig))

        return operation
    }

    private suspend fun getSignedRequest(
        operation: SdkHttpOperation<Unit, HttpResponse>,
    ): HttpRequest {
        val client = SdkHttpClient(TestEngine())
        operation.roundTrip(client, Unit)
        return operation.context[HttpOperationContext.HttpCallList].last().request
    }

    @Test
    public fun testSignRequest(): TestResult = runTest {
        val op = buildOperation()
        val expectedDate = "20201016T195600Z"
        val expectedSig = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request, " +
            "SignedHeaders=content-length;host;x-amz-archive-description;x-amz-date;x-amz-security-token, " +
            "Signature=e60a4adad4ae15e05c96a0d8ac2482fbcbd66c88647c4457db74e4dad1648608"

        val signed = getSignedRequest(op)
        assertEquals(expectedDate, signed.headers["X-Amz-Date"])
        assertEquals(expectedSig, signed.headers["Authorization"])
    }

    @Test
    public fun testSigningDateTakesPrecedenceOverSigningClock(): TestResult = runTest {
        val explicitSigningDate = Instant.fromIso8601("2020-10-16T19:56:00Z")
        val op = buildOperation(
            signingDate = explicitSigningDate,
            signingClock = ManualClock(Instant.fromIso8601("2021-01-02T03:04:05Z")),
            clockSkew = 10.minutes,
        )

        val signed = getSignedRequest(op)
        assertEquals("20201016T195600Z", signed.headers["X-Amz-Date"])
    }

    @Test
    public fun testSigningClockTakesPrecedenceOverLegacyClockSkew(): TestResult = runTest {
        val op = buildOperation(
            signingDate = null,
            signingClock = ManualClock(Instant.fromIso8601("2021-01-02T03:04:05Z")),
            clockSkew = 10.minutes,
        )

        val signed = getSignedRequest(op)
        assertEquals("20210102T030405Z", signed.headers["X-Amz-Date"])
    }

    @Test
    public fun testPublishesSignerForEventStreamSigning(): TestResult = runTest {
        val op = buildOperation(eventStream = true)
        getSignedRequest(op)
        assertSame(signer, op.context[AwsSigningAttributes.Signer])
    }

    @Test
    public fun testOverridesDefaultSignerForEventStreamSigning(): TestResult = runTest {
        val op = buildOperation(eventStream = true)
        op.context[AwsSigningAttributes.Signer] = DefaultAwsSigner
        getSignedRequest(op)
        assertSame(signer, op.context[AwsSigningAttributes.Signer])
    }

    @Test
    public fun testLeavesSignerAloneForNonEventStreamRequests(): TestResult = runTest {
        val op = buildOperation()
        val callerSigner = object : AwsSigner by signer {}
        op.context[AwsSigningAttributes.Signer] = callerSigner
        getSignedRequest(op)
        assertSame(callerSigner, op.context[AwsSigningAttributes.Signer])
    }

    @Test
    public fun testDoesNotPublishSignerForNonEventStreamRequests(): TestResult = runTest {
        val op = buildOperation()
        getSignedRequest(op)
        assertNull(op.context.getOrNull(AwsSigningAttributes.Signer))
    }

    @Test
    public fun testUnsignedRequest(): TestResult = runTest {
        val op = buildOperation(unsigned = true)
        val expectedDate = "20201016T195600Z"
        val expectedSig = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request, " +
            "SignedHeaders=content-length;host;x-amz-archive-description;x-amz-date;x-amz-security-token, " +
            "Signature=6c0cc11630692e2c98f28003c8a0349b56011361e0bab6545f1acee01d1d211e"

        val signed = getSignedRequest(op)
        assertEquals(expectedDate, signed.headers["X-Amz-Date"])
        assertEquals(expectedSig, signed.headers["Authorization"])
    }

    @Test
    public fun testPayloadSigningDisabledOverHttps(): TestResult = runTest {
        // disabling payload signing over HTTPS should result in an unsigned payload. Emit the
        // x-amz-content-sha256 header so we can directly assert the body hash is UNSIGNED-PAYLOAD.
        val requestBody = "{\"TableName\": \"foo\"}"
        val op = buildOperation(
            requestBody = requestBody,
            payloadSigningEnabled = false,
            scheme = Scheme.HTTPS,
            signedBodyHeader = AwsSignedBodyHeader.X_AMZ_CONTENT_SHA256,
        )

        val signed = getSignedRequest(op)
        assertEquals("UNSIGNED-PAYLOAD", signed.headers["X-Amz-Content-Sha256"])
    }

    @Test
    public fun testPayloadSigningDisabledOverHttp(): TestResult = runTest {
        // disabling payload signing only takes effect over HTTPS, so over HTTP the payload is still signed:
        // the x-amz-content-sha256 header should carry the actual SHA-256 of the body, not UNSIGNED-PAYLOAD.
        val requestBody = "{\"TableName\": \"foo\"}"
        val op = buildOperation(
            requestBody = requestBody,
            payloadSigningEnabled = false,
            scheme = Scheme.HTTP,
            signedBodyHeader = AwsSignedBodyHeader.X_AMZ_CONTENT_SHA256,
        )

        val signed = getSignedRequest(op)
        val expectedHash = requestBody.encodeToByteArray().sha256().encodeToHex()
        assertEquals(expectedHash, signed.headers["X-Amz-Content-Sha256"])
    }

    @Test
    public fun testPayloadSigningEnabledOverHttps(): TestResult = runTest {
        // explicitly enabling payload signing over HTTPS should sign the payload as usual:
        // the x-amz-content-sha256 header should carry the actual SHA-256 of the body.
        val requestBody = "{\"TableName\": \"foo\"}"
        val op = buildOperation(
            requestBody = requestBody,
            payloadSigningEnabled = true,
            scheme = Scheme.HTTPS,
            signedBodyHeader = AwsSignedBodyHeader.X_AMZ_CONTENT_SHA256,
        )

        val signed = getSignedRequest(op)
        val expectedHash = requestBody.encodeToByteArray().sha256().encodeToHex()
        assertEquals(expectedHash, signed.headers["X-Amz-Content-Sha256"])
    }

    @Test
    public fun testSignReplayableStreamingRequest(): TestResult = runTest {
        val op = buildOperation(streaming = true)
        val expectedDate = "20201016T195600Z"
        val expectedSig = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request, " +
            "SignedHeaders=content-length;host;x-amz-archive-description;x-amz-date;x-amz-security-token, " +
            "Signature=e60a4adad4ae15e05c96a0d8ac2482fbcbd66c88647c4457db74e4dad1648608"

        val signed = getSignedRequest(op)
        assertEquals(expectedDate, signed.headers["X-Amz-Date"])
        assertEquals(expectedSig, signed.headers["Authorization"])
    }

    @Test
    public fun testSignAwsChunkedStreamNonReplayable(): TestResult = runTest {
        val op = buildOperation(streaming = true, replayable = false, requestBody = "a".repeat(AWS_CHUNKED_THRESHOLD + 1))
        val expectedDate = "20201016T195600Z"
        val expectedSig = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request, " +
            "SignedHeaders=content-encoding;host;x-amz-archive-description;x-amz-date;x-amz-decoded-content-length;x-amz-security-token, " +
            "Signature=ef06c95647c4d2daa6c89ac90274f1c780777cba8eaab772df6d8009def3eb8f"

        val signed = getSignedRequest(op)
        assertEquals(expectedDate, signed.headers["X-Amz-Date"])
        assertEquals(expectedSig, signed.headers["Authorization"])
    }

    @Test
    public fun testSignAwsChunkedStreamReplayable(): TestResult = runTest {
        val op = buildOperation(streaming = true, replayable = true, requestBody = "a".repeat(AWS_CHUNKED_THRESHOLD + 1))
        val expectedDate = "20201016T195600Z"
        val expectedSig = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request, " +
            "SignedHeaders=content-encoding;host;x-amz-archive-description;x-amz-date;x-amz-decoded-content-length;x-amz-security-token, " +
            "Signature=ef06c95647c4d2daa6c89ac90274f1c780777cba8eaab772df6d8009def3eb8f"

        val signed = getSignedRequest(op)
        assertEquals(expectedDate, signed.headers["X-Amz-Date"])
        assertEquals(expectedSig, signed.headers["Authorization"])
    }

    @Test
    public fun testSignOneShotStream(): TestResult = runTest {
        val op = buildOperation(streaming = true, replayable = false)
        val expectedDate = "20201016T195600Z"
        // should have same signature as testSignAwsChunkedStreamNonReplayable(), except for the hash, since the body is different
        val expectedSig = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request, " +
            "SignedHeaders=content-encoding;host;x-amz-archive-description;x-amz-date;x-amz-decoded-content-length;x-amz-security-token, " +
            "Signature=a902702b57057a864bf41cc22ee846a1b7bd047e22784367ec6a459f6791330e"

        val signed = getSignedRequest(op)
        assertEquals(expectedDate, signed.headers["X-Amz-Date"])
        assertEquals(expectedSig, signed.headers["Authorization"])
    }
}

private class NonStreamingSerializer(
    private val requestBody: String,
    private val scheme: Scheme = Scheme.HTTP,
) : HttpSerializer.NonStreaming<Unit> {
    override fun serialize(context: ExecutionContext, input: Unit) = HttpRequestBuilder().apply {
        method = HttpMethod.POST
        url.scheme = scheme
        url.host = Host.Domain("demo.us-east-1.amazonaws.com")
        url.path.encoded = "/"
        body = HttpBody.fromBytes(requestBody.encodeToByteArray())
        headers.append("Host", "demo.us-east-1.amazonaws.com")
        headers.appendAll("x-amz-archive-description", listOf("test", "test"))
        headers.append("Content-Length", body.contentLength?.toString() ?: "0")
    }
}

private class StreamingSerializer(
    private val requestBody: String,
    private val replayable: Boolean,
    private val scheme: Scheme = Scheme.HTTP,
) : HttpSerializer.Streaming<Unit> {
    override suspend fun serialize(context: ExecutionContext, input: Unit) = HttpRequestBuilder().apply {
        method = HttpMethod.POST
        url.scheme = scheme
        url.host = Host.Domain("demo.us-east-1.amazonaws.com")
        url.path.encoded = "/"
        body = object : HttpBody.ChannelContent() {
            override val contentLength: Long = requestBody.length.toLong()
            override fun readFrom(): SdkByteReadChannel = SdkByteReadChannel(requestBody.encodeToByteArray())
            override val isOneShot: Boolean = !replayable
        }
        headers.append("Host", "demo.us-east-1.amazonaws.com")
        headers.appendAll("x-amz-archive-description", listOf("test", "test"))
        headers.append("Content-Length", body.contentLength?.toString() ?: "0")
    }
}
