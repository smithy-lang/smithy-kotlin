/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.codegen.aws.middleware

import aws.smithy.kotlin.codegen.core.CodegenContext
import aws.smithy.kotlin.codegen.core.RuntimeTypes
import aws.smithy.kotlin.codegen.core.withBlock
import aws.smithy.kotlin.codegen.integration.AppendingSectionWriter
import aws.smithy.kotlin.codegen.integration.KotlinIntegration
import aws.smithy.kotlin.codegen.integration.SectionWriterBinding
import aws.smithy.kotlin.codegen.lang.KotlinTypes
import aws.smithy.kotlin.codegen.model.asNullable
import aws.smithy.kotlin.codegen.rendering.ServiceClientGenerator
import aws.smithy.kotlin.codegen.rendering.util.ConfigProperty
import aws.smithy.kotlin.codegen.rendering.util.ConfigPropertyType

/**
 * Adds a section writer which applies an interceptor that detects and corrects clock skew
 */
class ClockSkew : KotlinIntegration {
    private companion object {
        val DisableClockSkewCorrectionProp: ConfigProperty = ConfigProperty {
            name = "disableClockSkewCorrection"
            useSymbolWithNullableBuilder(KotlinTypes.Boolean, "false")
            documentation = """
                Whether automatic clock skew correction is disabled.

                Clock skew correction is enabled by default.
            """.trimIndent()
        }

        val SdkManagedClockSkewInterceptorProp: ConfigProperty = ConfigProperty {
            name = "sdkManagedClockSkewInterceptor"
            symbol = RuntimeTypes.AwsProtocolCore.ClockSkewInterceptor.asNullable()
            propertyType = ConfigPropertyType.Custom(
                render = { prop, writer ->
                    writer.write("internal val #1L: #2P = builder.#1L", prop.propertyName, prop.symbol)
                },
                renderBuilder = { prop, writer ->
                    writer.write("internal var #1L: #2P = null", prop.propertyName, prop.builderSymbol)
                },
            )
        }
    }

    override val order: Byte = -50

    override fun additionalServiceConfigProps(ctx: CodegenContext): List<ConfigProperty> = listOf(
        DisableClockSkewCorrectionProp,
        SdkManagedClockSkewInterceptorProp,
    )

    override val sectionWriters: List<SectionWriterBinding>
        get() = listOf(
            SectionWriterBinding(
                ServiceClientGenerator.Sections.CompanionObject.FinalizeConfig,
                clockSkewSectionWriter,
            ),
            SectionWriterBinding(
                ServiceClientGenerator.Sections.WithConfig.BeforeBuild,
                withConfigSectionWriter,
            ),
        )

    private val clockSkewSectionWriter = AppendingSectionWriter { writer ->
        val interceptorSymbol = RuntimeTypes.AwsProtocolCore.ClockSkewInterceptor
        writer.withBlock(
            "if (builder.config.#L != true && builder.config.interceptors.none { it is #T }) {",
            "}",
            DisableClockSkewCorrectionProp.propertyName,
            interceptorSymbol,
        ) {
            write("val interceptor = #T()", interceptorSymbol)
            write("builder.config.#L = interceptor", SdkManagedClockSkewInterceptorProp.propertyName)
            write("builder.config.interceptors.add(0, interceptor)")
        }
    }

    private val withConfigSectionWriter = AppendingSectionWriter { writer ->
        val interceptorSymbol = RuntimeTypes.AwsProtocolCore.ClockSkewInterceptor
        writer.withBlock("config.#L?.let { interceptor ->", "}", SdkManagedClockSkewInterceptorProp.propertyName) {
            write("configBuilder.interceptors.removeAll { it === interceptor }")
        }
        writer.write("configBuilder.#L = null", SdkManagedClockSkewInterceptorProp.propertyName)
        writer.withBlock(
            "if (configBuilder.#L != true && configBuilder.interceptors.none { it is #T }) {",
            "}",
            DisableClockSkewCorrectionProp.propertyName,
            interceptorSymbol,
        ) {
            write("val interceptor = #T()", interceptorSymbol)
            write("configBuilder.#L = interceptor", SdkManagedClockSkewInterceptorProp.propertyName)
            write("configBuilder.interceptors.add(0, interceptor)")
        }
    }
}
