/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine.internal

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.http.engine.ProxyConfig
import aws.smithy.kotlin.runtime.net.Host
import aws.smithy.kotlin.runtime.net.url.Url
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ProxyConfigValidationTest {
    @Test
    fun testDirectIsAllowed() {
        ProxyConfig.Direct.requireHttpProxyScheme()
    }

    @Test
    fun testHttpIsAllowed() {
        ProxyConfig.Http("http://proxy.example.com:8080").requireHttpProxyScheme()
        ProxyConfig.Http("http://user:pass@proxy.example.com:8080").requireHttpProxyScheme()
        ProxyConfig.Http("HTTP://proxy.example.com:8080").requireHttpProxyScheme()
    }

    @Test
    fun testHttpsIsRejected() {
        val ex = assertFailsWith<ClientException> {
            ProxyConfig.Http("https://proxy.example.com:8443").requireHttpProxyScheme()
        }
        assertContains(ex.message!!, "`https`")
        assertContains(ex.message!!, "proxy.example.com:8443")
    }

    @Test
    fun testOtherSchemesAreRejected() {
        listOf("socks5://proxy.example.com:1080", "ws://proxy.example.com:80").forEach { url ->
            assertFailsWith<ClientException>(url) {
                ProxyConfig.Http(url).requireHttpProxyScheme()
            }
        }
    }

    @Test
    fun testBuilderDefaultSchemeIsRejected() {
        val url = Url {
            host = Host.parse("proxy.example.com")
            port = 8080
        }
        val ex = assertFailsWith<ClientException> { ProxyConfig.Http(url).requireHttpProxyScheme() }
        assertContains(ex.message!!, "`http://`")
    }

    @Test
    fun testMessageFormatsIpv6Host() {
        val ex = assertFailsWith<ClientException> {
            ProxyConfig.Http("https://[::1]:8443").requireHttpProxyScheme()
        }
        assertContains(ex.message!!, "[::1]:8443")
    }

    @Test
    fun testMessageOmitsCredentials() {
        val ex = assertFailsWith<ClientException> {
            ProxyConfig.Http("https://alice:s3cret@proxy.example.com:8443").requireHttpProxyScheme()
        }
        assertFalse("alice" in ex.message!!, ex.message)
        assertFalse("s3cret" in ex.message!!, ex.message)
    }
}
