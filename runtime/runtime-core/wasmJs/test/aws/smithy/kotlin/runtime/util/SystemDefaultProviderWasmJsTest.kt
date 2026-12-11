/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.util

import kotlin.test.*

class SystemDefaultProviderWasmJsTest {
    private val provider = PlatformProvider.System

    @Test
    fun testPlatformFlags() {
        assertFalse(provider.isJvm)
        assertFalse(provider.isAndroid)
        assertFalse(provider.isNative)
        // the wasmJs tests run on Node.js
        assertTrue(provider.isNode, "expected Node.js")
    }
}
