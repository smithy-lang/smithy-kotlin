/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing

import aws.smithy.kotlin.runtime.hashing.pure.pureEcdsaSecp256r1

/**
 * ECDSA on the SECP256R1 curve.
 */
public actual fun ecdsaSecp256r1(key: ByteArray, message: ByteArray): ByteArray = pureEcdsaSecp256r1(key, message)
