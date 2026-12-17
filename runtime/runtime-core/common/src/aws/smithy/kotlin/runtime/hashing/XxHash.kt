/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.InternalApi

// Ported from the reference implementation at https://github.com/Cyan4973/xxHash (xxhash.h, BSD 2-Clause License).
// All hashes here use a seed of 0 and, for XXH3, the default secret.

private val PRIME32_1: Long = 0x9E3779B1L
private val PRIME32_2: Long = 0x85EBCA77L
private val PRIME32_3: Long = 0xC2B2AE3DL
private val PRIME64_1: Long = 0x9E3779B185EBCA87uL.toLong()
private val PRIME64_2: Long = 0xC2B2AE3D27D4EB4FuL.toLong()
private val PRIME64_3: Long = 0x165667B19E3779F9uL.toLong()
private val PRIME64_4: Long = 0x85EBCA77C2B2AE63uL.toLong()
private val PRIME64_5: Long = 0x27D4EB2F165667C5uL.toLong()
private val PRIME_MX1: Long = 0x165667919E3779F9uL.toLong()
private val PRIME_MX2: Long = 0x9FB21C651E98DF25uL.toLong()

private const val LOW_32_BITS: Long = 0xFFFFFFFFL

/**
 * XXH64 (64-bit xxHash) checksum. [digest] returns the big-endian (canonical) bytes of the hash.
 *
 * This is a software implementation and is slower to calculate than hardware-accelerated checksums such as CRC32.
 */
@InternalApi
public class XxHash64 : HashFunction {
    private val buffer = ByteArray(32)
    private var bufferedSize = 0
    private var totalLen = 0L
    private var v1 = 0L
    private var v2 = 0L
    private var v3 = 0L
    private var v4 = 0L

    override val blockSizeBytes: Int = 32
    override val digestSizeBytes: Int = 8

    init {
        reset()
    }

    override fun update(input: ByteArray, offset: Int, length: Int) {
        var off = offset
        val end = offset + length
        totalLen += length

        if (bufferedSize + length < 32) {
            input.copyInto(buffer, bufferedSize, off, end)
            bufferedSize += length
            return
        }

        if (bufferedSize > 0) {
            val fill = 32 - bufferedSize
            input.copyInto(buffer, bufferedSize, off, off + fill)
            consumeStripe(buffer, 0)
            off += fill
            bufferedSize = 0
        }

        while (end - off >= 32) {
            consumeStripe(input, off)
            off += 32
        }

        if (off < end) {
            input.copyInto(buffer, 0, off, end)
            bufferedSize = end - off
        }
    }

    private fun consumeStripe(input: ByteArray, offset: Int) {
        v1 = round(v1, input.readLongLe(offset))
        v2 = round(v2, input.readLongLe(offset + 8))
        v3 = round(v3, input.readLongLe(offset + 16))
        v4 = round(v4, input.readLongLe(offset + 24))
    }

    /**
     * Digest the current hash, returning it as a [ULong]. The hash is [reset] afterward.
     */
    public fun digestValue(): ULong {
        var h = if (totalLen >= 32) {
            var acc = v1.rotateLeft(1) + v2.rotateLeft(7) + v3.rotateLeft(12) + v4.rotateLeft(18)
            acc = mergeRound(acc, v1)
            acc = mergeRound(acc, v2)
            acc = mergeRound(acc, v3)
            mergeRound(acc, v4)
        } else {
            PRIME64_5
        }
        h += totalLen

        var off = 0
        var len = bufferedSize
        while (len >= 8) {
            h = h xor round(0, buffer.readLongLe(off))
            h = h.rotateLeft(27) * PRIME64_1 + PRIME64_4
            off += 8
            len -= 8
        }
        if (len >= 4) {
            h = h xor (buffer.readIntLeUnsigned(off) * PRIME64_1)
            h = h.rotateLeft(23) * PRIME64_2 + PRIME64_3
            off += 4
            len -= 4
        }
        while (len > 0) {
            h = h xor ((buffer[off].toLong() and 0xff) * PRIME64_5)
            h = h.rotateLeft(11) * PRIME64_1
            off++
            len--
        }

        return xxh64Avalanche(h).toULong().also { reset() }
    }

