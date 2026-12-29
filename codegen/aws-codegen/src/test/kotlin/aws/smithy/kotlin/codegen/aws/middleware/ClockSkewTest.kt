/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.codegen.aws.middleware

import aws.smithy.kotlin.codegen.core.KotlinWriter
import aws.smithy.kotlin.codegen.model.expectShape
import aws.smithy.kotlin.codegen.rendering.ServiceClientConfigGenerator
import aws.smithy.kotlin.codegen.rendering.ServiceClientGenerator
import aws.smithy.kotlin.codegen.test.newTestContext
import aws.smithy.kotlin.codegen.test.shouldContainOnlyOnceWithDiff
import aws.smithy.kotlin.codegen.test.toRenderingContext
import aws.smithy.kotlin.codegen.test.toSmithyModel
import software.amazon.smithy.model.shapes.ServiceShape
import kotlin.test.Test

class ClockSkewTest {
    @Test
    fun testClockSkewConfiguration() {
        val model = """
            namespace com.test

            service Example {
                version: "1.0.0",
                operations: [GetFoo]
            }

            operation GetFoo {}
        """.toSmithyModel()

        val serviceShape = model.expectShape<ServiceShape>("com.test#Example")
        val testCtx = model.newTestContext(serviceName = "Example")
        val writer = KotlinWriter("com.test")
        val renderingCtx = testCtx.toRenderingContext(writer, serviceShape)
            .copy(integrations = listOf(ClockSkew()))

        ServiceClientConfigGenerator(serviceShape, detectDefaultProps = false)
            .render(renderingCtx, renderingCtx.writer)

        val contents = writer.toString()
        contents.shouldContainOnlyOnceWithDiff(
            "public val disableClockSkewCorrection: Boolean = builder.disableClockSkewCorrection ?: false",
        )
        contents.shouldContainOnlyOnceWithDiff(
            "public var disableClockSkewCorrection: Boolean? = null",
        )
        contents.shouldContainOnlyOnceWithDiff(
            "internal val sdkManagedClockSkewInterceptor: ClockSkewInterceptor? = builder.sdkManagedClockSkewInterceptor",
        )
        contents.shouldContainOnlyOnceWithDiff(
            "internal var sdkManagedClockSkewInterceptor: ClockSkewInterceptor? = null",
        )
    }

    @Test
    fun testClockSkewInterceptorRegistration() {
        val writer = KotlinWriter("com.test")

        ClockSkew().sectionWriters
            .single { it.sectionId == ServiceClientGenerator.Sections.CompanionObject.FinalizeConfig }
            .emitter
            .write(writer, null)

        writer.toString().shouldContainOnlyOnceWithDiff(
            """
                if (builder.config.disableClockSkewCorrection != true && builder.config.interceptors.none { it is ClockSkewInterceptor }) {
                    val interceptor = ClockSkewInterceptor()
                    builder.config.sdkManagedClockSkewInterceptor = interceptor
                    builder.config.interceptors.add(0, interceptor)
                }
            """.trimIndent(),
        )
    }

    @Test
    fun testWithConfigReplacesOnlyTheSdkManagedInterceptor() {
        val writer = KotlinWriter("com.test")

        ClockSkew().sectionWriters
            .single { it.sectionId == ServiceClientGenerator.Sections.WithConfig.BeforeBuild }
            .emitter
            .write(writer, null)

        writer.toString().shouldContainOnlyOnceWithDiff(
            """
                config.sdkManagedClockSkewInterceptor?.let { interceptor ->
                    configBuilder.interceptors.removeAll { it === interceptor }
                }
                configBuilder.sdkManagedClockSkewInterceptor = null
                if (configBuilder.disableClockSkewCorrection != true && configBuilder.interceptors.none { it is ClockSkewInterceptor }) {
                    val interceptor = ClockSkewInterceptor()
                    configBuilder.sdkManagedClockSkewInterceptor = interceptor
                    configBuilder.interceptors.add(0, interceptor)
                }
            """.trimIndent(),
        )
    }
}
