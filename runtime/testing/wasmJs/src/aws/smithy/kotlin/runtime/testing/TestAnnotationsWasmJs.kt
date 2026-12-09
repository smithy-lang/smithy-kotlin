/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.testing

// kotlin-test has no class-level lifecycle annotations on Kotlin/Wasm (kotlin.test.BeforeClass / AfterClass are
// Native-only), so these are not honored on wasmJs: annotated functions do NOT run. They are currently only used by
// JVM tests.

/**
 * Not honored on Kotlin/Wasm (see file comment)
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class BeforeAll

/**
 * Not honored on Kotlin/Wasm (see file comment)
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class AfterAll

/**
 * No-op on Kotlin/Wasm: tests annotated with [IgnoreNative] still run on wasmJs.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class IgnoreNative

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class TestInstance(actual val value: TestLifecycle)

public actual enum class TestLifecycle {
    PER_CLASS,
    PER_METHOD,
}
