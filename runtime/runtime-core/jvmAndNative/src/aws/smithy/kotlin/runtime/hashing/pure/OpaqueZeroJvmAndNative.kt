/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import kotlinx.atomicfu.atomic

/*
 * A real atomic object: neither the JIT nor LLVM can assume its value. On Kotlin/Native this holds because atomicfu's
 * native IR transformation is off (kotlinx.atomicfu.enableNativeIrTransformation=false in gradle.properties). That
 * setting is read when this library is built, not by consumers' builds. With it on, atomic(0) would compile to a
 * @Volatile field, the form LLVM folded away. The dudect workflow runs when gradle.properties or the atomicfu version
 * changes, so it would catch that.
 */
private val zero = atomic(0)

internal actual fun opaqueZero(): Int = zero.value