    override fun digest(): ByteArray = ByteArray(8).also { digestValue().toLong().toBigEndianBytes(it, 0) }

    override fun reset() {
        v1 = PRIME64_1 + PRIME64_2
        v2 = PRIME64_2
        v3 = 0
        v4 = -PRIME64_1
        bufferedSize = 0
        totalLen = 0
    }

    private fun round(acc: Long, input: Long): Long = (acc + input * PRIME64_2).rotateLeft(31) * PRIME64_1

    private fun mergeRound(acc: Long, value: Long): Long = (acc xor round(0, value)) * PRIME64_1 + PRIME64_4
}

/**
 * XXH3 (64-bit variant) checksum. [digest] returns the big-endian (canonical) bytes of the hash.
 *
 * This is a software implementation and is slower to calculate than hardware-accelerated checksums such as CRC32.
 */
@InternalApi
public class XxHash3 : HashFunction {
    private val state = Xxh3State()

    override val blockSizeBytes: Int = Xxh3State.STRIPE_LEN
    override val digestSizeBytes: Int = 8

    override fun update(input: ByteArray, offset: Int, length: Int): Unit = state.update(input, offset, length)

    /**
     * Digest the current hash, returning it as a [ULong]. The hash is [reset] afterward.
     */
    public fun digestValue(): ULong = state.digest64().toULong().also { reset() }

    override fun digest(): ByteArray = ByteArray(8).also { digestValue().toLong().toBigEndianBytes(it, 0) }

    override fun reset(): Unit = state.reset()
}

/**
 * XXH3 (128-bit variant) checksum. [digest] returns the big-endian (canonical) bytes of the hash, high 64 bits
 * first.
 *
 * This is a software implementation and is slower to calculate than hardware-accelerated checksums such as CRC32.
 */
@InternalApi
public class XxHash128 : HashFunction {
    private val state = Xxh3State()

    override val blockSizeBytes: Int = Xxh3State.STRIPE_LEN
    override val digestSizeBytes: Int = 16

    override fun update(input: ByteArray, offset: Int, length: Int): Unit = state.update(input, offset, length)

    override fun digest(): ByteArray {
        val out = ByteArray(16)
        state.digest128 { low, high ->
            high.toBigEndianBytes(out, 0)
            low.toBigEndianBytes(out, 8)
        }
        reset()
        return out
    }

    override fun reset(): Unit = state.reset()
}

private fun xxh64Avalanche(hash: Long): Long {
    var h = hash
    h = h xor (h ushr 33)
    h *= PRIME64_2
    h = h xor (h ushr 29)
    h *= PRIME64_3
    return h xor (h ushr 32)
}

/**
 * Streaming state shared by the 64- and 128-bit XXH3 variants. Both digests consume the state, so callers reset it
 * after digesting.
 */
