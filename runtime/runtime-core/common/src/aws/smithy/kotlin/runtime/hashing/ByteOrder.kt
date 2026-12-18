/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

internal fun ByteArray.readLongLe(offset: Int): Long = (this[offset].toLong() and 0xff) or
    ((this[offset + 1].toLong() and 0xff) shl 8) or
    ((this[offset + 2].toLong() and 0xff) shl 16) or
    ((this[offset + 3].toLong() and 0xff) shl 24) or
    ((this[offset + 4].toLong() and 0xff) shl 32) or
    ((this[offset + 5].toLong() and 0xff) shl 40) or
    ((this[offset + 6].toLong() and 0xff) shl 48) or
    ((this[offset + 7].toLong() and 0xff) shl 56)

internal fun ByteArray.readIntLeUnsigned(offset: Int): Long = (this[offset].toLong() and 0xff) or
    ((this[offset + 1].toLong() and 0xff) shl 8) or
    ((this[offset + 2].toLong() and 0xff) shl 16) or
    ((this[offset + 3].toLong() and 0xff) shl 24)

internal fun Long.toBigEndianBytes(dest: ByteArray, offset: Int) {
    for (i in 0 until 8) {
        dest[offset + i] = (this ushr (56 - 8 * i)).toByte()
    }
}

internal fun Long.reverseBytes(): Long {
    var v = this
    var result = 0L
    repeat(8) {
        result = (result shl 8) or (v and 0xff)
        v = v ushr 8
    }
    return result
}

internal fun Int.reverseBytes(): Int = ((this and 0xff) shl 24) or
    ((this and 0xff00) shl 8) or
    ((this ushr 8) and 0xff00) or
    (this ushr 24)
