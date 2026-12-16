/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import aws.smithy.kotlin.runtime.hashing.HashFunction
import aws.smithy.kotlin.runtime.hashing.assertHmacVectors
import aws.smithy.kotlin.runtime.hashing.hmac
import kotlin.test.Test
import kotlin.test.assertEquals

// Known-answer vectors mirrored from runtime-core's hashing tests so the pure implementations are held to the same data

@OptIn(ExperimentalStdlibApi::class)
private fun HashFunction.hexDigest(input: ByteArray, repeat: Int = 1): String {
    repeat(repeat) { update(input) }
    return digest().toHexString()
}

class PureCrc32KnownVectorsTest {
    private val vectors = listOf(
        "foobar".encodeToByteArray() to 2666930069U,
        "123456789".encodeToByteArray() to 0xcbf43926U, // CRC-32/ISO-HDLC check value
        byteArrayOf(0) to 3523407757U,
        ByteArray(1024) { 0 } to 4021661486U,
        ByteArray(1024) { -1 } to 3090874356U,
    )

    @Test
    fun testVectors() {
        for ((input, expected) in vectors) {
            assertEquals(expected, PureCrc32().apply { update(input) }.digestValue())
        }
    }

    @Test
    fun testChainedChecksum() {
        val input = "foobar".encodeToByteArray()
        val crc = PureCrc32()
        crc.update(input, 0, 3)
        crc.update(input, 3, 3)
        assertEquals(2666930069U, crc.digestValue())
    }

    @Test
    fun testResetAndDigestResetValue() {
        val crc = PureCrc32()
        crc.update("foobar".encodeToByteArray())
        crc.reset()
        assertEquals(0U, crc.digestValue())

        crc.update("foobar".encodeToByteArray())
        assertEquals(2666930069U, crc.digestValue())
        assertEquals(0U, crc.digestValue())
    }
}

class PureMd5KnownVectorsTest {
    // https://www.ietf.org/rfc/rfc1321.txt
    private val vectors = listOf(
        "" to "d41d8cd98f00b204e9800998ecf8427e",
        "a" to "0cc175b9c0f1b6a831c399e269772661",
        "abc" to "900150983cd24fb0d6963f7d28e17f72",
        "message digest" to "f96b697d7cb7938d525a2f31aaf161d0",
        "abcdefghijklmnopqrstuvwxyz" to "c3fcd3d76192e4007dfb496cca67e13b",
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789" to "d174ab98d277d9f5a5611c2c9f419d9f",
        "12345678901234567890123456789012345678901234567890123456789012345678901234567890" to "57edf4a22be3c955ac49da2e2107b67a",
    )

    @Test
    fun testRfc1321Vectors() {
        for ((input, expected) in vectors) {
            assertEquals(expected, PureMd5().hexDigest(input.encodeToByteArray()), "input=\"$input\"")
        }
    }

