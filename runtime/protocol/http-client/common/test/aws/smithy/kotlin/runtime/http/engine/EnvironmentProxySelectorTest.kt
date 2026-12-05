/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.net.url.Url
import aws.smithy.kotlin.runtime.util.PlatformEnvironProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

data class TestPlatformEnvironmentProvider(
    private val env: Map<String, String> = emptyMap(),
    private val props: Map<String, String> = emptyMap(),
) : PlatformEnvironProvider {
    override fun getenv(key: String): String? = env[key]
    override fun getAllEnvVars(): Map<String, String> = env
    override fun getProperty(key: String): String? = props[key]
    override fun getAllProperties(): Map<String, String> = props
}

class EnvironmentProxySelectorTest {
    private data class TestCase(
        val expected: ProxyConfig,
        val url: String = "https://aws.amazon.com",
        val env: Map<String, String> = emptyMap(),
        val props: Map<String, String> = emptyMap(),
    )

    private val httpsProxyEnv = mapOf("https_proxy" to "http://test.proxy.aws")
    private val httpProxyEnv = mapOf("http_proxy" to "http://test.proxy.aws")

    private val httpsProxyProps = mapOf(
        "https.proxyHost" to "test.proxy.aws",
        // defaults to the protocol (443), set it to 80 to re-use the expected proxy config between
        // environment and property tests
        "https.proxyPort" to "80",
    )
    private val httpProxyProps = mapOf("http.proxyHost" to "test.proxy.aws")
    private val wildcardPrefixNonProxyProps = mapOf("http.nonProxyHosts" to "*amazon.com")
    private val wildcardSuffixNonProxyProps = mapOf("http.nonProxyHosts" to "amazon.co*")

    private val expectedProxyConfig = ProxyConfig.Http(Url.parse("http://test.proxy.aws"))

    private val tests = listOf(
        // no props
        TestCase(ProxyConfig.Direct),
        TestCase(ProxyConfig.Direct, "http://aws.amazon.com", env = mapOf("http_proxy" to "")),
        TestCase(ProxyConfig.Direct, "http://aws.amazon.com", env = mapOf("http_proxy" to " ")),
        TestCase(ProxyConfig.Direct, "http://aws.amazon.com", props = mapOf("http.proxyHost" to "")),
        TestCase(ProxyConfig.Direct, "http://aws.amazon.com", props = mapOf("http.proxyHost" to " ")),
        TestCase(ProxyConfig.Direct, env = mapOf("https_proxy" to "")),
        TestCase(ProxyConfig.Direct, env = mapOf("https_proxy" to " ")),
        TestCase(ProxyConfig.Direct, props = mapOf("https.proxyHost" to "")),
        TestCase(ProxyConfig.Direct, props = mapOf("https.proxyHost" to " ")),

        // no proxy
        TestCase(ProxyConfig.Direct, env = mapOf("no_proxy" to "aws.amazon.com") + httpsProxyEnv),
        TestCase(ProxyConfig.Direct, env = mapOf("no_proxy" to ".amazon.com") + httpsProxyEnv),

        TestCase(ProxyConfig.Direct, props = mapOf("http.noProxyHosts" to "aws.amazon.com") + httpsProxyProps),
        TestCase(ProxyConfig.Direct, props = mapOf("http.noProxyHosts" to ".amazon.com") + httpsProxyProps),

        TestCase(ProxyConfig.Direct, props = mapOf("http.nonProxyHosts" to "aws.amazon.com") + httpsProxyProps),
        TestCase(ProxyConfig.Direct, props = mapOf("http.nonProxyHosts" to ".amazon.com") + httpsProxyProps),

        // no proxy w/ wildcards

        TestCase(ProxyConfig.Direct, "https://aws.amazon.com", props = wildcardPrefixNonProxyProps + httpsProxyProps),
        TestCase(ProxyConfig.Direct, "https://blamazon.com", props = wildcardPrefixNonProxyProps + httpsProxyProps),
        TestCase(ProxyConfig.Direct, "https://amazon.com", props = wildcardPrefixNonProxyProps + httpsProxyProps),
        TestCase(expectedProxyConfig, "https://aws.com", props = wildcardPrefixNonProxyProps + httpsProxyProps),
        TestCase(expectedProxyConfig, "https://amazon.com.br", props = wildcardPrefixNonProxyProps + httpsProxyProps),

        TestCase(ProxyConfig.Direct, "https://amazon.com", props = wildcardSuffixNonProxyProps + httpsProxyProps),
        TestCase(ProxyConfig.Direct, "https://amazon.com.br", props = wildcardSuffixNonProxyProps + httpsProxyProps),
        TestCase(ProxyConfig.Direct, "https://amazon.co.jp", props = wildcardSuffixNonProxyProps + httpsProxyProps),
        TestCase(expectedProxyConfig, "https://aws.amazon.com", props = wildcardSuffixNonProxyProps + httpsProxyProps),
        TestCase(expectedProxyConfig, "https://blamazon.com", props = wildcardSuffixNonProxyProps + httpsProxyProps),

        // multiple no proxy hosts normalization
        TestCase(ProxyConfig.Direct, env = mapOf("no_proxy" to "example.com,.amazon.com") + httpsProxyEnv),
        TestCase(ProxyConfig.Direct, props = mapOf("http.noProxyHosts" to "example.com|.amazon.com") + httpsProxyProps),
        TestCase(ProxyConfig.Direct, props = mapOf("http.nonProxyHosts" to "example.com|.amazon.com") + httpsProxyProps),

        // environment
        TestCase(expectedProxyConfig, env = httpsProxyEnv),
        TestCase(expectedProxyConfig, props = httpsProxyProps),

        // unmatched scheme (https url with http proxy set)
        TestCase(ProxyConfig.Direct, env = httpProxyEnv),
        TestCase(ProxyConfig.Direct, props = httpProxyProps),

        // no_proxy set but doesn't match
        TestCase(expectedProxyConfig, env = httpsProxyEnv + mapOf("no_proxy" to "example.com")),

        // prioritize http.nonProxyHosts over http.noProxyHosts
        TestCase(ProxyConfig.Direct, props = mapOf("http.nonProxyHosts" to "example.com|.amazon.com", "http.noProxyHosts" to "") + httpsProxyProps),

        // even though http.noProxyHosts is configured to go ProxyConfig.Direct, nonProxyHosts is present and should be prioritized
        TestCase(expectedProxyConfig, props = mapOf("http.nonProxyHosts" to "", "http.noProxyHosts" to "example.com|.amazon.com") + httpsProxyProps),
    )

