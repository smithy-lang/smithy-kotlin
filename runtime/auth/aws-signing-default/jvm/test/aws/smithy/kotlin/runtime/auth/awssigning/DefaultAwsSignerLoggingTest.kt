/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.auth.awssigning

import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.url
import aws.smithy.kotlin.runtime.net.Host
import aws.smithy.kotlin.runtime.telemetry.AbstractTelemetryProvider
import aws.smithy.kotlin.runtime.telemetry.logging.AbstractLogger
import aws.smithy.kotlin.runtime.telemetry.logging.LogLevel
import aws.smithy.kotlin.runtime.telemetry.logging.Logger
import aws.smithy.kotlin.runtime.telemetry.logging.LoggerProvider
import aws.smithy.kotlin.runtime.telemetry.logging.MessageSupplier
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SESSION_TOKEN = "SECRETSESSIONTOKEN1234567890"
private const val REDACTED = "*** Sensitive Data Redacted ***"

private class CapturingLogger : AbstractLogger() {
    val lines = mutableListOf<Pair<LogLevel, String>>()
    override fun isEnabledFor(level: LogLevel): Boolean = true
    override fun log(level: LogLevel, t: Throwable?, msg: MessageSupplier) {
        lines.add(level to msg())
    }
}

private class CapturingTelemetryProvider(logger: Logger) : AbstractTelemetryProvider() {
    override val loggerProvider: LoggerProvider = object : LoggerProvider {
        override fun getOrCreateLogger(name: String): Logger = logger
    }
}

class DefaultAwsSignerLoggingTest {
    private val request = HttpRequest {
        method = HttpMethod.GET
        url {
            host = Host.Domain("bucket.s3.us-east-1.amazonaws.com")
            path.encoded = "/key"
        }
        body = HttpBody.Empty
    }

    private fun config(redacted: Set<String>) = AwsSigningConfig {
        region = "us-east-1"
        service = "s3"
        signingDate = Instant.fromIso8601("20150830T123600Z")
        credentials = Credentials("AKID", "SECRET", SESSION_TOKEN)
        logRequest = true
        logRedactedHeaders = redacted
    }

    private suspend fun sign(config: AwsSigningConfig): Pair<AwsSigningResult<HttpRequest>, List<Pair<LogLevel, String>>> {
        val logger = CapturingLogger()
        val signer = DefaultAwsSigner { telemetryProvider = CapturingTelemetryProvider(logger) }
        return signer.sign(request, config) to logger.lines
    }

    private fun List<Pair<LogLevel, String>>.canonicalEntry(): String = single { it.first == LogLevel.Trace && it.second.startsWith("Canonical request:") }.second

    @Test
    fun testCanonicalRequestLogRedactsHeader() = runTest {
        val (unredacted, unredactedLines) = sign(config(emptySet()))
        val (redacted, lines) = sign(config(setOf("x-amz-SECURITY-token")))

        val canonical = lines.canonicalEntry()
        assertTrue(canonical.contains("x-amz-security-token:$REDACTED"), canonical)
        lines.forEach { assertFalse(it.second.contains(SESSION_TOKEN), it.second) }

        // Redaction is opt-in: without it, the canonical request is logged in full
        assertTrue(unredactedLines.canonicalEntry().contains("x-amz-security-token:$SESSION_TOKEN"))

        // Signing is unaffected
        assertContentEquals(unredacted.signature, redacted.signature)
        assertEquals(unredacted.output.headers["Authorization"], redacted.output.headers["Authorization"])
        assertEquals(SESSION_TOKEN, redacted.output.headers["X-Amz-Security-Token"])
    }
}
