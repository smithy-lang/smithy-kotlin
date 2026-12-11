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

    @Test
    fun testEnvironment() {
        if (provider.isNode) {
            val all = provider.getAllEnvVars()
            assertTrue(all.isNotEmpty())
            // compared without printing the values, which can be secrets (such as AWS credentials) in CI
            all.entries.take(5).forEach { (k, v) -> assertTrue(provider.getenv(k) == v, "getenv($k) differs from getAllEnvVars()") }
        } else {
            assertTrue(provider.getAllEnvVars().isEmpty())
        }
        assertNull(provider.getenv("SMITHY_KOTLIN_WASM_DOES_NOT_EXIST"))
        // inherited object members are not environment variables
        val allEnv = provider.getAllEnvVars()
        listOf("constructor", "__proto__", "toString", "hasOwnProperty").forEach {
            assertNull(provider.getenv(it), "getenv($it)")
            assertFalse(allEnv.containsKey(it), "getAllEnvVars() contains $it")
        }
        assertNull(provider.getProperty("java.version"))
        assertTrue(provider.getAllProperties().isEmpty())
    }

    @Test
    fun testOsInfo() {
        val os = provider.osInfo()
        if (provider.isNode) {
            assertNotEquals(OsFamily.Unknown, os.family)
            assertFalse(os.version.isNullOrEmpty(), "expected an OS version on Node.js")
        } else {
            assertEquals(OperatingSystem(OsFamily.Unknown, null), os)
        }
        assertTrue(provider.filePathSeparator == "/" || provider.filePathSeparator == "\\")
    }
}