    @Test
    fun testSelect() {
        tests.forEachIndexed { idx, testCase ->
            val testProvider = TestPlatformEnvironmentProvider(testCase.env, testCase.props)
            val selector = EnvironmentProxySelector(testProvider)
            val url = Url.parse(testCase.url)
            val actual = selector.select(url)
            assertEquals(testCase.expected, actual, "[idx=$idx] expected $testCase resulted in proxy config: $actual")
        }
    }

    private data class FailCase(
        val env: Map<String, String> = emptyMap(),
        val props: Map<String, String> = emptyMap(),
    )

    private val failCases = listOf(
        // Invalid ports specified
        FailCase(props = mapOf("http.proxyHost" to "test.proxy.aws", "http.proxyPort" to "0")),
        FailCase(props = mapOf("http.proxyHost" to "test.proxy.aws", "http.proxyPort" to "x")),
        FailCase(props = mapOf("https.proxyHost" to "test.proxy.aws", "https.proxyPort" to "0")),
        FailCase(props = mapOf("https.proxyHost" to "test.proxy.aws", "https.proxyPort" to "x")),
        FailCase(env = mapOf("http_proxy" to "http://test.proxy.aws:0")),
        FailCase(env = mapOf("http_proxy" to "http://test.proxy.aws:x")),
        FailCase(env = mapOf("https_proxy" to "https://test.proxy.aws:0")),
        FailCase(env = mapOf("https_proxy" to "https://test.proxy.aws:x")),
    )

    @Test
    fun testSelectFailures() {
        failCases.forEachIndexed { idx, failCase ->
            val testProvider = TestPlatformEnvironmentProvider(failCase.env, failCase.props)
            val selector = EnvironmentProxySelector(testProvider)
            val exception = assertFailsWith<ClientException>("[idx=$idx] expected ClientException") {
                selector.select(Url.parse("http://localhost:8000")) // call `select` because proxy selector resolves env vars lazily
            }

            val expectedError = (failCase.env + failCase.props).map { (k, v) -> """$k="$v"""" }.joinToString(", ")

            assertContains(
                exception.message!!,
                expectedError,
                message = "[idx=$idx] unexpected error message ${exception.message}",
            )
        }
    }

    @Test
    fun testUnsupportedProxySchemeFromEnvironment() {
        listOf("https_proxy", "HTTPS_PROXY", "http_proxy", "HTTP_PROXY").forEach { envVar ->
            val testProvider = TestPlatformEnvironmentProvider(env = mapOf(envVar to "https://alice:s3cret@test.proxy.aws:8443"))
            val selector = EnvironmentProxySelector(testProvider)
            val exception = assertFailsWith<ClientException>(envVar) {
                selector.select(Url.parse("https://aws.amazon.com"))
            }

            val message = exception.message!!
            assertContains(message, "environment variable $envVar")
            assertContains(message, "`https`")
            assertFalse("s3cret" in message, message)
        }
    }
}
