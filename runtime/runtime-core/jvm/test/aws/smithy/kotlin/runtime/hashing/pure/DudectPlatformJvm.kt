/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import java.io.File

internal actual fun dudectTimerStart(): Long = System.nanoTime()

internal actual fun dudectTimerEnd(): Long = System.nanoTime()

internal actual val DUDECT_TIMER_UNIT: String = "ns"

internal actual fun dudectEnvironmentVariable(name: String): String? = System.getenv(name)

// Reads the vendor from /proc/cpuinfo, so only Linux can answer true
internal actual fun dudectCpuIsIntelX86(): Boolean {
    if (System.getProperty("os.arch") !in setOf("amd64", "x86_64")) return false
    val cpuinfo = File("/proc/cpuinfo")
    if (!cpuinfo.canRead()) return false
    return cpuinfo.useLines { lines ->
        lines.firstOrNull { it.startsWith("vendor_id") }?.substringAfter(':')?.trim() == "GenuineIntel"
    }
}
