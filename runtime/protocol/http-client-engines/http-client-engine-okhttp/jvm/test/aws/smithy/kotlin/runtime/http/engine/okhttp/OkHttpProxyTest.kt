/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine.okhttp

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.engine.ProxyConfig
import aws.smithy.kotlin.runtime.http.engine.ProxySelector
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class OkHttpProxyTest {
    private fun proxyAuthChallenge(): Response = Response.Builder()
        .request(Request.Builder().url("https://aws.amazon.com/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(407)
        .message("Proxy Authentication Required")
        .header("Proxy-Authenticate", "Basic realm=\"proxy\"")
        .build()

    @Test
    fun testSelectorAllowsHttpProxy() {
        val selector = OkHttpProxySelector(ProxySelector { ProxyConfig.Http("http://proxy.example.com:8080") })
        val proxies = selector.select(URI("https://aws.amazon.com/"))
        assertEquals(Proxy.Type.HTTP, proxies.single().type())
    }

    @Test
    fun testSelectorRejectsHttpsProxy() {
        val selector = OkHttpProxySelector(ProxySelector { ProxyConfig.Http("https://proxy.example.com:8443") })
        val ex = assertFailsWith<UnsupportedProxySchemeException> { selector.select(URI("https://aws.amazon.com/")) }
        assertNotNull(ex.cause)
    }

    @Test
    fun testAuthenticatorSendsCredentialsForHttpProxy() {
        val authenticator = OkHttpProxyAuthenticator(ProxySelector { ProxyConfig.Http("http://alice:s3cret@proxy.example.com:8080") })
        val request = assertNotNull(authenticator.authenticate(null, proxyAuthChallenge()))
        assertNotNull(request.header("Proxy-Authorization"))
    }

    @Test
    fun testAuthenticatorWithholdsCredentialsForHttpsProxy() {
        val authenticator = OkHttpProxyAuthenticator(ProxySelector { ProxyConfig.Http("https://alice:s3cret@proxy.example.com:8443") })
        assertNull(authenticator.authenticate(null, proxyAuthChallenge()))
    }

    @Test
    fun testMapOkHttpExceptionsUnwrapsUnsupportedProxyScheme() {
        val cause = ClientException("unsupported proxy")
        val wrapped = IOException("canceled", UnsupportedProxySchemeException(cause))

        val ex = assertFailsWith<ClientException> { mapOkHttpExceptions { throw wrapped } }
        assertSame(cause, ex)
    }

    @Test
    fun testMapOkHttpExceptionsUnwrapsSuppressedUnsupportedProxyScheme() {
        val cause = ClientException("unsupported proxy")
        val wrapped = IOException("route failed").apply { addSuppressed(UnsupportedProxySchemeException(cause)) }

        val ex = assertFailsWith<ClientException> { mapOkHttpExceptions { throw wrapped } }
        assertSame(cause, ex)
    }

    @Test
    fun testFindUnsupportedProxySchemeExceptionStopsOnCycles() {
        val outer = IOException("outer")
        val inner = IOException("inner", outer)
        outer.addSuppressed(inner)
        assertNull(outer.findUnsupportedProxySchemeException())

        val target = UnsupportedProxySchemeException(ClientException("unsupported proxy"))
        inner.addSuppressed(target)
        assertSame(target, outer.findUnsupportedProxySchemeException())
    }

    @Test
    fun testMapOkHttpExceptionsStillWrapsOtherIOExceptions() {
        assertFailsWith<HttpException> { mapOkHttpExceptions { throw IOException("boom") } }
    }
}