    @Test
    fun testKnownCollision() {
        val message1 = intArrayOf(
            0xd1, 0x31, 0xdd, 0x02, 0xc5, 0xe6, 0xee, 0xc4, 0x69, 0x3d, 0x9a, 0x06, 0x98, 0xaf, 0xf9, 0x5c,
            0x2f, 0xca, 0xb5, 0x87, 0x12, 0x46, 0x7e, 0xab, 0x40, 0x04, 0x58, 0x3e, 0xb8, 0xfb, 0x7f, 0x89,
            0x55, 0xad, 0x34, 0x06, 0x09, 0xf4, 0xb3, 0x02, 0x83, 0xe4, 0x88, 0x83, 0x25, 0x71, 0x41, 0x5a,
            0x08, 0x51, 0x25, 0xe8, 0xf7, 0xcd, 0xc9, 0x9f, 0xd9, 0x1d, 0xbd, 0xf2, 0x80, 0x37, 0x3c, 0x5b,
            0xd8, 0x82, 0x3e, 0x31, 0x56, 0x34, 0x8f, 0x5b, 0xae, 0x6d, 0xac, 0xd4, 0x36, 0xc9, 0x19, 0xc6,
            0xdd, 0x53, 0xe2, 0xb4, 0x87, 0xda, 0x03, 0xfd, 0x02, 0x39, 0x63, 0x06, 0xd2, 0x48, 0xcd, 0xa0,
            0xe9, 0x9f, 0x33, 0x42, 0x0f, 0x57, 0x7e, 0xe8, 0xce, 0x54, 0xb6, 0x70, 0x80, 0xa8, 0x0d, 0x1e,
            0xc6, 0x98, 0x21, 0xbc, 0xb6, 0xa8, 0x83, 0x93, 0x96, 0xf9, 0x65, 0x2b, 0x6f, 0xf7, 0x2a, 0x70,
        ).map { it.toByte() }.toByteArray()

        val message2 = intArrayOf(
            0xd1, 0x31, 0xdd, 0x02, 0xc5, 0xe6, 0xee, 0xc4, 0x69, 0x3d, 0x9a, 0x06, 0x98, 0xaf, 0xf9, 0x5c,
            0x2f, 0xca, 0xb5, 0x07, 0x12, 0x46, 0x7e, 0xab, 0x40, 0x04, 0x58, 0x3e, 0xb8, 0xfb, 0x7f, 0x89,
            0x55, 0xad, 0x34, 0x06, 0x09, 0xf4, 0xb3, 0x02, 0x83, 0xe4, 0x88, 0x83, 0x25, 0xf1, 0x41, 0x5a,
            0x08, 0x51, 0x25, 0xe8, 0xf7, 0xcd, 0xc9, 0x9f, 0xd9, 0x1d, 0xbd, 0x72, 0x80, 0x37, 0x3c, 0x5b,
            0xd8, 0x82, 0x3e, 0x31, 0x56, 0x34, 0x8f, 0x5b, 0xae, 0x6d, 0xac, 0xd4, 0x36, 0xc9, 0x19, 0xc6,
            0xdd, 0x53, 0xe2, 0x34, 0x87, 0xda, 0x03, 0xfd, 0x02, 0x39, 0x63, 0x06, 0xd2, 0x48, 0xcd, 0xa0,
            0xe9, 0x9f, 0x33, 0x42, 0x0f, 0x57, 0x7e, 0xe8, 0xce, 0x54, 0xb6, 0x70, 0x80, 0x28, 0x0d, 0x1e,
            0xc6, 0x98, 0x21, 0xbc, 0xb6, 0xa8, 0x83, 0x93, 0x96, 0xf9, 0x65, 0xab, 0x6f, 0xf7, 0x2a, 0x70,
        ).map { it.toByte() }.toByteArray()

        val expected = "79054025255fb1a26e4bc422aef54eb4"
        assertEquals(expected, PureMd5().hexDigest(message1))
        assertEquals(expected, PureMd5().hexDigest(message2))
    }
}

// https://www.di-mgt.com.au/sha_testvectors.html
private const val SHA_448_BITS = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
private const val SHA_896_BITS =
    "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu"
private const val SHA_EXTREMELY_LONG = "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmno"

private data class ShaVector(val input: String, val repeat: Int, val expected: String)

class PureSha1KnownVectorsTest {
    private val vectors = listOf(
        ShaVector("abc", 1, "a9993e364706816aba3e25717850c26c9cd0d89d"),
        ShaVector("", 1, "da39a3ee5e6b4b0d3255bfef95601890afd80709"),
        ShaVector(SHA_448_BITS, 1, "84983e441c3bd26ebaae4aa1f95129e5e54670f1"),
        ShaVector(SHA_896_BITS, 1, "a49b2446a02c645bf419f995b67091253a04a259"),
        ShaVector("a", 1_000_000, "34aa973cd4c4daa4f61eeb2bdbad27316534016f"),
        ShaVector(SHA_EXTREMELY_LONG, 16_777_216, "7789f0c9ef7bfc40d93311143dfbe69e2017f592"),
    )

    @Test
    fun testVectors() {
        for ((input, repeat, expected) in vectors) {
            assertEquals(expected, PureSha1().hexDigest(input.encodeToByteArray(), repeat), "input=\"$input\" x $repeat")
        }
    }
}

class PureSha256KnownVectorsTest {
    private val vectors = listOf(
        ShaVector("abc", 1, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
        ShaVector("", 1, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        ShaVector(SHA_448_BITS, 1, "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"),
        ShaVector(SHA_896_BITS, 1, "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1"),
        ShaVector("a", 1_000_000, "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"),
        ShaVector(SHA_EXTREMELY_LONG, 16_777_216, "50e72a0e26442fe2552dc3938ac58658228c0cbfb1d2ca872ae435266fcd055e"),
    )

    @Test
    fun testVectors() {
        for ((input, repeat, expected) in vectors) {
            assertEquals(expected, PureSha256().hexDigest(input.encodeToByteArray(), repeat), "input=\"$input\" x $repeat")
        }
    }
}

class PureHmacKnownVectorsTest {
    @Test
    fun testKnownVectors() {
        assertHmacVectors { hmac(it.key, it.message, pureMerkleDamgardHashSupplier(it.algorithm)) }
    }
}
