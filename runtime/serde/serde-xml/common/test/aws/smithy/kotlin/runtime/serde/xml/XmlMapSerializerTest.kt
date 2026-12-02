/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.serde.xml

import aws.smithy.kotlin.runtime.serde.SdkFieldDescriptor
import aws.smithy.kotlin.runtime.serde.SerialKind
import kotlin.test.Test
import kotlin.test.assertEquals

class XmlMapSerializerTest {

    @Test
    fun testPrimitiveValueIsWrittenAsText() {
        val descriptor = SdkFieldDescriptor(SerialKind.Map, XmlSerialName("m"))
        val serializer = XmlSerializer()
        val map = serializer.beginMap(descriptor)
        map.serializeInt(1)
        map.serializeString("two")
        map.endMap()

        assertEquals("<m><value>1</value><value>two</value></m>", serializer.toByteArray().decodeToString())
    }
}
