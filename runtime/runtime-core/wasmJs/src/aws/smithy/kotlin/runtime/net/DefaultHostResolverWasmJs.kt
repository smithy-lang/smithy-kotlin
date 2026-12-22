/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.net

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.io.IOException
import aws.smithy.kotlin.runtime.util.PlatformProvider
import kotlinx.coroutines.await
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.Promise

/**
 * Default host resolver for Kotlin/Wasm (wasmJs).
 *
 * * IP literals (`127.0.0.1`, `::1`, `[::1]`, `fe80::1%lo`) resolve to themselves on every host, without a lookup, as
 *   `InetAddress.getAllByName` does on the JVM. Only ASCII digits, hex digits and separators count as a literal, with
 *   an optional zone ID of RFC 6874 unreserved characters, so a name such as `+127.0.0.1` goes to the lookup. The
 *   zone ID is not checked against the host's interfaces (the JVM rejects an unknown one; Node.js does not). The
 *   returned [HostAddress.hostname] is the literal as given.
 * * Node.js: other names are resolved with `dns.promises.lookup(hostname, { all: true })`, the operating system's
 *   resolver that Node.js's own networking uses. `node:dns` is loaded through `process.getBuiltinModule` after Node.js
 *   has been detected, never through `import`, so browser bundlers have no Node.js module to resolve. A failed lookup,
 *   or a result with no address that parses as an IP address, is reported as an [IOException], as
 *   `UnknownHostException` is on the JVM; addresses that do not parse are left out of the result. Cancellation is
 *   propagated unchanged, but the lookup itself cannot be aborted: it keeps its Node.js worker thread until the
 *   operating system's resolver returns.
 * * An empty host name is reported as an [IOException] without a lookup. This differs from the JVM, which resolves it
 *   to the loopback address, because Node.js 24 resolves it to no addresses and Node.js 26 rejects it.
 * * Other hosts, such as browsers, have no DNS API, so resolving a name throws a [ClientException] caused by an
 *   [UnsupportedOperationException]. Supply a [HostResolver] of your own on such hosts if one is required.
 */
internal actual object DefaultHostResolver : HostResolver {
    actual override suspend fun resolve(hostname: String): List<HostAddress> {
        parseIpLiteralOrNull(hostname)?.let { return listOf(HostAddress(hostname, it)) }

        if (hostname.isEmpty()) throw IOException("Failed to resolve host \"\": the host name is empty")

        if (!PlatformProvider.System.isNode) {
            val message = "Cannot resolve host \"$hostname\": the default host resolver on Kotlin/Wasm resolves host " +
                "names only on Node.js"
            throw ClientException(message, UnsupportedOperationException(message))
        }

        val addresses = try {
            val results = nodeLookupAll(hostname).await<JsArray<JsString>>()
            List(results.length) { i -> results[i].toString() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException("Failed to resolve host \"$hostname\"", e)
        }

        return toHostAddresses(hostname, addresses)
    }

    // No-op, matches JVM and native implementations
    actual override fun purgeCache(addr: HostAddress?) { }

    // No-op, matches JVM and native implementations
    actual override fun reportFailure(addr: HostAddress) { }
}

/**
 * The [HostAddress]es for the [addresses] a lookup of [hostname] returned. Addresses that do not parse as an IP
 * address are left out; an [IOException] naming them is thrown only when none parse.
 */
internal fun toHostAddresses(hostname: String, addresses: List<String>): List<HostAddress> {
    val resolved = addresses.mapNotNull { address ->
        (address.parseIpv4OrNull() ?: address.parseIpv6OrNull())?.let { HostAddress(hostname, it) }
    }
    if (resolved.isEmpty()) {
        throw IOException("Failed to resolve host \"$hostname\": no usable addresses found in $addresses")
    }
    return resolved
}

private fun parseIpLiteralOrNull(hostname: String): IpAddr? {
    val bracketed = hostname.length > 2 && hostname.startsWith('[') && hostname.endsWith(']')
    val literal = if (bracketed) hostname.substring(1, hostname.length - 1) else hostname

    // the shared parsers accept a leading sign and non-ASCII digits in an IPv4 part and any zone ID, which no resolver
    // treats as a literal, so only ASCII digits, hex digits and separators are let through, and a zone ID only of RFC
    // 6874 unreserved characters
    val address = literal.substringBefore('%')
    val zoneId = literal.substringAfter('%', missingDelimiterValue = "")
    if (!address.all(::isIpLiteralChar) || !zoneId.all(::isZoneIdChar)) return null

    return if (bracketed) literal.parseIpv6OrNull() else literal.parseIpv4OrNull() ?: literal.parseIpv6OrNull()
}

private fun isIpLiteralChar(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' || c == '.' || c == ':'

private fun isZoneIdChar(c: Char): Boolean = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c in "-._~"

// The addresses `dns.promises.lookup(hostname, { all: true })` resolves, in the order the resolver returns them. Only
// called after Node.js has been detected. A missing `process.getBuiltinModule` (Node.js before 20.16 and 22.3) rejects
// the promise with a clear message instead of a TypeError.
@Suppress("UNUSED_PARAMETER")
private fun nodeLookupAll(hostname: String): Promise<JsArray<JsString>> = js(
    "(() => { " +
        "if (typeof process.getBuiltinModule !== 'function') " +
        "return Promise.reject(new Error('process.getBuiltinModule is not available')); " +
        "return process.getBuiltinModule('node:dns').promises.lookup(hostname, { all: true })" +
        ".then((entries) => entries.map((entry) => String(entry.address))) " +
        "})()",
)
