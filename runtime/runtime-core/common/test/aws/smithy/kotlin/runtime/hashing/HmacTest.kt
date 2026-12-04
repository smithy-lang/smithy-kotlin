/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import kotlin.test.Test

class HmacTest {
    @Test
    fun testKnownVectors() {
        assertHmacVectors { vector ->
            val supplier: HashSupplier = when (vector.algorithm) {
                "md5" -> ::Md5
                "sha1" -> ::Sha1
                "sha256" -> ::Sha256
                else -> error("Unknown algorithm ${vector.algorithm}")
            }
            hmac(vector.key, vector.message, supplier)
        }
    }
}
