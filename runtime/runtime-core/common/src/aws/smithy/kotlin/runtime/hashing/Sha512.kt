/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.InternalApi

@InternalApi
public abstract class Sha512Base : HashFunction {
    override val blockSizeBytes: Int = 128
    override val digestSizeBytes: Int = 64
}

/**
 * Implementation of NIST SHA-512 hash function. See: https://csrc.nist.gov/projects/hash-functions
 */
@InternalApi
public expect class Sha512() : Sha512Base {
    override fun update(input: ByteArray, offset: Int, length: Int)
    override fun digest(): ByteArray
    override fun reset()
    override val blockSizeBytes: Int
    override val digestSizeBytes: Int
}

/**
 * Compute the SHA-512 hash of the current [ByteArray]
 */
@InternalApi
public fun ByteArray.sha512(): ByteArray = hash(Sha512(), this)

/**
 * A software implementation of SHA-512 (FIPS 180-4) for platforms without a native one.
 */
internal class Sha512Software : Sha512Base() {
    private val state = LongArray(8)
    private val block = ByteArray(128)
    private val w = LongArray(80)
    private var blockLen = 0
    private var byteCount = 0L

    init {
        reset()
    }

    override fun update(input: ByteArray, offset: Int, length: Int) {
        var off = offset
        var len = length
        byteCount += len

        if (blockLen > 0) {
            val n = minOf(len, 128 - blockLen)
            input.copyInto(block, blockLen, off, off + n)
            blockLen += n
            off += n
            len -= n
            if (blockLen == 128) {
                compress(block, 0)
                blockLen = 0
            }
        }

        while (len >= 128) {
            compress(input, off)
            off += 128
            len -= 128
        }

        if (len > 0) {
            input.copyInto(block, 0, off, off + len)
            blockLen = len
        }
    }

    override fun digest(): ByteArray {
        val bitCount = byteCount shl 3
        val bitCountHigh = byteCount ushr 61

        block[blockLen++] = 0x80.toByte()
        if (blockLen > 112) {
            block.fill(0, blockLen, 128)
            compress(block, 0)
            blockLen = 0
        }
        block.fill(0, blockLen, 112)
        bitCountHigh.toBigEndianBytes(block, 112)
        bitCount.toBigEndianBytes(block, 120)
        compress(block, 0)

        val out = ByteArray(64)
        for (i in 0 until 8) state[i].toBigEndianBytes(out, i * 8)
        reset()
        return out
    }

    override fun reset() {
        H0.copyInto(state)
        block.fill(0)
        blockLen = 0
        byteCount = 0
    }

    private fun compress(input: ByteArray, offset: Int) {
        for (t in 0 until 16) {
            var v = 0L
            for (j in 0 until 8) v = (v shl 8) or (input[offset + t * 8 + j].toLong() and 0xff)
            w[t] = v
        }
        for (t in 16 until 80) {
            val s0 = w[t - 15].rotateRight(1) xor w[t - 15].rotateRight(8) xor (w[t - 15] ushr 7)
            val s1 = w[t - 2].rotateRight(19) xor w[t - 2].rotateRight(61) xor (w[t - 2] ushr 6)
            w[t] = w[t - 16] + s0 + w[t - 7] + s1
        }

        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]

        for (t in 0 until 80) {
            val s1 = e.rotateRight(14) xor e.rotateRight(18) xor e.rotateRight(41)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = h + s1 + ch + K[t] + w[t]
            val s0 = a.rotateRight(28) xor a.rotateRight(34) xor a.rotateRight(39)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }

        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
        state[4] += e
        state[5] += f
        state[6] += g
        state[7] += h
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    private companion object {
        val H0: LongArray = ulongArrayOf(
            0x6a09e667f3bcc908uL,
            0xbb67ae8584caa73buL,
            0x3c6ef372fe94f82buL,
            0xa54ff53a5f1d36f1uL,
            0x510e527fade682d1uL,
            0x9b05688c2b3e6c1fuL,
            0x1f83d9abfb41bd6buL,
            0x5be0cd19137e2179uL,
        ).toLongArray()

        val K: LongArray = ulongArrayOf(
            0x428a2f98d728ae22uL, 0x7137449123ef65cduL, 0xb5c0fbcfec4d3b2fuL, 0xe9b5dba58189dbbcuL,
            0x3956c25bf348b538uL, 0x59f111f1b605d019uL, 0x923f82a4af194f9buL, 0xab1c5ed5da6d8118uL,
            0xd807aa98a3030242uL, 0x12835b0145706fbeuL, 0x243185be4ee4b28cuL, 0x550c7dc3d5ffb4e2uL,
            0x72be5d74f27b896fuL, 0x80deb1fe3b1696b1uL, 0x9bdc06a725c71235uL, 0xc19bf174cf692694uL,
            0xe49b69c19ef14ad2uL, 0xefbe4786384f25e3uL, 0x0fc19dc68b8cd5b5uL, 0x240ca1cc77ac9c65uL,
            0x2de92c6f592b0275uL, 0x4a7484aa6ea6e483uL, 0x5cb0a9dcbd41fbd4uL, 0x76f988da831153b5uL,
            0x983e5152ee66dfabuL, 0xa831c66d2db43210uL, 0xb00327c898fb213fuL, 0xbf597fc7beef0ee4uL,
            0xc6e00bf33da88fc2uL, 0xd5a79147930aa725uL, 0x06ca6351e003826fuL, 0x142929670a0e6e70uL,
            0x27b70a8546d22ffcuL, 0x2e1b21385c26c926uL, 0x4d2c6dfc5ac42aeduL, 0x53380d139d95b3dfuL,
            0x650a73548baf63deuL, 0x766a0abb3c77b2a8uL, 0x81c2c92e47edaee6uL, 0x92722c851482353buL,
            0xa2bfe8a14cf10364uL, 0xa81a664bbc423001uL, 0xc24b8b70d0f89791uL, 0xc76c51a30654be30uL,
            0xd192e819d6ef5218uL, 0xd69906245565a910uL, 0xf40e35855771202auL, 0x106aa07032bbd1b8uL,
            0x19a4c116b8d2d0c8uL, 0x1e376c085141ab53uL, 0x2748774cdf8eeb99uL, 0x34b0bcb5e19b48a8uL,
            0x391c0cb3c5c95a63uL, 0x4ed8aa4ae3418acbuL, 0x5b9cca4f7763e373uL, 0x682e6ff3d6b2b8a3uL,
            0x748f82ee5defb2fcuL, 0x78a5636f43172f60uL, 0x84c87814a1f0ab72uL, 0x8cc702081a6439ecuL,
            0x90befffa23631e28uL, 0xa4506cebde82bde9uL, 0xbef9a3f7b2c67915uL, 0xc67178f2e372532buL,
            0xca273eceea26619cuL, 0xd186b8c721c0c207uL, 0xeada7dd6cde0eb1euL, 0xf57d4f7fee6ed178uL,
            0x06f067aa72176fbauL, 0x0a637dc5a2c898a6uL, 0x113f9804bef90daeuL, 0x1b710b35131c471buL,
            0x28db77f523047d84uL, 0x32caab7b40c72493uL, 0x3c9ebe0a15c9bebcuL, 0x431d67c49c100d4cuL,
            0x4cc5d4becb3e42b6uL, 0x597f299cfc657e2auL, 0x5fcb6fab3ad6faecuL, 0x6c44198c4a475817uL,
        ).toLongArray()
    }
}
