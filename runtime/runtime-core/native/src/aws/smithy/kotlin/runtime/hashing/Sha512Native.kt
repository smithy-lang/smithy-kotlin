/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.InternalApi

/**
 * This is a software implementation and is slower to calculate than hardware-accelerated hash functions.
 */
@InternalApi
public actual class Sha512 : Sha512Base() {
    private val delegate = Sha512Software()
    actual override fun update(input: ByteArray, offset: Int, length: Int): Unit = delegate.update(input, offset, length)
    actual override fun digest(): ByteArray = delegate.digest()
    actual override fun reset(): Unit = delegate.reset()
}
