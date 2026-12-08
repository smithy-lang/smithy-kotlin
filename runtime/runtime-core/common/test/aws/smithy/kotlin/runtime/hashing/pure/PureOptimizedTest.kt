/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import aws.smithy.kotlin.runtime.hashing.assertHmacVectors
import aws.smithy.kotlin.runtime.hashing.hmac
import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

// Sizes straddle the 56-byte padding boundary and the 64-byte block boundary
private val sizes = listOf(0, 1, 55, 56, 57, 63, 64, 65, 127, 128, 1000, 100_003)

private val blockHashes = listOf("md5", "sha1", "sha256")

class PureCrc32cKnownVectorsTest {
    @Test
    fun testDigestValues() {
        assertEquals(224353407U, PureCrc32c().apply { update("foobar".encodeToByteArray()) }.digestValue())
        // CRC-32C/ISCSI check value
        assertEquals(0xe3069283U, PureCrc32c().apply { update("123456789".encodeToByteArray()) }.digestValue())
    }

    @Test
    fun testDigests() {
        val vectors = listOf(
            byteArrayOf(0) to "Un1TUQ==",
            ByteArray(1024) { 0 } to "7q7efA==",
            ByteArray(1024) { -1 } to "R+XN5A==",
        )
        for ((input, expected) in vectors) {
            assertEquals(expected, PureCrc32c().apply { update(input) }.digest().encodeBase64String())
        }
    }
}

@OptIn(ExperimentalStdlibApi::class)
class PureHmacTest {
    @Test
    fun testKnownVectors() {
        // Same vectors as the runtime HmacTest, run through PureHmac instead of runtime-core's hmac
        assertHmacVectors { pureHmacFor(it.algorithm, it.key).mac(it.message) }
    }

    @Test
    fun testMatchesRuntime() {
        val random = Random(5)
        for (algorithm in blockHashes) {
            for (keySize in listOf(0, 1, 32, 63, 64, 65, 131)) {
                val key = random.nextBytes(keySize)
                val pure = pureHmacFor(algorithm, key)
                for (size in sizes) {
                    val message = random.nextBytes(size)
                    assertContentEquals(
                        hmac(key, message, hashFunction(RUNTIME, algorithm)),
                        pure.mac(message),
                        "$algorithm, keySize=$keySize, size=$size",
                    )
                }
            }
        }
    }

    @Test
    fun testRepeatedAndInterleavedCalls() {
        val random = Random(6)
        for (algorithm in blockHashes) {
            val keyA = random.nextBytes(32)
            val keyB = random.nextBytes(100)
            val messages = sizes.map { random.nextBytes(it) }
            val a = pureHmacFor(algorithm, keyA)
            val b = pureHmacFor(algorithm, keyB)
            repeat(2) { round ->
                for (message in messages) {
                    val expectedA = hmac(keyA, message, hashFunction(RUNTIME, algorithm))
                    val expectedB = hmac(keyB, message, hashFunction(RUNTIME, algorithm))
                    // Same instance twice in a row, then interleaved with a second instance
                    assertContentEquals(expectedA, a.mac(message), "$algorithm A, round=$round, size=${message.size}")
                    assertContentEquals(expectedA, a.mac(message), "$algorithm A again, size=${message.size}")
                    assertContentEquals(expectedB, b.mac(message), "$algorithm B, size=${message.size}")
                    assertContentEquals(expectedA, a.mac(message), "$algorithm A after B, size=${message.size}")
                }
            }
        }
    }
}

class MerkleDamgardHashCopyTest {
    @Test
    fun testCopyAndRestoreAreIndependent() {
        val random = Random(7)
        for (algorithm in blockHashes) {
            for (prefixSize in listOf(0, 1, 63, 64, 65, 130)) {
                val prefix = random.nextBytes(prefixSize)
                val suffixA = random.nextBytes(random.nextInt(0, 200))
                val suffixB = random.nextBytes(random.nextInt(0, 200))
                fun expected(suffix: ByteArray) = hashFunction(RUNTIME, algorithm).apply {
                    update(prefix)
                    update(suffix)
                }.digest()
                val label = "$algorithm, prefix=$prefixSize"

                val original = pureMerkleDamgardHashSupplier(algorithm)().apply { update(prefix) }
                val copy = original.copy()
                val restored = pureMerkleDamgardHashSupplier(algorithm)().apply {
                    update(random.nextBytes(77)) // state that restoreFrom must fully overwrite
                    restoreFrom(original)
                }

                // Continue each with different data; none may observe another's updates
                original.update(suffixA)
                copy.update(suffixB)
                restored.update(suffixA)
                assertContentEquals(expected(suffixA), original.digest(), "$label, original")
                assertContentEquals(expected(suffixB), copy.digest(), "$label, copy")
                assertContentEquals(expected(suffixA), restored.digest(), "$label, restored")
            }
        }
    }
}

