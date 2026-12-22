/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.net

import aws.smithy.kotlin.runtime.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlin.test.*

// The wasmJs tests run on Node.js, so these exercise the real node:dns lookup
class DefaultHostResolverWasmJsTest {
    @Test
    fun testResolveIpLiteralsWithoutLookup() = runTest {
        assertEquals(listOf(HostAddress("127.0.0.1", IpV4Addr.LOCALHOST)), HostResolver.Default.resolve("127.0.0.1"))
        assertEquals(listOf(HostAddress("::1", IpV6Addr.LOCALHOST)), HostResolver.Default.resolve("::1"))
        // node:dns itself rejects the bracketed form, so this one only resolves through the literal path
        assertEquals(listOf(HostAddress("[::1]", IpV6Addr.LOCALHOST)), HostResolver.Default.resolve("[::1]"))
    }

    @Test
    fun testSignedOrNonAsciiDigitsAreNotLiterals() = runTest {
        // the shared IPv4 parser accepts these; the resolver sends them to the lookup instead, which rejects them
        listOf("+127.0.0.1", "-0.0.0.0", "\u0661\u0662\u0667.0.0.1").forEach { host ->
            assertFailsWith<IOException>(host) { HostResolver.Default.resolve(host) }
        }
    }

    @Test
    fun testZoneIds() = runTest {
        // RFC 6874 unreserved characters, including a numeric zone, make a literal
        listOf("fe80::1%a-b.c_d~1", "fe80::1%1").forEach { host ->
            val ip = assertIs<IpV6Addr>(HostResolver.Default.resolve(host).single().address)
            assertEquals(host.substringAfter('%'), ip.zoneId)
        }
        // the shared IPv6 parser accepts any zone ID; the resolver sends these to the lookup instead, which rejects them
        listOf("fe80::1%a b", "fe80::1%\r\nX", "fe80::1%lo%x", "fe80::1%").forEach { host ->
            assertFailsWith<IOException>(host) { HostResolver.Default.resolve(host) }
        }
    }

    @Test
    fun testResolveUnknownHost() = runTest {
        // .invalid never resolves (RFC 6761)
        val host = "smithy-kotlin-wasm-test.invalid"
        val ex = assertFailsWith<IOException> { HostResolver.Default.resolve(host) }
        assertTrue(ex.message!!.contains(host), ex.message)
        // the cause carries Node.js's own error
        val cause = assertNotNull(ex.cause)
        // EAI_AGAIN when the network or the DNS server is unavailable
        assertTrue(listOf("ENOTFOUND", "EAI_AGAIN").any { cause.message.orEmpty().contains(it) }, cause.message)
    }

    @Test
    fun testResolveEmptyHostName() = runTest {
        // rejected before the lookup, which differs between Node.js versions
        val ex = assertFailsWith<IOException> { HostResolver.Default.resolve("") }
        assertTrue(ex.message!!.contains("the host name is empty"), ex.message)
    }

    @Test
    fun testResolveScopedIpv6Literal() = runTest {
        // a scoped IPv6 literal is a literal too: it resolves to itself and keeps its zone ID
        val address = HostResolver.Default.resolve("fe80::1%lo").single()
        assertEquals("fe80::1%lo", address.hostname)
        val ip = assertIs<IpV6Addr>(address.address)
        assertEquals("lo", ip.zoneId)
        assertContentEquals(byteArrayOf(0xfe.toByte(), 0x80.toByte()) + ByteArray(13) + byteArrayOf(1), ip.octets)
    }

    @Test
    fun testCancellationIsNotWrapped() = runTest {
        supervisorScope {
            // resolving a name suspends on the lookup; cancelling it must not turn into an IOException
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { HostResolver.Default.resolve("localhost") }
            deferred.cancel()
            assertFailsWith<CancellationException> { deferred.await() }
        }
    }

    @Test
    fun testUnparseableLookupResultsAreSkipped() {
        val ipv6 = IpV6Addr.parse("2001:db8::1")
        assertEquals(
            listOf(HostAddress("example.com", IpV4Addr.LOCALHOST), HostAddress("example.com", ipv6)),
            toHostAddresses("example.com", listOf("127.0.0.1", "not-an-address", "2001:db8::1")),
        )
        val ex = assertFailsWith<IOException> { toHostAddresses("example.com", listOf("not-an-address")) }
        assertTrue(ex.message!!.contains("not-an-address"), ex.message)
        assertFailsWith<IOException> { toHostAddresses("example.com", emptyList()) }
    }
}
