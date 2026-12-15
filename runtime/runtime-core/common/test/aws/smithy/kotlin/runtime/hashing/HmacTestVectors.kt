/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.text.encoding.encodeToHex
import kotlin.test.assertEquals

/**
 * A known-answer HMAC vector. [algorithm] is `md5`, `sha1` or `sha256`. When [truncated] is set, [expected] is the
 * source's truncated MAC and only that prefix is compared.
 */
internal class HmacTestVector(
    val name: String,
    val algorithm: String,
    val key: ByteArray,
    val message: ByteArray,
    val expected: String,
    val truncated: Boolean = false,
) {
    constructor(name: String, algorithm: String, key: String, message: String, expected: String) :
        this(name, algorithm, key.encodeToByteArray(), message.encodeToByteArray(), expected)

    constructor(name: String, algorithm: String, key: ByteArray, message: String, expected: String, truncated: Boolean = false) :
        this(name, algorithm, key, message.encodeToByteArray(), expected, truncated)
}

/** Checks [mac] against every vector in [HMAC_TEST_VECTORS] */
internal fun assertHmacVectors(mac: (HmacTestVector) -> ByteArray) {
    for (vector in HMAC_TEST_VECTORS) {
        val actual = mac(vector).encodeToHex()
        assertEquals(vector.expected, if (vector.truncated) actual.take(vector.expected.length) else actual, vector.name)
    }
}

private const val PANGRAM = "The quick brown fox jumps over the lazy dog"
private const val RFC2202_LARGE_KEY = "Test Using Larger Than Block-Size Key - Hash Key First"
private const val RFC2202_LARGE_KEY_AND_DATA = "Test Using Larger Than Block-Size Key and Larger Than One Block-Size Data"
private const val RFC4231_LARGE_KEY_AND_DATA = "This is a test using a larger than block-size key and a larger than block-size data. The key " +
    "needs to be hashed before being used by the HMAC algorithm."

private fun bytes(length: Int, values: (Int) -> Int): ByteArray = ByteArray(length) { values(it).toByte() }