private class Xxh3State {
    companion object {
        const val STRIPE_LEN = 64
        const val SECRET_SIZE = 192
        const val SECRET_SIZE_MIN = 136
        const val SECRET_CONSUME_RATE = 8
        const val SECRET_LIMIT = SECRET_SIZE - STRIPE_LEN
        const val STRIPES_PER_BLOCK = SECRET_LIMIT / SECRET_CONSUME_RATE
        const val SECRET_LASTACC_START = 7
        const val SECRET_MERGEACCS_START = 11
        const val MIDSIZE_MAX = 240
        const val MIDSIZE_STARTOFFSET = 3
        const val MIDSIZE_LASTOFFSET = 17
        const val BUFFER_SIZE = 256
        const val BUFFER_STRIPES = BUFFER_SIZE / STRIPE_LEN

        val SECRET: ByteArray = intArrayOf(
            0xb8, 0xfe, 0x6c, 0x39, 0x23, 0xa4, 0x4b, 0xbe, 0x7c, 0x01, 0x81, 0x2c, 0xf7, 0x21, 0xad, 0x1c,
            0xde, 0xd4, 0x6d, 0xe9, 0x83, 0x90, 0x97, 0xdb, 0x72, 0x40, 0xa4, 0xa4, 0xb7, 0xb3, 0x67, 0x1f,
            0xcb, 0x79, 0xe6, 0x4e, 0xcc, 0xc0, 0xe5, 0x78, 0x82, 0x5a, 0xd0, 0x7d, 0xcc, 0xff, 0x72, 0x21,
            0xb8, 0x08, 0x46, 0x74, 0xf7, 0x43, 0x24, 0x8e, 0xe0, 0x35, 0x90, 0xe6, 0x81, 0x3a, 0x26, 0x4c,
            0x3c, 0x28, 0x52, 0xbb, 0x91, 0xc3, 0x00, 0xcb, 0x88, 0xd0, 0x65, 0x8b, 0x1b, 0x53, 0x2e, 0xa3,
            0x71, 0x64, 0x48, 0x97, 0xa2, 0x0d, 0xf9, 0x4e, 0x38, 0x19, 0xef, 0x46, 0xa9, 0xde, 0xac, 0xd8,
            0xa8, 0xfa, 0x76, 0x3f, 0xe3, 0x9c, 0x34, 0x3f, 0xf9, 0xdc, 0xbb, 0xc7, 0xc7, 0x0b, 0x4f, 0x1d,
            0x8a, 0x51, 0xe0, 0x4b, 0xcd, 0xb4, 0x59, 0x31, 0xc8, 0x9f, 0x7e, 0xc9, 0xd9, 0x78, 0x73, 0x64,
            0xea, 0xc5, 0xac, 0x83, 0x34, 0xd3, 0xeb, 0xc3, 0xc5, 0x81, 0xa0, 0xff, 0xfa, 0x13, 0x63, 0xeb,
            0x17, 0x0d, 0xdd, 0x51, 0xb7, 0xf0, 0xda, 0x49, 0xd3, 0x16, 0x55, 0x26, 0x29, 0xd4, 0x68, 0x9e,
            0x2b, 0x16, 0xbe, 0x58, 0x7d, 0x47, 0xa1, 0xfc, 0x8f, 0xf8, 0xb8, 0xd1, 0x7a, 0xd0, 0x31, 0xce,
            0x45, 0xcb, 0x3a, 0x8f, 0x95, 0x16, 0x04, 0x28, 0xaf, 0xd7, 0xfb, 0xca, 0xbb, 0x4b, 0x40, 0x7e,
        ).let { bytes -> ByteArray(bytes.size) { bytes[it].toByte() } }
    }

    private val acc = LongArray(8)
    private val buffer = ByteArray(BUFFER_SIZE)
    private val lastStripe = ByteArray(STRIPE_LEN)
    private var bufferedSize = 0
    private var stripesSoFar = 0
    private var totalLen = 0L

    init {
        reset()
    }

    fun reset() {
        acc[0] = PRIME32_3
        acc[1] = PRIME64_1
        acc[2] = PRIME64_2
        acc[3] = PRIME64_3
        acc[4] = PRIME64_4
        acc[5] = PRIME32_2
        acc[6] = PRIME64_5
        acc[7] = PRIME32_1
        bufferedSize = 0
        stripesSoFar = 0
        totalLen = 0
    }

    fun update(input: ByteArray, offset: Int, length: Int) {
        totalLen += length

        if (length <= BUFFER_SIZE - bufferedSize) {
            input.copyInto(buffer, bufferedSize, offset, offset + length)
            bufferedSize += length
            return
        }

        var off = offset
        val end = offset + length

        if (bufferedSize > 0) {
            val loadSize = BUFFER_SIZE - bufferedSize
            input.copyInto(buffer, bufferedSize, off, off + loadSize)
            off += loadSize
            consumeStripes(buffer, 0, BUFFER_STRIPES)
            bufferedSize = 0
        }

        if (end - off > BUFFER_SIZE) {
            val stripes = (end - 1 - off) / STRIPE_LEN
            off = consumeStripes(input, off, stripes)
            // Keep the latest stripe so that the final partial stripe can be completed at digest time
            input.copyInto(buffer, BUFFER_SIZE - STRIPE_LEN, off - STRIPE_LEN, off)
        }

        input.copyInto(buffer, 0, off, end)
        bufferedSize = end - off
    }

