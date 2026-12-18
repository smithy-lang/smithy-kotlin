/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.hashing.pure.pureEcdsaSecp256r1

/**
 * ECDSA on the SECP256R1 curve returning ASN.1 DER format, using the pure-Kotlin implementation. [message] is hashed
 * with SHA-256, and `s` is not normalized to the low half. Nonces are derived deterministically per RFC 6979, so
 * signing the same message with the same key gives the same signature.
 *
 * [key] is read as an unsigned big-endian integer; leading zero bytes are ignored.
 * @throws IllegalArgumentException if [key] is 0, at least the curve order, or wider than 256 bits
 */
public actual fun ecdsaSecp256r1(key: ByteArray, message: ByteArray): ByteArray = pureEcdsaSecp256r1(key, message)
