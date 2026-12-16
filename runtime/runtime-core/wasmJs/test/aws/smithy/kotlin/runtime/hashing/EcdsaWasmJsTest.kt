/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// On wasmJs, ecdsaSecp256r1 derives nonces per RFC 6979, so its signatures can be compared byte for byte with the
// RFC's.
@OptIn(ExperimentalStdlibApi::class)
class EcdsaWasmJsTest {
    // RFC 6979 appendix A.2.5 (P-256 with SHA-256)
    private val privateKey = "c9afa9d845ba75166b5c215767b1d6934e50c3db36e89b127b8a622b120f6721".hexToByteArray()
    private val sampleR = "efd48b2aacb6a8fd1140dd9cd45e81d69d2c877b56aaf991c34d0ea84eaf3716"
    private val sampleS = "f7cb1c942d657c41d436c7a1b6e29f65f3e900dbb9aff4064dc4ab2f843acda8"
    private val testR = "f1abb023518351cd71d881567b1ea663ed3efcf6c5132b354f28d3b0b7d38367"
    private val testS = "019f4113742a2b14bd25926b49c649155f267e60d3814b4c0cc84250e46f0083"

    @Test
    fun testRfc6979SampleDer() {
        val expected = "3046" + "022100$sampleR" + "022100$sampleS"
        assertEquals(expected, ecdsaSecp256r1(privateKey, "sample".encodeToByteArray()).toHexString())
    }

    @Test
    fun testRfc6979TestDer() {
        val expected = "3045" + "022100$testR" + "0220$testS"
        assertEquals(expected, ecdsaSecp256r1(privateKey, "test".encodeToByteArray()).toHexString())
    }

    @Test
    fun testRfc6979RawRs() {
        assertEquals(sampleR + sampleS, ecdsaSecp256r1Rs(privateKey, "sample".encodeToByteArray()).toHexString())
        assertEquals(testR + testS, ecdsaSecp256r1Rs(privateKey, "test".encodeToByteArray()).toHexString())
    }

    // SigV4a passes keys encoded by BigInteger.toByteArray(): 33 bytes when the top bit is set, fewer than 32 when the
    // top 9 bits are zero. Each encoding of the same key must give the same signature.
    @Test
    fun testKeyEncodings() {
        val message = "sample".encodeToByteArray()
        val expected = ecdsaSecp256r1(privateKey, message).toHexString()
        assertEquals(expected, ecdsaSecp256r1(byteArrayOf(0) + privateKey, message).toHexString())

        // Top byte zero and next bit clear, as BigInteger.toByteArray() encodes it in 31 bytes
        val shortKey = "0012a9d845ba75166b5c215767b1d6934e50c3db36e89b127b8a622b120f6721".hexToByteArray()
        val shortExpected = ecdsaSecp256r1(shortKey, message).toHexString()
        assertEquals(shortExpected, ecdsaSecp256r1(shortKey.copyOfRange(1, 32), message).toHexString())
        assertEquals(shortExpected, ecdsaSecp256r1(byteArrayOf(0, 0) + shortKey, message).toHexString())
    }

    @Test
    fun testAcceptsLargestKey() {
        // n - 1
        val key = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550".hexToByteArray()
        assertEquals(64, ecdsaSecp256r1Rs(key, "sample".encodeToByteArray()).size)
    }

    @Test
    fun testRejectsOutOfRangeKeys() {
        val message = "sample".encodeToByteArray()
        // 0 (empty or all zero bytes), the group order n, 2^256 - 1, and a value wider than 256 bits
        val n = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551".hexToByteArray()
        assertFailsWith<IllegalArgumentException> { ecdsaSecp256r1(ByteArray(0), message) }
        assertFailsWith<IllegalArgumentException> { ecdsaSecp256r1(ByteArray(32), message) }
        assertFailsWith<IllegalArgumentException> { ecdsaSecp256r1(n, message) }
        assertFailsWith<IllegalArgumentException> { ecdsaSecp256r1(ByteArray(32) { -1 }, message) }
        assertFailsWith<IllegalArgumentException> { ecdsaSecp256r1(byteArrayOf(1) + privateKey, message) }
    }
}
