/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.smithy.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.businessmetrics.emitBusinessMetric
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.hashing.HashFunction
import aws.smithy.kotlin.runtime.hashing.resolveChecksumAlgorithmHeaderName
import aws.smithy.kotlin.runtime.hashing.toBusinessMetric
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.toBuilder
import aws.smithy.kotlin.runtime.http.toCompletingBody
import aws.smithy.kotlin.runtime.http.toHashingBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job

/**
 * Configures [HttpRequest] with AWS chunked streaming to calculate checksum during transmission
 * @return [HttpRequest]
 */
internal fun calculateAwsChunkedStreamingChecksum(
    context: ProtocolRequestInterceptorContext<Any, HttpRequest>,
    checksumAlgorithm: HashFunction,
): HttpRequest {
    val request = context.protocolRequest.toBuilder()
    val deferredChecksum = CompletableDeferred<String>(context.executionContext.coroutineContext.job)
    val checksumHeader = checksumAlgorithm.resolveChecksumAlgorithmHeaderName()

    request.body = request.body
        .toHashingBody(checksumAlgorithm, request.body.contentLength)
        .toCompletingBody(deferredChecksum)

    request.headers.append("x-amz-trailer", checksumHeader)
    request.trailingHeaders.append(checksumHeader, deferredChecksum)

    context.executionContext.emitBusinessMetric(checksumAlgorithm.toBusinessMetric())

    return request.build()
}

/**
 * @return The default checksum algorithm name in the execution context, null if default checksums are disabled.
 */
internal val ProtocolRequestInterceptorContext<Any, HttpRequest>.defaultChecksumAlgorithmName: String?
    get() = executionContext.getOrNull(HttpOperationContext.DefaultChecksumAlgorithm)

/**
 * Headers which start with `x-amz-checksum-` but do not carry a checksum
 */
private val NON_CHECKSUM_HEADERS = setOf("x-amz-checksum-type", "x-amz-checksum-mode", "x-amz-checksum-algorithm")

/**
 * Returns true if [name] is the name of a checksum header (e.g., `x-amz-checksum-crc32`). Names are matched by prefix
 * so that checksum headers for algorithms unknown to the SDK are also recognized.
 */
internal fun isChecksumHeader(name: String): Boolean = name.startsWith("x-amz-checksum-", ignoreCase = true) && name.lowercase() !in NON_CHECKSUM_HEADERS
