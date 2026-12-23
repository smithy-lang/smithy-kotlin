/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.http.auth

import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigner
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningConfig
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningResult
import aws.smithy.kotlin.runtime.auth.awssigning.DefaultAwsSigner
import aws.smithy.kotlin.runtime.client.LogMode
import aws.smithy.kotlin.runtime.client.SdkClientOption
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.http.request.url
import aws.smithy.kotlin.runtime.net.Host
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AwsHttpSignerLogRedactionTest {
    private class CapturingSigner : AwsSigner by DefaultAwsSigner {
        var config: AwsSigningConfig? = null
        override suspend fun sign(request: HttpRequest, config: AwsSigningConfig): AwsSigningResult<HttpRequest> {
            this.config = config
            return DefaultAwsSigner.sign(request, config)
        }
    }

    private suspend fun signingConfig(block: ExecutionContext.() -> Unit): AwsSigningConfig {
        val capturing = CapturingSigner()
        val signer = AwsHttpSigner {
            signer = capturing
            service = "demo"
        }
        val ctx = ExecutionContext().apply {
            set(AwsSigningAttributes.SigningRegion, "us-east-1")
            block()
        }
        val request = HttpRequestBuilder().apply {
            method = HttpMethod.GET
            url { host = Host.Domain("demo.us-east-1.amazonaws.com") }
        }
        signer.sign(SignHttpRequest(request, Credentials("AKID", "SECRET", "SESSION"), ctx))
        return checkNotNull(capturing.config)
    }

    @Test
    fun testLogRedactedHeadersCopiedToSigningConfig() = runTest {
        val redacted = setOf("X-Amz-Security-Token", "Authorization")
        val config = signingConfig {
            set(SdkClientOption.LogMode, LogMode.LogRequest)
            set(SdkClientOption.LogRedactedHeaders, redacted)
        }
        assertTrue(config.logRequest)
        assertEquals(redacted, config.logRedactedHeaders)
    }

    @Test
    fun testLogRedactedHeadersDefaultsToEmpty() = runTest {
        val config = signingConfig { }
        assertEquals(emptySet(), config.logRedactedHeaders)
    }
}
