/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

/*
 * Binaryen optimizes the whole wasm program. If nothing in that program writes a Kotlin global, it can prove the global
 * is always 0 and remove it, and an atomic is a plain global on single-threaded wasm. A call into JavaScript is outside
 * what binaryen can see, so its result stays hidden whatever else the consumer's program contains.
 */
@JsFun("() => 0")
private external fun jsZero(): Int

internal actual fun opaqueZero(): Int = jsZero()
