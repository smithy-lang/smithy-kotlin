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
import aws.smithy.kotlin.codegen.rendering.ServiceClientGenerator
import aws.smithy.kotlin.codegen.rendering.util.ConfigProperty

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
    }

    override val order: Byte = -50

    override fun additionalServiceConfigProps(ctx: CodegenContext): List<ConfigProperty> = listOf(DisableClockSkewCorrectionProp)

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
        writer.withBlock("if (builder.config.#L != true) {", "}", DisableClockSkewCorrectionProp.propertyName) {
            write("builder.config.interceptors.add(0, #T())", interceptorSymbol)
        }
    }

    private val withConfigSectionWriter = AppendingSectionWriter { writer ->
        val interceptorSymbol = RuntimeTypes.AwsProtocolCore.ClockSkewInterceptor
        writer.withBlock("if (!config.#L) {", "}", DisableClockSkewCorrectionProp.propertyName) {
            write("configBuilder.interceptors.remove(config.interceptors.first())")
        }
        writer.withBlock("if (configBuilder.#L != true) {", "}", DisableClockSkewCorrectionProp.propertyName) {
            write("configBuilder.interceptors.add(0, #T())", interceptorSymbol)
        }
    }
}