    fun digest64(): Long = if (totalLen > MIDSIZE_MAX) {
        digestLong()
        mergeAccs(SECRET_MERGEACCS_START, totalLen * PRIME64_1)
    } else {
        hashShort64(buffer, totalLen.toInt())
    }

    inline fun digest128(block: (low: Long, high: Long) -> Unit) {
        if (totalLen > MIDSIZE_MAX) {
            digestLong()
            val low = mergeAccs(SECRET_MERGEACCS_START, totalLen * PRIME64_1)
            val high = mergeAccs(SECRET_SIZE - STRIPE_LEN - SECRET_MERGEACCS_START, (totalLen * PRIME64_2).inv())
            block(low, high)
        } else {
            hashShort128(buffer, totalLen.toInt(), block)
        }
    }

    // Accumulates the buffered input into [acc]. This consumes the buffered data, so the state must be reset afterward.
    private fun digestLong() {
        val stripe: ByteArray
        val stripeOffset: Int
        if (bufferedSize >= STRIPE_LEN) {
            consumeStripes(buffer, 0, (bufferedSize - 1) / STRIPE_LEN)
            stripe = buffer
            stripeOffset = bufferedSize - STRIPE_LEN
        } else {
            val catchupSize = STRIPE_LEN - bufferedSize
            buffer.copyInto(lastStripe, 0, BUFFER_SIZE - catchupSize, BUFFER_SIZE)
            buffer.copyInto(lastStripe, catchupSize, 0, bufferedSize)
            stripe = lastStripe
            stripeOffset = 0
        }
        accumulate512(stripe, stripeOffset, SECRET_LIMIT - SECRET_LASTACC_START)
    }

    private fun consumeStripes(input: ByteArray, offset: Int, stripes: Int): Int {
        var off = offset
        var remaining = stripes
        var secretOffset = stripesSoFar * SECRET_CONSUME_RATE

        if (remaining >= STRIPES_PER_BLOCK - stripesSoFar) {
            var stripesThisIter = STRIPES_PER_BLOCK - stripesSoFar
            do {
                accumulate(input, off, secretOffset, stripesThisIter)
                scramble()
                off += stripesThisIter * STRIPE_LEN
                remaining -= stripesThisIter
                stripesThisIter = STRIPES_PER_BLOCK
                secretOffset = 0
            } while (remaining >= STRIPES_PER_BLOCK)
            stripesSoFar = 0
        }

        if (remaining > 0) {
            accumulate(input, off, secretOffset, remaining)
            off += remaining * STRIPE_LEN
            stripesSoFar += remaining
        }

        return off
    }

    private fun accumulate(input: ByteArray, offset: Int, secretOffset: Int, stripes: Int) {
        for (n in 0 until stripes) {
            accumulate512(input, offset + n * STRIPE_LEN, secretOffset + n * SECRET_CONSUME_RATE)
        }
    }

    private fun accumulate512(input: ByteArray, offset: Int, secretOffset: Int) {
        for (lane in 0 until 8) {
            val dataVal = input.readLongLe(offset + lane * 8)
            val dataKey = dataVal xor SECRET.readLongLe(secretOffset + lane * 8)
            acc[lane xor 1] += dataVal
            acc[lane] += (dataKey and LOW_32_BITS) * (dataKey ushr 32)
        }
    }

    private fun scramble() {
        for (lane in 0 until 8) {
            var a = acc[lane]
            a = a xor (a ushr 47)
            a = a xor SECRET.readLongLe(SECRET_LIMIT + lane * 8)
            acc[lane] = a * PRIME32_1
        }
    }

    private fun mergeAccs(secretOffset: Int, start: Long): Long {
        var result = start
        for (i in 0 until 4) {
            result += mulFold64(
                acc[2 * i] xor SECRET.readLongLe(secretOffset + 16 * i),
                acc[2 * i + 1] xor SECRET.readLongLe(secretOffset + 16 * i + 8),
            )
        }
        return avalanche(result)
    }
}

