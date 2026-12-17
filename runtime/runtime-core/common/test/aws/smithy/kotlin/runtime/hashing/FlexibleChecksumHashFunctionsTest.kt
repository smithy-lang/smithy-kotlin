/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import aws.smithy.kotlin.runtime.text.encoding.encodeToHex
import kotlin.test.Test
import kotlin.test.assertEquals

class FlexibleChecksumHashFunctionsTest {
    private val chunkSizes = listOf(1, 3, 7, 16, 63, 64, 65, 100, 255, 256, 257, 1000, 4096)

    private fun assertVectors(name: String, vectors: List<Pair<Int, String>>, supplier: () -> HashFunction) {
        val fn = supplier()
        for ((length, expected) in vectors) {
            val input = vectorInput(length)

            fn.update(input, 0, input.size)
            assertEquals(expected, fn.digest().encodeToHex(), "$name one-shot, length $length")

            for (chunkSize in chunkSizes) {
                var off = 0
                while (off < input.size) {
                    val n = minOf(chunkSize, input.size - off)
                    fn.update(input, off, n)
                    off += n
                }
                assertEquals(expected, fn.digest().encodeToHex(), "$name chunks of $chunkSize, length $length")
            }
        }
    }

    @Test
    fun testCrc64Nvme() = assertVectors("CRC64NVME", crc64NvmeVectors, ::Crc64Nvme)

    @Test
    fun testSha512() = assertVectors("SHA512", sha512Vectors, ::Sha512)

    @Test
    fun testSha512Software() = assertVectors("SHA512 (software)", sha512Vectors, ::Sha512Software)

    @Test
    fun testXxHash64() = assertVectors("XXHASH64", xxHash64Vectors, ::XxHash64)

    @Test
    fun testXxHash3() = assertVectors("XXHASH3", xxHash3Vectors, ::XxHash3)

    @Test
    fun testXxHash128() = assertVectors("XXHASH128", xxHash128Vectors, ::XxHash128)

    @Test
    fun testCrc64NvmeCheckValue() {
        assertEquals(0xAE8B14860A799888uL, "123456789".encodeToByteArray().crc64Nvme())
    }

    @Test
    fun testOffsetAndLengthAreHonored() {
        val input = vectorInput(1000)
        val padded = ByteArray(1010).also { input.copyInto(it, 5) }
        for (supplier in listOf(::Crc64Nvme, ::Sha512, ::XxHash64, ::XxHash3, ::XxHash128)) {
            val expected = supplier().apply { update(input, 0, input.size) }.digest().encodeToHex()
            val actual = supplier().apply { update(padded, 5, input.size) }.digest().encodeToHex()
            assertEquals(expected, actual)
        }
    }

    @Test
    fun testResetDiscardsState() {
        for (supplier in listOf(::Crc64Nvme, ::Sha512, ::XxHash64, ::XxHash3, ::XxHash128)) {
            val expected = supplier().digest().encodeToHex()
            val fn = supplier()
            val junk = vectorInput(500)
            fn.update(junk, 0, junk.size)
            fn.reset()
            assertEquals(expected, fn.digest().encodeToHex())
        }
    }

    // Values from the flexible checksums SEP's test cases
    @Test
    fun testSepHelloWorldValues() {
        val input = "Hello world".encodeToByteArray()
        assertEquals("OOJZ0D8xKts=", input.hash(Crc64Nvme()).encodeBase64String())
        assertEquals(
            "t/eDuu2Cl/DbkXRiGE/08I5pwtXl95qUJgD5cl9Yzh8pwYE5v4CwbA//K900c4RS7PQMSIwip+PYDN9vnBwNRw==",
            input.hash(Sha512()).encodeBase64String(),
        )
        assertEquals("xQCwyRKzdtg=", input.hash(XxHash64()).encodeBase64String())
        assertEquals("tqy52Eo4/3Q=", input.hash(XxHash3()).encodeBase64String())
        assertEquals("c1H4mBL5c4K5HQWzHgTdfw==", input.hash(XxHash128()).encodeBase64String())
    }

    @Test
    fun testAlgorithmNamesResolve() {
        mapOf(
            "CRC64NVME" to "x-amz-checksum-crc64nvme",
            "SHA512" to "x-amz-checksum-sha512",
            "XXHASH64" to "x-amz-checksum-xxhash64",
            "XXHASH3" to "x-amz-checksum-xxhash3",
            "XXHASH128" to "x-amz-checksum-xxhash128",
        ).forEach { (name, header) ->
            val fn = name.toHashFunctionOrThrow()
            assertEquals(true, fn.isSupportedForFlexibleChecksums, name)
            assertEquals(header, fn.resolveChecksumAlgorithmHeaderName(), name)
        }
    }
}
