/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.auth.awscredentials

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * Records the credentials a target service rejected, identified by access key ID.
 *
 * Its own type because it is the one piece of cache state deliberately maintained *outside* the refresh lock: a
 * rejection arriving while a refresh is in flight must not be dropped, and must not wait for that refresh. Behind
 * named methods that rule is reviewable; as a bare atomic and a comment in the middle of the resolve path it was not.
 *
 * Every rejection is kept until a refresh installs credentials that none of them names: recording one never replaces
 * another, so concurrent rejections of different credentials are all honored. Reading a rejection does not clear it,
 * so every caller that reads the cache in the meantime sees the mandatory state and waits for the refresh instead of
 * being handed the rejected credentials. A rejection of credentials that have already been replaced is not recorded
 * (see [ResilientCachingCredentialsProvider.invalidate]): it would make a later refresh that legitimately returns them
 * count as failed.
 */
internal class InvalidationSignal {
    private val rejectedAccessKeyIds = atomic(emptySet<String>())

    /** Records a rejection: one atomic addition, without waiting for the refresh lock. */
    fun record(rejected: Credentials) {
        rejectedAccessKeyIds.update { it + rejected.accessKeyId }
    }

    /** Whether a recorded rejection names [credentials]. Does not clear it. */
    fun isRejected(credentials: Credentials): Boolean = credentials.accessKeyId in rejectedAccessKeyIds.value

    fun clear() {
        rejectedAccessKeyIds.value = emptySet()
    }
}