/** Shared by the runtime and pure HMAC tests so both are held to the same data */
internal val HMAC_TEST_VECTORS: List<HmacTestVector> = listOf(
    // https://en.wikipedia.org/wiki/HMAC#Examples
    HmacTestVector("pangram HMAC-MD5", "md5", "key", PANGRAM, "80070713463e7749b90c2dc24911e275"),
    HmacTestVector("pangram HMAC-SHA1", "sha1", "key", PANGRAM, "de7c9b85b8b78aa6bc8a7a36f70a90701c9db4d9"),
    HmacTestVector("pangram HMAC-SHA256", "sha256", "key", PANGRAM, "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"),
    HmacTestVector("pangram key HMAC-SHA256", "sha256", PANGRAM.repeat(2), "message", "5597b93a2843078cbb0c920ae41dfe20f1685e10c67e423c11ab91adfc319d12"),

    // https://datatracker.ietf.org/doc/html/rfc4231 test cases 1-7
    HmacTestVector("RFC 4231 case 1", "sha256", bytes(20) { 0x0b }, "Hi There", "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"),
    HmacTestVector("RFC 4231 case 2", "sha256", "Jefe", "what do ya want for nothing?", "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"),
    HmacTestVector("RFC 4231 case 3", "sha256", bytes(20) { 0xaa }, bytes(50) { 0xdd }, "773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe"),
    HmacTestVector("RFC 4231 case 4", "sha256", bytes(25) { it + 1 }, bytes(50) { 0xcd }, "82558a389a443c0ea4cc819899f2083a85f0faa3e578f8077a2e3ff46729665b"),
    HmacTestVector("RFC 4231 case 5", "sha256", bytes(20) { 0x0c }, "Test With Truncation", "a3b6167473100ee06e0c796c2955552b", truncated = true),
    HmacTestVector("RFC 4231 case 6", "sha256", bytes(131) { 0xaa }, RFC2202_LARGE_KEY, "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"),
    HmacTestVector("RFC 4231 case 7", "sha256", bytes(131) { 0xaa }, RFC4231_LARGE_KEY_AND_DATA, "9b09ffa71b942fcb27635fbcd5b0e944bfdc63644f0713938a7f51535c3a35e2"),

    // https://datatracker.ietf.org/doc/html/rfc2202 test cases 1-7 for each hash
    HmacTestVector("RFC 2202 HMAC-MD5 case 1", "md5", bytes(16) { 0x0b }, "Hi There", "9294727a3638bb1c13f48ef8158bfc9d"),
    HmacTestVector("RFC 2202 HMAC-MD5 case 2", "md5", "Jefe", "what do ya want for nothing?", "750c783e6ab0b503eaa86e310a5db738"),
    HmacTestVector("RFC 2202 HMAC-MD5 case 3", "md5", bytes(16) { 0xaa }, bytes(50) { 0xdd }, "56be34521d144c88dbb8c733f0e8b3f6"),
    HmacTestVector("RFC 2202 HMAC-MD5 case 4", "md5", bytes(25) { it + 1 }, bytes(50) { 0xcd }, "697eaf0aca3a3aea3a75164746ffaa79"),
    HmacTestVector("RFC 2202 HMAC-MD5 case 5", "md5", bytes(16) { 0x0c }, "Test With Truncation", "56461ef2342edc00f9bab995690efd4c"),
    HmacTestVector("RFC 2202 HMAC-MD5 case 6", "md5", bytes(80) { 0xaa }, RFC2202_LARGE_KEY, "6b1ab7fe4bd7bf8f0b62e6ce61b9d0cd"),
    HmacTestVector("RFC 2202 HMAC-MD5 case 7", "md5", bytes(80) { 0xaa }, RFC2202_LARGE_KEY_AND_DATA, "6f630fad67cda0ee1fb1f562db3aa53e"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 1", "sha1", bytes(20) { 0x0b }, "Hi There", "b617318655057264e28bc0b6fb378c8ef146be00"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 2", "sha1", "Jefe", "what do ya want for nothing?", "effcdf6ae5eb2fa2d27416d5f184df9c259a7c79"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 3", "sha1", bytes(20) { 0xaa }, bytes(50) { 0xdd }, "125d7342b9ac11cd91a39af48aa17b4f63f175d3"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 4", "sha1", bytes(25) { it + 1 }, bytes(50) { 0xcd }, "4c9007f4026250c6bc8414f9bf50c86c2d7235da"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 5", "sha1", bytes(20) { 0x0c }, "Test With Truncation", "4c1a03424b55e07fe7f27be1d58bb9324a9a5a04"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 6", "sha1", bytes(80) { 0xaa }, RFC2202_LARGE_KEY, "aa4ae5e15272d00e95705637ce8a3b55ed402112"),
    HmacTestVector("RFC 2202 HMAC-SHA1 case 7", "sha1", bytes(80) { 0xaa }, RFC2202_LARGE_KEY_AND_DATA, "e8e99d0f45237d786d6bbaa7965c7808bbff1a91"),

    // Boundary cases the RFCs don't cover: keys at and just past the 64-byte block size (the point where the key
    // starts being hashed first), an empty key and an empty message. Expected values are from Python's hmac module.
    HmacTestVector("HMAC-MD5 64-byte key", "md5", bytes(64) { it }, PANGRAM, "3af3ae9b4276b5694b3c3e2911c7bf0f"),
    HmacTestVector("HMAC-MD5 65-byte key", "md5", bytes(65) { it }, PANGRAM, "49df0426058f82bf4affb6e8a83e0f9a"),
    HmacTestVector("HMAC-MD5 empty key", "md5", ByteArray(0), PANGRAM, "ad262969c53bc16032f160081c4a07a0"),
    HmacTestVector("HMAC-MD5 empty message", "md5", "key", "", "63530468a04e386459855da0063b6596"),
    HmacTestVector("HMAC-SHA1 64-byte key", "sha1", bytes(64) { it }, PANGRAM, "2cdb6f01c6cfaf55a26a1a80d0b0edce808c1333"),
    HmacTestVector("HMAC-SHA1 65-byte key", "sha1", bytes(65) { it }, PANGRAM, "72b2d74c8b4ab3028edcee19e87e98360e43a7b0"),
    HmacTestVector("HMAC-SHA1 empty key", "sha1", ByteArray(0), PANGRAM, "2ba7f707ad5f187c412de3106583c3111d668de8"),
    HmacTestVector("HMAC-SHA1 empty message", "sha1", "key", "", "f42bb0eeb018ebbd4597ae7213711ec60760843f"),
    HmacTestVector("HMAC-SHA256 64-byte key", "sha256", bytes(64) { it }, PANGRAM, "4903b1fc9f41bc1abe3ff7119c4e523b91288b11c03dab1e975816150df38144"),
    HmacTestVector("HMAC-SHA256 65-byte key", "sha256", bytes(65) { it }, PANGRAM, "8e94e45cd66c660f34f8600065afcf80fe2ef70df6c16b95101753a6e1aab94a"),
    HmacTestVector("HMAC-SHA256 empty key", "sha256", ByteArray(0), PANGRAM, "fb011e6154a19b9a4c767373c305275a5a69e8b68b0b4c9200c383dced19a416"),
    HmacTestVector("HMAC-SHA256 empty message", "sha256", "key", "", "5d5d139563c95b5967b9bd9a8c9b233a9dedb45072794cd232dc1b74832607d0"),
)
