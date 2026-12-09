/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.util

import kotlin.test.*

/**
 * Each test asserts the Node.js behaviour on Node.js and the browser behaviour in a browser, so it is meaningful in
 * both test runs.
 */
class SystemDefaultProviderWasmJsTest {
    private val provider = PlatformProvider.System

    @Test
    fun testPlatformFlags() {
        assertFalse(provider.isJvm)
        assertFalse(provider.isAndroid)
        assertFalse(provider.isNative)
        assertFalse(provider.isNode && provider.isBrowser, "isNode and isBrowser must not both be true")
        // the test tasks run either on Node.js or in a browser, never in another JavaScript host
        assertTrue(provider.isNode || provider.isBrowser, "expected Node.js or a browser")
    }
}