private fun avalanche(hash: Long): Long {
    var h = hash xor (hash ushr 37)
    h *= PRIME_MX1
    return h xor (h ushr 32)
}

private fun rrmxmx(hash: Long, len: Int): Long {
    var h = hash xor hash.rotateLeft(49) xor hash.rotateLeft(24)
    h *= PRIME_MX2
    h = h xor ((h ushr 35) + len)
    h *= PRIME_MX2
    return h xor (h ushr 28)
}

/** The high 64 bits of the unsigned 128-bit product of [a] and [b] */
private fun multiplyHighUnsigned(a: Long, b: Long): Long {
    val aLo = a and LOW_32_BITS
    val aHi = a ushr 32
    val bLo = b and LOW_32_BITS
    val bHi = b ushr 32
    val loLo = aLo * bLo
    val hiLo = aHi * bLo
    val loHi = aLo * bHi
    val hiHi = aHi * bHi
    val cross = (loLo ushr 32) + (hiLo and LOW_32_BITS) + loHi
    return (hiLo ushr 32) + (cross ushr 32) + hiHi
}

private fun mulFold64(a: Long, b: Long): Long = (a * b) xor multiplyHighUnsigned(a, b)

private fun mix16B(input: ByteArray, offset: Int, secretOffset: Int): Long = mulFold64(
    input.readLongLe(offset) xor Xxh3State.SECRET.readLongLe(secretOffset),
    input.readLongLe(offset + 8) xor Xxh3State.SECRET.readLongLe(secretOffset + 8),
)

private fun secret64(offset: Int): Long = Xxh3State.SECRET.readLongLe(offset)

private fun secret32(offset: Int): Long = Xxh3State.SECRET.readIntLeUnsigned(offset)

private fun combineShortInput(input: ByteArray, len: Int): Long {
    val c1 = input[0].toLong() and 0xff
    val c2 = input[len shr 1].toLong() and 0xff
    val c3 = input[len - 1].toLong() and 0xff
    return (c1 shl 16) or (c2 shl 24) or c3 or (len.toLong() shl 8)
}

private fun hashShort64(input: ByteArray, len: Int): Long = when {
    len == 0 -> xxh64Avalanche(secret64(56) xor secret64(64))

    len <= 3 -> xxh64Avalanche(combineShortInput(input, len) xor (secret32(0) xor secret32(4)))

    len <= 8 -> {
        val input1 = input.readIntLeUnsigned(0)
        val input2 = input.readIntLeUnsigned(len - 4)
        val bitflip = secret64(8) xor secret64(16)
        rrmxmx((input2 + (input1 shl 32)) xor bitflip, len)
    }

    len <= 16 -> {
        val inputLo = input.readLongLe(0) xor (secret64(24) xor secret64(32))
        val inputHi = input.readLongLe(len - 8) xor (secret64(40) xor secret64(48))
        avalanche(len + inputLo.reverseBytes() + inputHi + mulFold64(inputLo, inputHi))
    }

    len <= 128 -> {
        var acc = len * PRIME64_1
        if (len > 32) {
            if (len > 64) {
                if (len > 96) {
                    acc += mix16B(input, 48, 96)
                    acc += mix16B(input, len - 64, 112)
                }
                acc += mix16B(input, 32, 64)
                acc += mix16B(input, len - 48, 80)
            }
            acc += mix16B(input, 16, 32)
            acc += mix16B(input, len - 32, 48)
        }
        acc += mix16B(input, 0, 0)
        acc += mix16B(input, len - 16, 16)
        avalanche(acc)
    }

    else -> {
        var acc = len * PRIME64_1
        for (i in 0 until 8) acc += mix16B(input, 16 * i, 16 * i)
        var accEnd = mix16B(input, len - 16, Xxh3State.SECRET_SIZE_MIN - Xxh3State.MIDSIZE_LASTOFFSET)
        acc = avalanche(acc)
        for (i in 8 until len / 16) accEnd += mix16B(input, 16 * i, 16 * (i - 8) + Xxh3State.MIDSIZE_STARTOFFSET)
        avalanche(acc + accEnd)
    }
}

