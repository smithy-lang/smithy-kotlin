/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.InternalApi

private const val INITIAL: Long = -1L

/**
 * Compute the CRC64-NVME checksum of the current [ByteArray]
 */
@InternalApi
public fun ByteArray.crc64Nvme(): ULong = Crc64Nvme().apply { update(this@crc64Nvme) }.digestValue()

/**
 * CRC-64/NVME checksum (also known as CRC-64/Rocksoft). Note: [digest] will return the bytes (big endian) of the
 * CRC64 integer value. Access [digestValue] directly to avoid doing the integer conversion yourself.
 *
 * This is a software implementation and is slower to calculate than hardware-accelerated checksums such as CRC32.
 */
@InternalApi
public class Crc64Nvme : HashFunction {
    private var crc: Long = INITIAL

    override val blockSizeBytes: Int = 8
    override val digestSizeBytes: Int = 8

    override fun update(input: ByteArray, offset: Int, length: Int) {
        var localCrc = crc
        var off = offset
        var len = length

        while (len >= 8) {
            localCrc = localCrc xor input.readLongLe(off)
            localCrc = TABLES[7][(localCrc and 0xff).toInt()] xor
                TABLES[6][((localCrc ushr 8) and 0xff).toInt()] xor
                TABLES[5][((localCrc ushr 16) and 0xff).toInt()] xor
                TABLES[4][((localCrc ushr 24) and 0xff).toInt()] xor
                TABLES[3][((localCrc ushr 32) and 0xff).toInt()] xor
                TABLES[2][((localCrc ushr 40) and 0xff).toInt()] xor
                TABLES[1][((localCrc ushr 48) and 0xff).toInt()] xor
                TABLES[0][(localCrc ushr 56).toInt()]
            off += 8
            len -= 8
        }

        while (len > 0) {
            localCrc = (localCrc ushr 8) xor TABLES[0][((localCrc xor input[off].toLong()) and 0xff).toInt()]
            off++
            len--
        }

        crc = localCrc
    }

    /**
     * Digest the current checksum, returning it as a [ULong]. The checksum is [reset] afterward.
     */
    public fun digestValue(): ULong = crc.inv().toULong().also { reset() }

    override fun digest(): ByteArray {
        val x = digestValue()
        return ByteArray(8) { i -> (x shr (56 - 8 * i)).toByte() }
    }

    override fun reset() {
        crc = INITIAL
    }

    private companion object {
        // Reflected form of the CRC-64/NVME polynomial 0xAD93D23594C93659
        val POLY: Long = 0x9a6c9329ac4bc9b5uL.toLong()

        // Slicing-by-8 lookup tables
        val TABLES: Array<LongArray> = Array(8) { LongArray(256) }.also { tables ->
            for (i in 0 until 256) {
                var c = i.toLong()
                repeat(8) { c = if (c and 1L != 0L) (c ushr 1) xor POLY else c ushr 1 }
                tables[0][i] = c
            }
            for (k in 1 until 8) {
                for (i in 0 until 256) {
                    val prev = tables[k - 1][i]
                    tables[k][i] = (prev ushr 8) xor tables[0][(prev and 0xff).toInt()]
                }
            }
        }
    }
}
