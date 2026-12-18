/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import kotlin.time.TimeSource

private val origin = TimeSource.Monotonic.markNow()

internal actual fun dudectTimerStart(): Long = origin.elapsedNow().inWholeNanoseconds

internal actual fun dudectTimerEnd(): Long = origin.elapsedNow().inWholeNanoseconds

internal actual val DUDECT_TIMER_UNIT: String = "ns"

internal actual fun dudectEnvironmentVariable(name: String): String? = null

internal actual fun dudectCpuIsIntelX86(): Boolean = false
