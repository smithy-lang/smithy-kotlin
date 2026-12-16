/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

/**
 * Timer reads for [DudectTimingTest]. A sample's time is [dudectTimerEnd] minus [dudectTimerStart], in
 * [DUDECT_TIMER_UNIT]. Where the platform allows it, the reads are serialized: the start read waits for earlier work,
 * and the end read waits for the timed work to finish, so neighboring code can't overlap a sample by a data-dependent
 * amount.
 */
internal expect fun dudectTimerStart(): Long

internal expect fun dudectTimerEnd(): Long

internal expect val DUDECT_TIMER_UNIT: String

/** The value of environment variable [name], or null if it's unset or the platform can't read it */
internal expect fun dudectEnvironmentVariable(name: String): String?

/** True on an x86-64 Intel CPU. False where the platform can't tell. */
internal expect fun dudectCpuIsIntelX86(): Boolean
