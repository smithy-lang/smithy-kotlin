/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.testing

// Effectively ignored on Kotlin/Wasm: kotlin-test has no class-level lifecycle annotations there (BeforeClass /
// AfterClass are Native-only), so annotated functions do not run. This is fine because only JVM tests use them.
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class BeforeAll

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class AfterAll

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class IgnoreNative { /* no-op on Kotlin/Wasm */ }

// Effectively ignored on Kotlin/Wasm. This is fine because we only use this to enable non-static @BeforeAll/@AfterAll
// methods on JVM.
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
public actual annotation class TestInstance(actual val value: TestLifecycle)

public actual enum class TestLifecycle {
    PER_CLASS,
    PER_METHOD,
}
