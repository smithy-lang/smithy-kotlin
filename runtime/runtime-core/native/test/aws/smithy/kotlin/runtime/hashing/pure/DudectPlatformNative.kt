/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import aws.smithy.kotlin.runtime.hashing.pure.timer.dudect_cpu_is_intel_x86
import aws.smithy.kotlin.runtime.hashing.pure.timer.dudect_has_rdtscp
import aws.smithy.kotlin.runtime.hashing.pure.timer.dudect_timer_end
import aws.smithy.kotlin.runtime.hashing.pure.timer.dudect_timer_end_no_rdtscp
import aws.smithy.kotlin.runtime.hashing.pure.timer.dudect_timer_start
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

@OptIn(ExperimentalForeignApi::class)
private val hasRdtscp = dudect_has_rdtscp() != 0

// x86-64: lfence; rdtsc ... rdtscp; lfence. arm64: isb; cntvct_el0. See dudectTimer.def.
@OptIn(ExperimentalForeignApi::class)
internal actual fun dudectTimerStart(): Long = dudect_timer_start().toLong()

@OptIn(ExperimentalForeignApi::class)
internal actual fun dudectTimerEnd(): Long = (if (hasRdtscp) dudect_timer_end() else dudect_timer_end_no_rdtscp()).toLong()

internal actual val DUDECT_TIMER_UNIT: String = "ticks"

@OptIn(ExperimentalForeignApi::class)
internal actual fun dudectEnvironmentVariable(name: String): String? = getenv(name)?.toKString()

@OptIn(ExperimentalForeignApi::class)
internal actual fun dudectCpuIsIntelX86(): Boolean = dudect_cpu_is_intel_x86() != 0
