/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.auth.awssigning

import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import kotlin.test.Test
import kotlin.test.assertEquals

class AwsSigningConfigTest {
    @Test
    fun testLogRedactedHeadersIsCopied() {
        val headers = mutableSetOf("X-Amz-Security-Token")
        val config = AwsSigningConfig {
            region = "us-east-1"
            service = "demo"
            credentials = Credentials("AKID", "SECRET")
            logRedactedHeaders = headers
        }

        headers.add("Authorization")

        assertEquals(setOf("X-Amz-Security-Token"), config.logRedactedHeaders)
    }
}
