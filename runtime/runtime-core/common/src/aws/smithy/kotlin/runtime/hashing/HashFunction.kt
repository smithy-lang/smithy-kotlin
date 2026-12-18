/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.businessmetrics.BusinessMetric
import aws.smithy.kotlin.runtime.businessmetrics.SmithyBusinessMetric

/**
 * A cryptographic hash function (algorithm)
 */
@InternalApi
public interface HashFunction {
    /**
     * The size of the hashing block in bytes.
     */
    public val blockSizeBytes: Int

    /**
     * The size of the digest output in bytes.
     */
    public val digestSizeBytes: Int

    /**
     * Update the running hash with [input] bytes. This can be called multiple times.
     */
    public fun update(input: ByteArray, offset: Int = 0, length: Int = input.size - offset)

    /**
     * Finalize the hash computation and return the digest bytes. The hash function will be [reset] after the call is
     * made.
     */
    public fun digest(): ByteArray

    /**
     * Resets the digest to its initial state discarding any accumulated digest state.
     */
    public fun reset()
}

internal fun hash(fn: HashFunction, input: ByteArray): ByteArray = fn.apply { update(input) }.digest()

/**
 * Compute a hash of the current [ByteArray]
 */
@InternalApi
public fun ByteArray.hash(fn: HashFunction): ByteArray = hash(fn, this)

/**
 * A function that returns a new instance of a [HashFunction].
 */
@InternalApi
public typealias HashSupplier = () -> HashFunction

/**
 * Compute a hash of the current [ByteArray]
 */
@InternalApi
public fun ByteArray.hash(hashSupplier: HashSupplier): ByteArray = hash(hashSupplier(), this)

/**
 * Return the [HashFunction] which is represented by this string, or null if none match.
 */
@InternalApi
public fun String.toHashFunction(): HashFunction? = when (this.lowercase()) {
    "crc32" -> Crc32()
    "crc32c" -> Crc32c()
    "crc64nvme" -> Crc64Nvme()
    "sha1" -> Sha1()
    "sha256" -> Sha256()
    "sha512" -> Sha512()
    "xxhash64" -> XxHash64()
    "xxhash3" -> XxHash3()
    "xxhash128" -> XxHash128()
    "md5" -> Md5()
    else -> null
}

/**
 * @return The [HashFunction] which is represented by this string, or an exception if none match.
 */
@InternalApi
public fun String.toHashFunctionOrThrow(): HashFunction = toHashFunction() ?: throw ClientException("Checksum algorithm is not supported: $this")

/**
 * @return If the [HashFunction] is supported by flexible checksums
 */
@InternalApi
public val HashFunction.isSupportedForFlexibleChecksums: Boolean
    get() = when (this) {
        is Crc32, is Crc32c, is Crc64Nvme, is Sha1, is Sha256, is Sha512, is XxHash64, is XxHash3, is XxHash128 -> true
        else -> false
    }

/**
 * @return The checksum algorithm header used depending on the checksum algorithm name
 */
@InternalApi
public fun String.resolveChecksumAlgorithmHeaderName(): String = this.toHashFunctionOrThrow().resolveChecksumAlgorithmHeaderName()

/**
 * @return The checksum algorithm header used depending on the checksum algorithm
 */
@InternalApi
public fun HashFunction.resolveChecksumAlgorithmHeaderName(): String {
    val prefix = "x-amz-checksum-"
    return when (this) {
        is Crc32 -> prefix + "crc32"
        is Crc32c -> prefix + "crc32c"
        is Crc64Nvme -> prefix + "crc64nvme"
        is Sha1 -> prefix + "sha1"
        is Sha256 -> prefix + "sha256"
        is Sha512 -> prefix + "sha512"
        is XxHash64 -> prefix + "xxhash64"
        is XxHash3 -> prefix + "xxhash3"
        is XxHash128 -> prefix + "xxhash128"
        is Md5 -> "Content-MD5"
        else -> throw ClientException("Checksum algorithm is not supported: ${this::class.simpleName}")
    }
}

/**
 * Maps supported hash functions to business metrics.
 */
@InternalApi
public fun HashFunction.toBusinessMetric(): BusinessMetric = when (this) {
    is Crc32 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_CRC32
    is Crc32c -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_CRC32C
    is Crc64Nvme -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_CRC64
    is Sha1 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_SHA1
    is Sha256 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_SHA256
    is Sha512 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_SHA512
    is XxHash64 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_XXHASH64
    is XxHash3 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_XXHASH3
    is XxHash128 -> SmithyBusinessMetric.FLEXIBLE_CHECKSUMS_REQ_XXHASH128
    else -> throw IllegalStateException("Checksum was calculated using an unsupported hash function: ${this::class.simpleName}")
}
