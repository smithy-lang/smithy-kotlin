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

    @Test
    fun testEnvironment() {
        val all = provider.getAllEnvVars()
        assertTrue(all.isNotEmpty())
        // compared without printing the values, which can be secrets (such as AWS credentials) in CI
        all.entries.take(5).forEach { (k, v) -> assertTrue(provider.getenv(k) == v, "getenv($k) differs from getAllEnvVars()") }
        assertNull(provider.getenv("SMITHY_KOTLIN_WASM_DOES_NOT_EXIST"))
        // inherited object members are not environment variables
        listOf("constructor", "__proto__", "toString", "hasOwnProperty").forEach {
            assertNull(provider.getenv(it), "getenv($it)")
            assertFalse(all.containsKey(it), "getAllEnvVars() contains $it")
        }
        assertNull(provider.getProperty("java.version"))
        assertTrue(provider.getAllProperties().isEmpty())
    }

    @Test
    fun testOsInfo() {
        val os = provider.osInfo()
        assertNotEquals(OsFamily.Unknown, os.family, "unmapped process.platform: ${nodePlatform()}")
        assertFalse(os.version.isNullOrEmpty(), "expected an OS version on Node.js")
    }
}

// The raw Node.js platform name, for failure messages
private fun nodePlatform(): String = js("process.platform")