private inline fun hashShort128(input: ByteArray, len: Int, block: (low: Long, high: Long) -> Unit) {
    when {
        len == 0 -> block(
            xxh64Avalanche(secret64(64) xor secret64(72)),
            xxh64Avalanche(secret64(80) xor secret64(88)),
        )

        len <= 3 -> {
            val combinedLo = combineShortInput(input, len)
            val combinedHi = (combinedLo.toInt().reverseBytes().rotateLeft(13).toLong()) and LOW_32_BITS
            block(
                xxh64Avalanche(combinedLo xor (secret32(0) xor secret32(4))),
                xxh64Avalanche(combinedHi xor (secret32(8) xor secret32(12))),
            )
        }

        len <= 8 -> {
            val inputLo = input.readIntLeUnsigned(0)
            val inputHi = input.readIntLeUnsigned(len - 4)
            val keyed = (inputLo + (inputHi shl 32)) xor (secret64(16) xor secret64(24))
            val multiplier = PRIME64_1 + (len.toLong() shl 2)
            var low = keyed * multiplier
            var high = multiplyHighUnsigned(keyed, multiplier)

            high += low shl 1
            low = low xor (high ushr 3)
            low = low xor (low ushr 35)
            low *= PRIME_MX2
            low = low xor (low ushr 28)
            block(low, avalanche(high))
        }

        len <= 16 -> {
            val bitflipLo = secret64(32) xor secret64(40)
            val bitflipHi = secret64(48) xor secret64(56)
            val inputLo = input.readLongLe(0)
            var inputHi = input.readLongLe(len - 8)
            val m = inputLo xor inputHi xor bitflipLo
            var mLow = m * PRIME64_1
            var mHigh = multiplyHighUnsigned(m, PRIME64_1)
            mLow += (len - 1).toLong() shl 54
            inputHi = inputHi xor bitflipHi
            mHigh += inputHi + (inputHi and LOW_32_BITS) * (PRIME32_2 - 1)
            mLow = mLow xor mHigh.reverseBytes()

            val hLow = mLow * PRIME64_2
            val hHigh = multiplyHighUnsigned(mLow, PRIME64_2) + mHigh * PRIME64_2
            block(avalanche(hLow), avalanche(hHigh))
        }

        else -> {
            val acc = LongArray(2)
            acc[0] = len * PRIME64_1

            if (len <= 128) {
                if (len > 32) {
                    if (len > 64) {
                        if (len > 96) mix32B(acc, input, 48, len - 64, 96)
                        mix32B(acc, input, 32, len - 48, 64)
                    }
                    mix32B(acc, input, 16, len - 32, 32)
                }
                mix32B(acc, input, 0, len - 16, 0)
            } else {
                for (i in 32 until 160 step 32) mix32B(acc, input, i - 32, i - 16, i - 32)
                acc[0] = avalanche(acc[0])
                acc[1] = avalanche(acc[1])
                var i = 160
                while (i <= len) {
                    mix32B(acc, input, i - 32, i - 16, Xxh3State.MIDSIZE_STARTOFFSET + i - 160)
                    i += 32
                }
                mix32B(
                    acc,
                    input,
                    len - 16,
                    len - 32,
                    Xxh3State.SECRET_SIZE_MIN - Xxh3State.MIDSIZE_LASTOFFSET - 16,
                )
            }

            val low = acc[0] + acc[1]
            val high = acc[0] * PRIME64_1 + acc[1] * PRIME64_4 + len * PRIME64_2
            block(avalanche(low), -avalanche(high))
        }
    }
}

private fun mix32B(acc: LongArray, input: ByteArray, offset1: Int, offset2: Int, secretOffset: Int) {
    acc[0] += mix16B(input, offset1, secretOffset)
    acc[0] = acc[0] xor (input.readLongLe(offset2) + input.readLongLe(offset2 + 8))
    acc[1] += mix16B(input, offset2, secretOffset + 16)
    acc[1] = acc[1] xor (input.readLongLe(offset1) + input.readLongLe(offset1 + 8))
}
