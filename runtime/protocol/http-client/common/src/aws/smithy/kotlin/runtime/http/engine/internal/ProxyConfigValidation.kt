/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.engine.internal

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.engine.ProxyConfig
import aws.smithy.kotlin.runtime.net.toUrlString

/**
 * Verifies that this proxy configuration can be honored by an engine which connects to proxies in plaintext. Engines
 * only open plain TCP connections to an HTTP proxy (tunneling HTTPS requests through it with `CONNECT`), so a proxy
 * URL with any scheme other than `http` (for example `https://`) would otherwise be silently downgraded, exposing
 * proxy credentials and tunnel targets on the network.
 * @throws ClientException if this is a [ProxyConfig.Http] whose URL scheme is not `http`
 */
@InternalApi
public fun ProxyConfig.requireHttpProxyScheme() {
    if (this !is ProxyConfig.Http) return

    val scheme = url.scheme.protocolName
    if (scheme.lowercase() == "http") return

    // Deliberately omit url.userInfo so that proxy credentials never appear in exception messages or logs
    val proxy = "${url.host.toUrlString()}:${url.port}"
    throw ClientException(
        "Unsupported proxy URL scheme `$scheme` for proxy $proxy; only `http` proxy URLs are supported. Use an " +
            "`http://` proxy URL instead (a `Url { }` builder defaults to `https` unless `scheme` is set). Requests " +
            "to HTTPS endpoints are still encrypted because they are tunneled through the proxy with CONNECT.",
    )
}