@OptIn(ExperimentalStdlibApi::class)
class PureHmacFactoryTest {
    @Test
    fun testPublicFactoriesMatchRuntime() {
        val key = ByteArray(40) { it.toByte() }
        val message = ByteArray(300) { (it * 7).toByte() }
        val factories = listOf("md5" to ::pureHmacMd5, "sha1" to ::pureHmacSha1, "sha256" to ::pureHmacSha256)
        for ((algorithm, factory) in factories) {
            assertContentEquals(hmac(key, message, hashFunction(RUNTIME, algorithm)), factory(key)(message), algorithm)
        }
    }

    @Test
    fun testHashArgumentIsNeitherUsedNorKept() {
        // Two HMACs from one pre-fed hash, which the caller then keeps using: no MAC may change, and the hash itself
        // must be left as the caller had it
        val keyA = ByteArray(20) { 0x0b }
        val keyB = "Jefe".encodeToByteArray()
        val prefed = ByteArray(77) { 1 }
        val shared = PureSha256().apply { update(prefed) }
        val macA = PureHmac(keyA, shared)
        val macB = PureHmac(keyB, shared)
        shared.update(ByteArray(500) { 2 })

        val expectedA = "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7" // RFC 4231 case 1
        val expectedB = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843" // RFC 4231 case 2
        assertEquals(expectedA, macA.mac("Hi There".encodeToByteArray()).toHexString())
        assertEquals(expectedB, macB.mac("what do ya want for nothing?".encodeToByteArray()).toHexString())
        assertEquals(expectedA, macA.mac("Hi There".encodeToByteArray()).toHexString())

        val expectedShared = hashFunction(RUNTIME, "sha256").apply {
            update(prefed)
            update(ByteArray(500) { 2 })
        }.digest()
        assertContentEquals(expectedShared, shared.digest())
    }

    @Test
    fun testMacOfPrefix() {
        val hmac = pureHmacFor("sha256", ByteArray(32) { 7 })
        val message = ByteArray(100) { it.toByte() }
        assertContentEquals(hmac.mac(message.copyOf(33)), hmac.mac(message, 33))
    }
}

class MerkleDamgardHashScratchTest {
    @Test
    fun testResetAndWipeScratchClearTheSchedule() {
        for (algorithm in blockHashes) {
            val hash = pureMerkleDamgardHashSupplier(algorithm)()
            hash.update(ByteArray(128) { (it + 1).toByte() })
            if (hash.scratch.isEmpty()) continue // this platform's block function keeps the words in locals
            assertTrue(hash.scratch.any { it != 0 }, "$algorithm: the test needs a schedule to clear")
            hash.wipeScratch()
            assertTrue(hash.scratch.all { it == 0 }, "$algorithm: wipeScratch")

            hash.update(ByteArray(64) { 3 })
            hash.reset()
            assertTrue(hash.scratch.all { it == 0 }, "$algorithm: reset")
        }
    }

    @Test
    fun testWipeScratchKeepsTheHashState() {
        for (algorithm in blockHashes) {
            val prefix = ByteArray(100) { it.toByte() }
            val hash = pureMerkleDamgardHashSupplier(algorithm)().apply { update(prefix) }
            hash.wipeScratch()
            assertContentEquals(hashFunction(RUNTIME, algorithm).apply { update(prefix) }.digest(), hash.digest(), algorithm)
        }
    }
}

class MerkleDamgardHashRestoreTest {
    @Test
    fun testRestoreFromOtherTypeLeavesStateUntouched() {
        val prefix = ByteArray(70) { it.toByte() }
        val suffix = ByteArray(30) { (it + 3).toByte() }
        val sha = PureSha256().apply { update(prefix) }
        val md5 = PureMd5().apply { update(ByteArray(13)) }
        assertFails { sha.restoreFrom(md5) }
        sha.update(suffix)
        val expected = hashFunction(RUNTIME, "sha256").apply {
            update(prefix)
            update(suffix)
        }.digest()
        assertContentEquals(expected, sha.digest())
    }
}
