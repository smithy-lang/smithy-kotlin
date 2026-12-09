/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.http.test

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.http.SdkHttpClient
import aws.smithy.kotlin.runtime.http.engine.ProxyConfig
import aws.smithy.kotlin.runtime.http.engine.ProxySelector
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.url
import aws.smithy.kotlin.runtime.http.test.util.AbstractEngineTest
import aws.smithy.kotlin.runtime.http.test.util.engineConfig
import aws.smithy.kotlin.runtime.http.test.util.test
import aws.smithy.kotlin.runtime.net.url.Url
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private const val REQUEST_PATH = "/proxy-scheme-test"

class UnsupportedProxySchemeTest : AbstractEngineTest() {
    @Test
    fun testHttpsProxyIsRejectedBeforeConnecting() = testRejected { port ->
        ProxySelector { ProxyConfig.Http("https://alice:s3cret@127.0.0.1:$port") }
    }

    @Test
    fun testHttpsProxyForOriginOnlyLookupIsRejectedBeforeConnecting() = testRejected(
        // CRT selects the proxy once per request from the full URL, so there is no second lookup to diverge
        skipEngines = setOf("CrtHttpEngine"),
    ) { port ->
        // Answers `http` for the full request URL but `https` for the origin-only URL OkHttp uses for its own route
        // selection, simulating a selector that does not return a stable result. The lookup OkHttp connects with must
        // be the one that is checked.
        ProxySelector { url ->
            val scheme = if (REQUEST_PATH in url.toString()) "http" else "https"
            ProxyConfig.Http("$scheme://alice:s3cret@127.0.0.1:$port")
        }
    }

    private fun testRejected(skipEngines: Set<String> = emptySet(), selectorFor: (port: Int) -> ProxySelector) {
        var proxy: ServerSocket? = null
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, ex -> uncaught += ex }
        try {
            testEngines(skipEngines) {
                engineConfig {
                    // engineConfig runs once per engine, so each engine gets its own listening socket
                    proxy?.close()
                    val socket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).also { proxy = it }
                    proxySelector = selectorFor(socket.localPort)
                }

                test { _, client -> assertRejectedWithoutConnecting(client, proxy!!) }
            }
            // engines are closed by now, so any dispatcher thread that failed has already reported it
            assertEquals(emptyList(), uncaught.toList(), "exceptions escaped to an uncaught exception handler")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(originalHandler)
            proxy?.close()
        }
    }

    private suspend fun assertRejectedWithoutConnecting(client: SdkHttpClient, proxy: ServerSocket) {
        listOf("https", "http").forEach { scheme ->
            val req = HttpRequest {
                url(Url.parse("$scheme://aws.amazon.com$REQUEST_PATH?q=1"))
            }

            val ex = assertFailsWith<ClientException>("${client.engine} $scheme target") { client.call(req) }
            assertFalse("s3cret" in ex.message!!, ex.message)
        }

        proxy.soTimeout = 250
        assertFailsWith<SocketTimeoutException>("${client.engine} connected to the proxy") {
            proxy.accept().close()
        }
    }
}
