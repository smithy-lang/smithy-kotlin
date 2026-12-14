/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.auth.awscredentials

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.ErrorMetadata
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.collections.attributesOf
import aws.smithy.kotlin.runtime.collections.emptyAttributes
import aws.smithy.kotlin.runtime.telemetry.TelemetryProviderContext
import aws.smithy.kotlin.runtime.telemetry.logging.LogLevel
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.ManualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ResilientCachingCredentialsProviderTest {
    private val epoch = Instant.fromIso8601("2020-10-16T03:56:00Z")

    private val stable = CredentialsRefreshBehavior.RefreshableWithStaticStability

    private fun cache(
        source: CredentialsProvider,
        clock: ManualClock,
        defaultLifetime: Duration = 15.minutes,
        configuredAdvisoryWindow: Duration? = null,
        mandatoryRefreshWindow: Duration = 1.minutes,
        jitter: RefreshJitter = TestJitter(),
    ) = ResilientCachingCredentialsProvider(
        source = source,
        defaultLifetime = defaultLifetime,
        configuredAdvisoryWindow = configuredAdvisoryWindow,
        mandatoryRefreshWindow = mandatoryRefreshWindow,
        clock = clock,
        jitter = jitter,
    )

    /** [actual] is [original] with its expiration moved to [expiredAt], as after a rejection by a target service. */
    private fun assertExpiredCopy(original: Credentials, actual: Credentials, expiredAt: Instant, message: String? = null) {
        assertEquals(original.accessKeyId, actual.accessKeyId, message)
        assertEquals(expiredAt, actual.expiration, message)
    }

    // --- cached credential behavior ---

    @Test
    fun testFirstResolveCallsTheSource() = runTest {
        val clock = ManualClock(epoch)
        val creds = testCredentials(expiration = epoch + 2.hours, behavior = stable)
        val source = TestCredentialsProvider(listOf(Result.success(creds)))

        assertSame(creds, cache(source, clock).resolve())
        assertEquals(1, source.callCount)
    }

    @Test
    fun testCachedWithinTheAdvisoryWindow() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials(expiration = epoch + 2.hours, behavior = stable))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(30.minutes) // 2h lifetime -> 60m advisory window, so advisory is at +60m
        provider.resolve()
        provider.resolve()

        assertEquals(1, source.callCount)
    }

    @Test
    fun testRefreshedAtTheAdvisoryDeadline() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock)

        assertEquals("AKID1", provider.resolve().accessKeyId)
        clock.advance(1.hours) // exactly at advisoryAt
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(2, source.callCount)
    }

    @Test
    fun testUndatedCredentialsAreReReadAtTheDefaultLifetime() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1")), Result.success(testCredentials("AKID2"))),
        )
        val provider = cache(source, clock, defaultLifetime = 15.minutes)

        assertEquals("AKID1", provider.resolve().accessKeyId)
        clock.advance(14.minutes)
        assertEquals("AKID1", provider.resolve().accessKeyId)
        clock.advance(1.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testUndatedCredentialsAreNeverFailedAgainstADeadline() = runTest {
        val clock = ManualClock(epoch)
        val cached = testCredentials("AKID1", behavior = stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(cached)) + List(20) { Result.failure(ClientException("network down")) },
        )
        val provider = cache(source, clock)

        provider.resolve()
        // far past now + defaultLifetime, every refresh failing: the value is still served
        repeat(5) {
            clock.advance(1.hours)
            assertSame(cached, provider.resolve(), "an undated value has no deadline to fail against")
        }
    }

    @Test
    fun testUndatedCredentialsAreReplacedOnceARefreshSucceeds() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                // With static stability: a failed refresh of undated credentials keeps them, with the backoff.
                Result.success(testCredentials("AKID1", null, stable)),
                Result.failure(ClientException("network down")),
                Result.success(testCredentials("AKID2", null, stable)),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(15.minutes)
        assertEquals("AKID1", provider.resolve().accessKeyId, "failed refresh keeps the value")
        clock.advance(5.minutes) // the 5m backoff lapses
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    // --- static stability ---

    @Test
    fun testStaticStabilityServesExpiredCredentials() = runTest {
        val clock = ManualClock(epoch)
        val cached = testCredentials("AKID1", epoch + 30.minutes, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(cached), Result.failure(ClientException("IMDS unavailable"))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours) // past expiry
        assertSame(cached, provider.resolve(), "in scope: keep signing with what we have")
    }

    @Test
    fun testCachingOnlyThrowsOnceExpired() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 30.minutes)), // declares nothing -> CachingOnly
                Result.failure(ClientException("source unavailable")),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours)
        val ex = assertFailsWith<CredentialsProviderException> { provider.resolve() }
        assertTrue(ex.message!!.contains("expired"))
    }

    @Test
    fun testCachingOnlyAsksTheSourceAgainOnceExpiredInsteadOfBackingOff() = runTest {
        // Without static stability there is nothing to serve once the credentials expire, so a backoff would only fail
        // every call for its whole length without asking a source that may already have recovered.
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 30.minutes)), // declares nothing -> CachingOnly
                Result.failure(ClientException("source unavailable")),
                Result.success(testCredentials("AKID2", epoch + 2.hours)),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours)
        assertFailsWith<CredentialsProviderException> { provider.resolve() }
        clock.advance(1.minutes)

        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(3, source.callCount)
    }

    @Test
    fun testCachingOnlyServesUnexpiredCredentialsAfterAFailedRefresh() = runTest {
        val clock = ManualClock(epoch)
        val cached = testCredentials("AKID1", epoch + 2.hours)
        val source = TestCredentialsProvider(
            listOf(Result.success(cached), Result.failure(ClientException("source unavailable"))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours) // advisory, still valid
        assertSame(cached, provider.resolve(), "plain caching still applies")
    }

    @Test
    fun testStaticStabilityDiffersWithinOneCacheInstance() = runTest {
        // the design's central claim: same cache, same call, different outcome, decided by the declaration
        val clock = ManualClock(epoch)

        val stableSource = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 30.minutes, stable)),
                Result.failure(ClientException("unavailable")),
            ),
        )
        val plainSource = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 30.minutes)),
                Result.failure(ClientException("unavailable")),
            ),
        )

        val stableCache = cache(stableSource, clock)
        val plainCache = cache(plainSource, clock)
        stableCache.resolve()
        plainCache.resolve()

        clock.advance(1.hours)
        assertEquals("AKID1", stableCache.resolve().accessKeyId)
        assertFailsWith<CredentialsProviderException> { plainCache.resolve() }
    }

    @Test
    fun testAlreadyExpiredResponseIsTreatedAsAFailedRefresh() = runTest {
        val clock = ManualClock(epoch)
        val cached = testCredentials("AKID1", epoch + 30.minutes, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(cached),
                Result.success(testCredentials("AKID2", epoch + 20.minutes, stable)), // already in the past by then
                Result.success(testCredentials("AKID3", epoch + 10.hours, stable)),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(30.minutes)
        assertSame(cached, provider.resolve(), "the expired response is rejected and the previous entry retained")
        assertEquals(2, source.callCount)

        // and the backoff was installed, so the third scripted value is not fetched until it lapses
        assertSame(cached, provider.resolve())
        assertEquals(2, source.callCount)
        clock.advance(5.minutes)
        assertEquals("AKID3", provider.resolve().accessKeyId)
    }

    @Test
    fun testExpiredResponseOnAColdCacheIsCachedAndRefreshedNext() = runTest {
        // Nothing cached, so the expired response is the only entry there is: it is cached and returned, with no backoff.
        val clock = ManualClock(epoch)
        val expired = testCredentials("AKID1", epoch - 1.minutes, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(expired), Result.success(testCredentials("AKID2", epoch + 1.hours, stable))),
        )
        val jitter = TestJitter()
        val provider = cache(source, clock, jitter = jitter)

        assertSame(expired, provider.resolve(), "the expired response is returned, not refused")
        assertSame(expired, provider.cachedEntry?.credentials, "and cached")
        assertEquals(null, provider.cachedEntry?.nextRefreshAllowedAt, "no backoff is installed")

        // It is past its mandatory deadline, so the next resolution refreshes.
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(2, source.callCount)
        assertTrue(jitter.remainingLifetimes.isEmpty(), "no backoff was computed")
    }

    @Test
    fun testExpiredResponseOnAColdCacheThenAnExpiredRefreshBacksOff() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch - 1.minutes, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.success(testCredentials("AKID2", epoch - 1.minutes, stable)),
                Result.success(testCredentials("AKID3", epoch + 1.hours, stable)),
            ),
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        assertSame(first, provider.resolve(), "an expired refresh response is a failed refresh: the cached entry is kept")
        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "the backoff is computed for expired credentials")
        assertSame(first, provider.resolve(), "the backoff holds")
        assertEquals(2, source.callCount)

        clock.advance(75.seconds)
        assertEquals("AKID3", provider.resolve().accessKeyId)
    }

    @Test
    fun testExpiredResponseOnAColdCacheFromAnUngovernedSourceIsPassedThrough() = runTest {
        val clock = ManualClock(epoch)
        val plainExpired = testCredentials("AKID1", epoch - 1.minutes)
        val plainSource = TestCredentialsProvider(
            listOf(Result.success(plainExpired), Result.success(testCredentials("AKID2", epoch + 1.hours))),
        )
        val plainCache = cache(plainSource, clock)
        assertSame(
            plainExpired,
            plainCache.resolve(),
            "a source this feature does not govern keeps its existing behavior: the response is passed through",
        )

        // An expired response from such a source is not a failed refresh, so no backoff was installed and the next
        // resolution goes straight back to it rather than being refused.
        assertEquals("AKID2", plainCache.resolve().accessKeyId)
        assertEquals(2, plainSource.callCount)
    }

    // --- backoff ---

    @Test
    fun testBackoffSuppressesSourceCallsThenLapses() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock, jitter = TestJitter(backoff = 5.minutes))

        provider.resolve()
        clock.advance(1.hours) // advisory
        provider.resolve()
        assertEquals(2, source.callCount, "the failed attempt")

        clock.advance(1.minutes)
        provider.resolve()
        provider.resolve()
        assertEquals(2, source.callCount, "no attempt while rate limited")

        clock.advance(4.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(3, source.callCount, "exactly one attempt once it lapses")
    }

    @Test
    fun testBackoffIsComputedFromTheRemainingLifetime() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.failure(ClientException("unavailable")),
                Result.failure(ClientException("unavailable")),
            ),
        )
        val jitter = TestJitter(backoff = 5.minutes)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(1.hours + 30.minutes) // advisory, 30 minutes left
        provider.resolve()
        clock.advance(40.minutes) // expired 10 minutes ago, backoff long lapsed
        provider.resolve()

        assertEquals(listOf(30.minutes, Duration.ZERO), jitter.remainingLifetimes)
    }

    @Test
    fun testBackoffAfterAnInvalidationTreatsTheCredentialsAsExpired() = runTest {
        val clock = ManualClock(epoch)
        val rejected = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(rejected),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
            ),
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        provider.invalidate(rejected)
        assertExpiredCopy(rejected, provider.resolve(), epoch, "the refresh fails and the rejected credentials are kept, expired")

        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "computed as for expired credentials, not two hours")
        assertEquals(epoch, provider.cachedEntry?.expiresAt, "the entry expired when the credentials were rejected")

        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testBackoffForUndatedCredentialsUsesTheUpperBound() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", null, stable)),
                Result.failure(ClientException("unavailable")),
            ),
        )
        val jitter = TestJitter()
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(15.minutes) // the default lifetime places the re-resolution point
        provider.resolve()

        assertEquals(listOf(Duration.INFINITE), jitter.remainingLifetimes)
    }

    @Test
    fun testDefaultBackoffScalesWithTheRemainingLifetime() {
        fun sample(remaining: Duration) = List(500) { RefreshJitter.Default.refreshBackoff(remaining) }

        listOf(
            Duration.ZERO to 90.seconds, // expired
            3.minutes to 90.seconds,
            5.minutes to 150.seconds,
            10.minutes to 5.minutes,
            20.minutes to 10.minutes,
            6.hours to 10.minutes,
            Duration.INFINITE to 10.minutes, // no stated expiration
        ).forEach { (remaining, upper) ->
            val values = sample(remaining)
            assertTrue(values.all { it >= 60.seconds && it <= upper }, "remaining $remaining: ${values.min()}..${values.max()}")
            assertTrue(values.max() - values.min() > (upper - 60.seconds) / 2, "remaining $remaining: jittered across the range")
        }
    }

    @Test
    fun testPacedRefreshLooksAgainAtTheDefaultLifetime() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 6.hours, stable, pacedRefresh = true)),
                Result.success(testCredentials("AKID2", epoch + 6.hours, stable, pacedRefresh = true)),
            ),
        )
        val provider = cache(source, clock, defaultLifetime = 15.minutes)

        provider.resolve()
        assertEquals(epoch + 15.minutes, provider.cachedEntry?.advisoryAt, "paced, rather than 5 hours in")

        clock.advance(14.minutes)
        assertEquals("AKID1", provider.resolve().accessKeyId)
        clock.advance(1.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId, "an advisory refresh once the pace has elapsed")
        assertEquals(2, source.callCount)
    }

    @Test
    fun testPacedRefreshFailureKeepsTheCachedCredentials() = runTest {
        val clock = ManualClock(epoch)
        val cached = testCredentials("AKID1", epoch + 6.hours, stable, pacedRefresh = true)
        val source = TestCredentialsProvider(listOf(Result.success(cached), Result.failure(ClientException("IMDS down"))))
        val jitter = TestJitter(backoff = 10.minutes)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(15.minutes)
        assertSame(cached, provider.resolve(), "the early refresh is advisory: a failure is not raised")
        assertSame(cached, provider.resolve(), "and the backoff holds")
        assertEquals(2, source.callCount)
        assertEquals(listOf(6.hours - 15.minutes), jitter.remainingLifetimes)
    }

    @Test
    fun testCredentialsWithoutPacedRefreshFollowTheWindowTable() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(listOf(Result.success(testCredentials("AKID1", epoch + 6.hours, stable))))
        val provider = cache(source, clock, defaultLifetime = 15.minutes)

        provider.resolve()
        assertEquals(epoch + 5.hours, provider.cachedEntry?.advisoryAt)
    }

    @Test
    fun testSuccessfulRefreshClearsTheBackoff() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID3", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours)
        provider.resolve() // fails, backoff installed
        clock.advance(5.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId) // succeeds; windows recomputed from the new value

        // the new value's own advisory deadline decides now, not a carried-over backoff
        clock.advance(1.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(3, source.callCount)
    }

    // --- non-recoverable errors ---

    private fun nonRecoverable(message: String) = ClientException(message).apply { sdkErrorMetadata.attributes[ErrorMetadata.NonRecoverable] = true }

    @Test
    fun testNonRecoverableErrorIsRaisedRatherThanServedStale() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.failure(nonRecoverable("SSO session has expired")),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours)
        val ex = assertFailsWith<ClientException> { provider.resolve() }
        assertEquals("SSO session has expired", ex.message, "static stability does not apply to a misconfiguration")
    }

    @Test
    fun testNonRecoverableErrorIsCachedThenReAttempted() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.failure(nonRecoverable("role has been revoked")),
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
            ),
        )
        val provider = cache(source, clock, jitter = TestJitter(errorTtl = 2_000.milliseconds))

        assertFailsWith<ClientException> { provider.resolve() }
        assertFailsWith<ClientException> { provider.resolve() }
        assertEquals(1, source.callCount, "a burst of callers makes one doomed call, not N")

        clock.advance(2.seconds)
        assertEquals("AKID1", provider.resolve().accessKeyId)
        assertEquals(2, source.callCount)
    }

    @Test
    fun testNonRecoverableErrorIsFoundThroughAChainWrapping() = runTest {
        val clock = ManualClock(epoch)
        val chainFailure = CredentialsProviderException("no credentials in the chain").apply {
            addSuppressed(nonRecoverable("sso: session expired"))
        }
        val source = TestCredentialsProvider(listOf(Result.failure(chainFailure)))

        assertFailsWith<CredentialsProviderException> { cache(source, clock).resolve() }
    }

    // --- invalidation ---

    @Test
    fun testInvalidationForcesTheNextResolveOntoTheMandatoryPath() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", epoch + 2.hours, stable))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        provider.invalidate(first)
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(2, source.callCount)
    }

    @Test
    fun testInvalidationInsideTheAdvisoryWindowDoesNotReturnTheRejectedValue() = runTest {
        // the case that pins the "already fresh enough" shortcut defect: an implementation that re-reads the marker
        // inside the blocking refresh finds it consumed, shortcuts, and hands back the rejected credentials forever
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", epoch + 2.hours, stable))),
        )
        val provider = cache(source, clock)

        provider.resolve() // advisory deadline is 60 minutes out
        clock.advance(1.minutes)
        provider.invalidate(first)

        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(2, source.callCount, "exactly one refresh")
    }

    @Test
    fun testEveryCallerWaitsForTheRefreshAfterAnInvalidation() = runTest {
        // A rejection is visible to every caller until a refresh replaces the credentials, not only to the first: the
        // others wait for the in-flight refresh rather than being handed the credentials the service just rejected.
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", epoch + 2.hours, stable))),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock)

        provider.resolve()
        provider.invalidate(first)

        val keys = coroutineScope {
            val callers = List(4) { async { provider.resolve() } }
            yield()
            gate.complete(Unit)
            callers.map { it.await().accessKeyId }
        }

        assertEquals(List(4) { "AKID2" }, keys)
        assertEquals(2, source.callCount, "one refresh, shared by every caller")
    }

    @Test
    fun testInvalidationOfAValueWeNoLongerHoldIsANoOp() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        provider.invalidate(testCredentials("SOMETHING-ELSE", epoch + 2.hours, stable))
        assertEquals("AKID1", provider.resolve().accessKeyId)
        assertEquals(1, source.callCount)
    }

    @Test
    fun testAStaleRejectionDoesNotFailALaterRefreshThatReturnsThoseCredentials() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID-B", epoch + 2.hours, stable)),
                // For example a re-read profile, or a chain falling back to the source that issued AKID-A.
                Result.success(testCredentials("AKID-A", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        // AKID-A signed a rejected request, but this cache has already replaced it: the rejection is stale.
        provider.invalidate(testCredentials("AKID-A", epoch + 1.hours, stable))
        assertEquals("AKID-B", provider.resolve().accessKeyId)
        assertEquals(1, source.callCount, "a stale rejection forces no refresh")

        clock.advance(2.hours - 30.seconds) // inside the mandatory window
        assertEquals("AKID-A", provider.resolve().accessKeyId, "a refresh that returns AKID-A succeeds")
        assertEquals(2, source.callCount)
    }

    @Test
    fun testARejectionIsNotReplacedByARejectionOfOtherCredentials() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", epoch + 2.hours, stable))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        provider.invalidate(first)
        // A second rejection, of credentials this cache no longer holds, arrives before the next resolve.
        provider.invalidate(testCredentials("AKID-OLDER", epoch + 2.hours, stable))

        assertEquals("AKID2", provider.resolve().accessKeyId, "the rejection of the cached credentials is still honored")
        assertEquals(2, source.callCount)
    }

    @Test
    fun testInvalidationOfANonCredentialsIdentityIsANoOp() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        provider.invalidate(object : aws.smithy.kotlin.runtime.identity.Identity {
            override val expiration: Instant? = null
            override val attributes: Attributes = emptyAttributes()
        })
        assertEquals(1, source.callCount)
    }

    @Test
    fun testInvalidationDoesNotBypassTheBackoff() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock, jitter = TestJitter(backoff = 5.minutes))

        provider.resolve()
        clock.advance(1.hours)
        provider.resolve() // fails, backoff installed
        assertEquals(2, source.callCount)

        provider.invalidate(first)
        assertExpiredCopy(first, provider.resolve(), epoch + 1.hours, "a rejection does not license an immediate retry")
        assertEquals(2, source.callCount)

        // but the marker was re-armed, so the refresh happens once the backoff lapses
        clock.advance(5.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(3, source.callCount)
    }

    /** Backoff as the default does: long for credentials with lifetime left, short for expired or rejected ones. */
    private class LifetimeJitter : RefreshJitter {
        override fun refreshBackoff(remaining: Duration): Duration = if (remaining > Duration.ZERO) 10.minutes else 75.seconds
        override fun errorCacheTtl(): Duration = 2.seconds
    }

    @Test
    fun testInvalidationShortensALongBackoff() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock, jitter = LifetimeJitter())

        provider.resolve()
        clock.advance(1.hours)
        provider.resolve() // advisory refresh fails with an hour left: a 10 minute backoff
        assertEquals(epoch + 1.hours + 10.minutes, provider.cachedEntry?.nextRefreshAllowedAt)

        provider.invalidate(first)
        assertEquals(epoch + 1.hours + 75.seconds, provider.cachedEntry?.nextRefreshAllowedAt, "redrawn as for expired credentials")
        assertExpiredCopy(first, provider.resolve(), epoch + 1.hours, "still a backoff: the rejection does not bypass it")
        assertEquals(2, source.callCount)

        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testInvalidationLeavesAShortBackoff() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.failure(ClientException("unavailable"))),
        )
        val provider = cache(source, clock, jitter = LifetimeJitter())

        provider.resolve()
        clock.advance(1.hours)
        provider.resolve() // 10 minute backoff
        clock.advance(9.minutes) // a minute of it left
        provider.invalidate(first)

        assertEquals(epoch + 1.hours + 10.minutes, provider.cachedEntry?.nextRefreshAllowedAt, "90 seconds or less is left as is")
    }

    @Test
    fun testInvalidationOfOtherCredentialsLeavesTheBackoff() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable)), Result.failure(ClientException("unavailable"))),
        )
        val provider = cache(source, clock, jitter = LifetimeJitter())

        provider.resolve()
        clock.advance(1.hours)
        provider.resolve()
        provider.invalidate(testCredentials("AKID-OLDER", epoch + 2.hours, stable))

        assertEquals(epoch + 1.hours + 10.minutes, provider.cachedEntry?.nextRefreshAllowedAt)
    }

    @Test
    fun testInvalidationDoesNotModifyCredentialsAlreadyReturned() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(listOf(Result.success(first)))
        val provider = cache(source, clock)

        val resolved = provider.resolve()
        provider.invalidate(first)

        assertSame(first, resolved, "the cache replaces its entry; it never modifies a Credentials object")
        assertEquals(epoch + 2.hours, resolved.expiration, "credentials already handed out keep their expiration")
    }

    @Test
    fun testInvalidationExpiresTheCachedCredentials() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 1.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
            ),
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(2.minutes)
        provider.invalidate(first)
        val invalidatedAt = clock.now()
        assertEquals(invalidatedAt, provider.cachedEntry?.expiresAt, "the cached credentials expire when rejected")

        clock.advance(1.seconds)
        // The next resolution takes the blocking mandatory path; its refresh fails, so the cached credentials are kept.
        assertExpiredCopy(first, provider.resolve(), invalidatedAt, "kept, with the expiration the rejection set")
        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "the backoff for credentials with no lifetime left")
        assertEquals(2, source.callCount)

        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testARejectionDuringAFailedInFlightRefreshExpiresTheCachedCredentialsAtTheFailure() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
            ),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(1.hours + 15.minutes) // advisory, with 45 minutes left

        coroutineScope {
            val refresh = async { provider.resolve() }
            yield()
            provider.invalidate(first) // the refresh holds the lock
            assertEquals(epoch + 2.hours, provider.cachedEntry?.expiresAt, "the expiration can't move while the refresh runs")
            clock.advance(1.seconds)
            gate.complete(Unit)
            assertExpiredCopy(first, refresh.await(), epoch + 1.hours + 15.minutes + 1.seconds, "expired at the failure")
        }

        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "the backoff for expired credentials, not 45 minutes")
        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testInvalidationExpiresCredentialsObtainedWithoutAnExpiration() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", null, stable) // for example IMDS without an Expiration
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", null, stable)),
            ),
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(2.minutes)
        provider.invalidate(first)
        val invalidatedAt = clock.now()
        assertEquals(invalidatedAt, provider.cachedEntry?.expiresAt, "a rejection gives them an expiration: now")

        clock.advance(1.seconds)
        assertExpiredCopy(first, provider.resolve(), invalidatedAt, "the refresh fails; kept, expired at the rejection")
        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "the backoff for no lifetime left: 60-90 seconds")

        clock.advance(75.seconds)
        val replacement = provider.resolve()
        assertEquals("AKID2", replacement.accessKeyId, "a replacement without an expiration succeeds")
        assertEquals(null, replacement.expiration)
        assertEquals(3, source.callCount)
    }

    @Test
    fun testARejectionDuringAFailedInFlightRefreshExpiresUndatedCredentialsAtTheFailure() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", null, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", null, stable)),
            ),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock, defaultLifetime = 15.minutes, jitter = TestJitter(backoff = 75.seconds))

        provider.resolve()
        clock.advance(15.minutes) // the re-read point: an advisory refresh

        coroutineScope {
            val refresh = async { provider.resolve() }
            yield()
            provider.invalidate(first) // the refresh holds the lock
            assertEquals(null, provider.cachedEntry?.expiresAt, "unchanged while the refresh runs")
            clock.advance(1.seconds)
            gate.complete(Unit)
            assertExpiredCopy(first, refresh.await(), epoch + 15.minutes + 1.seconds, "expired at the failure")
        }

        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testARejectionThatNoRefreshAppliedStillRoutesTheNextCallToARefresh() = runTest {
        // Undated and dated credentials alike: the rejection was recorded while the lock was held by a call that returned
        // without refreshing, so nothing moved the expiration. With the lock free, the next call refreshes.
        listOf(null, epoch + 2.hours).forEach { expiration ->
            val clock = ManualClock(epoch)
            val first = testCredentials("AKID1", expiration, stable)
            val source = TestCredentialsProvider(
                listOf(Result.success(first), Result.success(testCredentials("AKID2", expiration, stable))),
            )
            val provider = cache(source, clock)

            provider.resolve()
            // Held by a call that returns without refreshing: invalidate() can't take the lock, so it only records it.
            provider.refreshLock.withLock { provider.invalidate(first) }

            assertEquals("AKID2", provider.resolve().accessKeyId, "expiration=$expiration: not served as valid")
            assertEquals(2, source.callCount)
        }
    }

    @Test
    fun testAnUndatedResponseStillFailsARefreshOfCredentialsObtainedWithAnExpiration() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", null, stable))),
        )
        val provider = cache(source, clock, jitter = TestJitter(backoff = 75.seconds))

        provider.resolve()
        provider.invalidate(first)
        // The rejection set an expiration, but these were obtained with one: an undated response doesn't replace them.
        assertExpiredCopy(first, provider.resolve(), epoch, "a failed refresh: the cached credentials are kept")
        assertEquals(2, source.callCount)
    }

    @Test
    fun testInvalidationLeavesTheExpirationOfCredentialsWithoutStaticStability() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, CredentialsRefreshBehavior.NonRefreshable)
        val source = TestCredentialsProvider(listOf(Result.success(first), Result.failure(ClientException("unavailable"))))
        val provider = cache(source, clock)

        provider.resolve()
        provider.invalidate(first)
        // Expiring them now would make them unusable: without static stability, expired credentials aren't served.
        assertEquals(epoch + 2.hours, provider.cachedEntry?.expiresAt)
    }

    @Test
    fun testCallersKeepUsingTheCachedCredentialsWhileARefreshRunsAfterARejection() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", epoch + 4.hours, stable))),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours + 30.minutes) // advisory

        coroutineScope {
            val refresh = async { provider.resolve() }
            yield()
            provider.invalidate(first) // the refresh holds the lock
            val other = async { provider.resolve() }
            yield()
            assertTrue(other.isCompleted, "a caller that can be served doesn't wait for the in-flight refresh")
            assertEquals("AKID1", other.await().accessKeyId)
            gate.complete(Unit)
            assertEquals("AKID2", refresh.await().accessKeyId)
        }
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    @Test
    fun testInvalidationDuringAnInFlightRefreshIsNotDropped() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID3", epoch + 2.hours, stable)),
            ),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours) // advisory

        coroutineScope {
            val refresh = async { provider.resolve() }
            yield()
            // the rejection names the credentials still installed, and arrives while the refresh is in flight
            provider.invalidate(first)
            gate.complete(Unit)
            refresh.await()
        }

        // AKID2 is installed and clears the marker only if it is the value the rejection named; it is not, so the
        // next resolve must still refresh rather than serve a value the service already rejected
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(2, source.callCount)
    }

    @Test
    fun testARefreshWithoutAnExpirationOfDatedCredentialsFails() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.success(testCredentials("AKID2", null, stable)), // no expiration
                Result.success(testCredentials("AKID3", epoch + 4.hours, stable)),
            ),
        )
        val provider = cache(source, clock, jitter = TestJitter(backoff = 5.minutes))

        provider.resolve()
        clock.advance(1.hours + 30.minutes) // advisory
        assertSame(first, provider.resolve(), "a failed refresh: the dated credentials are kept")
        assertSame(first, provider.resolve(), "and the backoff applies")
        assertEquals(2, source.callCount)

        clock.advance(5.minutes)
        assertEquals("AKID3", provider.resolve().accessKeyId)
    }

    @Test
    fun testUndatedCredentialsWithoutStaticStabilityAreReReadAndAFailureIsRaised() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", null, null)), // for example a credential process
                Result.failure(ClientException("process failed")),
                Result.failure(ClientException("process failed again")),
                Result.success(testCredentials("AKID2", null, null)),
            ),
        )
        val provider = cache(source, clock, defaultLifetime = 15.minutes)

        assertEquals("AKID1", provider.resolve().accessKeyId)
        clock.advance(14.minutes)
        assertEquals("AKID1", provider.resolve().accessKeyId, "served until the re-read point")
        assertEquals(1, source.callCount)

        clock.advance(1.minutes)
        assertFailsWith<ClientException>("a failed re-read is raised, as before this cache") { provider.resolve() }
        assertFailsWith<ClientException>("and the next resolution tries again, with no backoff") { provider.resolve() }
        assertEquals("AKID2", provider.resolve().accessKeyId)
        assertEquals(4, source.callCount)
    }

    @Test
    fun testCredentialsWithoutAnExpirationKeepTheExistingBehaviorFromTheStart() = runTest {
        val clock = ManualClock(epoch)
        val undated = testCredentials("AKID1", null, stable)
        val source = TestCredentialsProvider(
            listOf(Result.success(undated), Result.success(testCredentials("AKID2", null, stable))),
        )
        val provider = cache(source, clock, defaultLifetime = 15.minutes)

        assertSame(undated, provider.resolve(), "the initial fetch is cached")
        clock.advance(15.minutes)
        assertEquals("AKID2", provider.resolve().accessKeyId, "re-read at the default lifetime and replaced, as before")
    }

    @Test
    fun testAnUngovernedSourceMayMoveToCredentialsWithoutAnExpiration() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours)), // declares no refresh behavior
                Result.success(testCredentials("LONGTERM", null)),
            ),
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours + 30.minutes)
        assertEquals("LONGTERM", provider.resolve().accessKeyId)
    }

    @Test
    fun testARefreshThatReturnsTheRejectedCredentialsFails() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                // The source hands the rejected credentials straight back, as IMDS does until it rotates them.
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
            ),
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        provider.invalidate(first)
        assertExpiredCopy(first, provider.resolve(), epoch, "a failed refresh keeps the cached credentials")
        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "the backoff is computed as for expired credentials")

        assertExpiredCopy(first, provider.resolve(), epoch, "the backoff holds: no call per rejected request")
        assertEquals(2, source.callCount)

        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId, "the rejection stayed recorded, so the next refresh runs")
    }

    @Test
    fun testARejectionDuringAnInFlightRefreshFailsARefreshThatReturnsTheRejectedCredentials() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
            ),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val jitter = TestJitter(backoff = 75.seconds)
        val provider = cache(source, clock, jitter = jitter)

        provider.resolve()
        clock.advance(1.hours) // advisory

        coroutineScope {
            val refresh = async { provider.resolve() }
            yield()
            // The rejection arrives while the refresh holds the lock; recording it does not wait for the lock.
            provider.invalidate(first)
            gate.complete(Unit)
            // Applied when the refresh fails, since the rejection could not move the expiration while it was in flight.
            assertExpiredCopy(first, refresh.await(), epoch + 1.hours)
        }

        assertEquals(listOf(Duration.ZERO), jitter.remainingLifetimes, "failed, with the backoff for expired credentials")
        assertExpiredCopy(first, provider.resolve(), epoch + 1.hours)
        assertEquals(2, source.callCount)
        clock.advance(75.seconds)
        assertEquals("AKID2", provider.resolve().accessKeyId)
    }

    // --- concurrency ---

    @Test
    fun testAdvisoryRefreshIsNotBlockingForOtherCallers() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(Result.success(first), Result.success(testCredentials("AKID2", epoch + 4.hours, stable))),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours)

        coroutineScope {
            val refresher = async { provider.resolve() }
            yield()
            // while the refresh is parked, everyone else gets the cached value instead of waiting
            val others = List(4) { async { provider.resolve() } }
            assertTrue(others.awaitAll().all { it === first })
            gate.complete(Unit)
            assertEquals("AKID2", refresher.await().accessKeyId)
        }

        assertEquals(2, source.callCount, "one source call, not five")
    }

    @Test
    fun testMandatoryRefreshCollapsesConcurrentCallersOntoOneSourceCall() = runTest {
        val clock = ManualClock(epoch)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
            onResolve = { call -> if (call == 0) gate.await() },
        )
        val provider = cache(source, clock)

        val resolved = coroutineScope {
            val calls = List(5) { async { provider.resolve() } }
            yield()
            gate.complete(Unit)
            calls.awaitAll()
        }

        assertEquals(1, source.callCount)
        assertTrue(resolved.all { it.accessKeyId == "AKID1" }, "all N get the same refreshed value")
    }

    @Test
    fun testConcurrentCallersShareARefreshThatReturnsShortLivedCredentials() = runTest {
        val clock = ManualClock(epoch)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                // 4 minutes: already inside the 5-minute advisory window once installed
                Result.success(testCredentials("AKID1", epoch + 4.minutes, stable)),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
            onResolve = { call -> if (call == 0) gate.await() },
        )
        val provider = cache(source, clock)

        val resolved = coroutineScope {
            val calls = List(5) { async { provider.resolve() } }
            yield()
            gate.complete(Unit)
            calls.awaitAll()
        }

        assertEquals(1, source.callCount, "the waiters share the refresh instead of each calling the source")
        assertTrue(resolved.all { it.accessKeyId == "AKID1" })
    }

    @Test
    fun testConcurrentCallersOnExpiredCredentialsShareOneRefresh() = runTest {
        val clock = ManualClock(epoch)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 1.hours, stable)),
                Result.success(testCredentials("AKID2", epoch + 1.hours + 4.minutes, stable)),
                Result.success(testCredentials("AKID3", epoch + 4.hours, stable)),
            ),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(1.hours + 1.minutes) // the cached credentials have expired

        val resolved = coroutineScope {
            val calls = List(5) { async { provider.resolve() } }
            yield()
            gate.complete(Unit)
            calls.awaitAll()
        }

        assertEquals(2, source.callCount, "one refresh for all five callers")
        assertTrue(resolved.all { it.accessKeyId == "AKID2" })
    }

    @Test
    fun testConcurrentCallersShareAFailedRefresh() = runTest {
        val clock = ManualClock(epoch)
        val gate = CompletableDeferred<Unit>()
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.failure(ClientException("unavailable")),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
            onResolve = { call -> if (call == 1) gate.await() },
        )
        val provider = cache(source, clock)

        provider.resolve()
        clock.advance(2.hours - 30.seconds) // inside the mandatory window

        val resolved = coroutineScope {
            val calls = List(5) { async { provider.resolve() } }
            yield()
            gate.complete(Unit)
            calls.awaitAll()
        }

        assertEquals(2, source.callCount, "one failed refresh, not one per caller")
        assertTrue(resolved.all { it.accessKeyId == "AKID1" }, "every caller keeps the cached credentials")
    }

    @Test
    fun testAChainFailureIsClassifiedByTheProviderThatSuppliedTheCachedCredentials() = runTest {
        // On EC2 with a profile whose SSO session isn't signed in: the profile fails non-recoverably every time, and the
        // credentials come from IMDS. When IMDS is briefly unavailable, the cached IMDS credentials keep being served.
        val clock = ManualClock(epoch)
        val profile = TestCredentialsProvider(List(3) { Result.failure(nonRecoverable("SSO session not signed in")) })
        val imds = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID-IMDS", epoch + 2.hours, stable)),
                Result.failure(ClientException("IMDS briefly unavailable")),
            ),
        )
        val provider = cache(CredentialsProviderChain(profile, imds), clock)

        assertEquals("AKID-IMDS", provider.resolve().accessKeyId)
        clock.advance(2.hours - 30.seconds) // inside the mandatory window
        assertEquals("AKID-IMDS", provider.resolve().accessKeyId, "recoverable: the supplier's failure decides")
    }

    @Test
    fun testAChainFailureWithNothingCachedIsNonRecoverableIfAnyProviderSaysSo() = runTest {
        // On a laptop whose only credentials are an expired SSO session: IMDS fails too, and the session error surfaces.
        val clock = ManualClock(epoch)
        val profile = TestCredentialsProvider(listOf(Result.failure(nonRecoverable("SSO session expired"))))
        val imds = TestCredentialsProvider(listOf(Result.failure(ClientException("no instance metadata"))))
        val provider = cache(CredentialsProviderChain(profile, imds), clock)

        val ex = assertFails { provider.resolve() }
        assertTrue(ex.isNonRecoverableCredentialsError())
    }

    // --- close ---

    @Test
    fun testCloseClosesTheSourceAndRejectsFurtherResolution() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable))),
        )
        val provider = cache(source, clock)

        provider.resolve()
        provider.close()

        assertEquals(1, source.closeCount)
        assertFailsWith<IllegalStateException> { provider.resolve() }
    }

    @Test
    fun testThePublicResilientlyCachedCachesAndClosesTheSource() = runTest {
        // Undated credentials without static stability, as from a credential process or a custom provider.
        val source = TestCredentialsProvider(listOf(Result.success(testCredentials("AKID1"))))
        val provider: CloseableCredentialsProvider = source.resilientlyCached()

        assertTrue(provider is RefreshAwareCredentialsProvider, "recognized as caching, so it isn't wrapped again")
        assertEquals("AKID1", provider.resolve().accessKeyId)
        assertEquals("AKID1", provider.resolve().accessKeyId)
        assertEquals(1, source.callCount, "cached")

        provider.close()
        assertEquals(1, source.closeCount)
    }

    @Test
    fun testCloseIsIdempotentAndSilencesInvalidation() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(listOf(Result.success(first)))
        val provider = cache(source, clock)

        provider.resolve()
        provider.close()
        provider.close()
        provider.invalidate(first) // must not throw

        assertEquals(1, source.closeCount)
    }

    @Test
    fun testCloseToleratesANonCloseableSource() = runTest {
        val clock = ManualClock(epoch)
        cache(PlainCredentialsProvider(), clock).close()
    }

    // --- the gate attribute ---

    @Test
    fun testTheSourceIsToldTheCallerOwnsRefresh() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable))),
        )
        cache(source, clock).resolve()

        assertEquals(true, source.lastAttributes?.getOrNull(CallerOwnsCredentialsRefresh))
    }

    @Test
    fun testTheSourceIsToldWhetherTheCacheHoldsCredentials() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID2", epoch + 4.hours, stable)),
            ),
        )
        val cache = cache(source, clock)

        cache.resolve()
        assertEquals(false, source.lastAttributes?.getOrNull(CallerHasCachedCredentials), "a cold cache has nothing to fall back on")

        clock.advance(2.hours - 30.seconds)
        cache.resolve()
        assertEquals(true, source.lastAttributes?.getOrNull(CallerHasCachedCredentials))
    }

    @Test
    fun testTheSourceIsToldWhichCredentialsWereRejected() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.success(testCredentials("AKID2", epoch + 2.hours, stable)),
                Result.success(testCredentials("AKID3", epoch + 4.hours, stable)),
            ),
        )
        val cache = cache(source, clock)

        cache.resolve()
        assertEquals(null, source.lastAttributes?.getOrNull(CallerRejectedAccessKeyId), "nothing was rejected")

        cache.invalidate(first)
        assertEquals("AKID2", cache.resolve().accessKeyId)
        assertEquals("AKID1", source.lastAttributes?.getOrNull(CallerRejectedAccessKeyId), "the refresh names the rejected key")

        // A rejection of credentials that were already replaced names nothing the cache holds.
        cache.invalidate(first)
        clock.advance(2.hours - 30.seconds)
        cache.resolve()
        assertEquals(null, source.lastAttributes?.getOrNull(CallerRejectedAccessKeyId))
    }

    @Test
    fun testARejectedKeyFromTheCallerIsNotForwarded() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable))))

        cache(source, clock).resolve(attributesOf { CallerRejectedAccessKeyId to "AKID-OTHER" })

        assertEquals(null, source.lastAttributes?.getOrNull(CallerRejectedAccessKeyId), "only this cache's own rejection is passed down")
    }

    @Test
    fun testTheSourceIsToldWhetherTheCachedCredentialsAreStillValid() = runTest {
        val clock = ManualClock(epoch)
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(first),
                Result.failure(ClientException("unavailable")),
                Result.failure(ClientException("unavailable")),
                Result.failure(ClientException("unavailable")),
            ),
        )
        val provider = cache(source, clock, jitter = TestJitter(backoff = 1.minutes))

        provider.resolve()
        assertEquals(false, source.lastAttributes?.getOrNull(CallerHasValidCachedCredentials), "nothing cached")

        clock.advance(1.hours + 30.minutes) // advisory, still valid
        provider.resolve()
        assertEquals(true, source.lastAttributes?.getOrNull(CallerHasValidCachedCredentials))

        clock.advance(1.minutes)
        provider.invalidate(first)
        provider.resolve()
        assertEquals(false, source.lastAttributes?.getOrNull(CallerHasValidCachedCredentials), "rejected")

        clock.advance(1.hours) // past the expiration
        provider.resolve()
        assertEquals(false, source.lastAttributes?.getOrNull(CallerHasValidCachedCredentials), "expired")
    }

    @Test
    fun testTheCallersOwnAttributesAreForwarded() = runTest {
        val clock = ManualClock(epoch)
        val key = aws.smithy.kotlin.runtime.collections.AttributeKey<String>("test#Marker")
        val source = TestCredentialsProvider(
            listOf(Result.success(testCredentials("AKID1", epoch + 2.hours, stable))),
        )
        cache(source, clock).resolve(attributesOf { key to "kept" })

        assertEquals("kept", source.lastAttributes?.getOrNull(key))
    }

    // --- wrapping ---

    @Test
    fun testResilientlyCachedIfNeededDoesNotDoubleWrap() {
        val clock = ManualClock(epoch)
        val alreadyCached = cache(PlainCredentialsProvider(), clock)
        assertSame(alreadyCached, alreadyCached.resilientlyCachedIfNeeded())

        val plain = PlainCredentialsProvider()
        val wrapped = plain.resilientlyCachedIfNeeded()
        assertTrue(wrapped is ResilientCachingCredentialsProvider)
        assertSame(wrapped, wrapped.resilientlyCachedIfNeeded())
    }

    @Test
    fun testToStringNamesTheSource() {
        val clock = ManualClock(epoch)
        val rendered = cache(PlainCredentialsProvider(), clock).toString()
        assertTrue(rendered.contains("ResilientCachingCredentialsProvider"))
        assertTrue(rendered.contains("PlainCredentialsProvider"))
    }

    // --- diagnostics ---

    @Test
    fun testFailedRefreshWarningCarriesTheSourceErrorAndTheRetryDelay() = runTest {
        val clock = ManualClock(epoch)
        val cause = ClientException("IMDS connection reset")
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 2.hours, stable)),
                Result.failure(cause),
            ),
        )
        val logs = RecordingLoggerProvider()
        val provider = cache(source, clock, jitter = TestJitter(backoff = 300.seconds))

        withContext(TelemetryProviderContext(RecordingTelemetryProvider(logs))) {
            provider.resolve()
            clock.advance(1.hours)
            provider.resolve()
        }

        val warning = logs.recordsAt(LogLevel.Warning).single()
        assertTrue(warning.message.contains("IMDS connection reset"), warning.message)
        assertTrue(warning.message.contains("300 seconds"), warning.message)
        assertSame(cause, warning.cause, "warn(ex) {} that drops ex still compiles and still logs")
    }

    @Test
    fun testExpirationExtensionIsWarnedAbout() = runTest {
        val clock = ManualClock(epoch)
        val source = TestCredentialsProvider(
            listOf(
                Result.success(testCredentials("AKID1", epoch + 30.minutes, stable)),
                Result.success(testCredentials("AKID2", epoch + 20.minutes, stable)),
            ),
        )
        val logs = RecordingLoggerProvider()
        val provider = cache(source, clock)

        withContext(TelemetryProviderContext(RecordingTelemetryProvider(logs))) {
            provider.resolve()
            clock.advance(30.minutes)
            provider.resolve()
        }

        val warning = logs.recordsAt(LogLevel.Warning).single()
        assertTrue(warning.message.contains("already expired"), warning.message)
    }

    // --- SelfManagedRefresh ---
    // Nothing constructs it yet, so its two branches are covered directly rather than through a provider.

    @Test
    fun testSelfManagedRefreshCachesWhenHeldDirectly() = runTest {
        val clock = ManualClock(epoch)
        var calls = 0
        val refresh = SelfManagedRefresh(
            source = {
                calls++
                testCredentials("AKID1", epoch + 2.hours, stable)
            },
            clock = clock,
        )

        refresh.resolve(emptyAttributes())
        clock.advance(30.minutes)
        refresh.resolve(emptyAttributes())

        assertEquals(1, calls, "held directly, the wrap is the only cache and it is doing its job")
        refresh.close()
    }

    @Test
    fun testSelfManagedRefreshDoesNotCacheWhenTheCallerOwnsRefresh() = runTest {
        val clock = ManualClock(epoch)
        var calls = 0
        val refresh = SelfManagedRefresh(
            source = {
                calls++
                testCredentials("AKID1", epoch + 2.hours, stable)
            },
            clock = clock,
        )
        val callerOwns = attributesOf { CallerOwnsCredentialsRefresh to true }

        refresh.resolve(callerOwns)
        refresh.resolve(callerOwns)

        assertEquals(2, calls, "a cache above owns the lifecycle; this must not add a second one")

        // and nothing was built, so close and invalidate are no-ops rather than construction triggers
        refresh.close()
        refresh.invalidate(testCredentials("AKID1"))
        assertEquals(2, calls)
    }

    @Test
    fun testSelfManagedRefreshForwardsInvalidationToTheWrapItBuilt() = runTest {
        val clock = ManualClock(epoch)
        var calls = 0
        val first = testCredentials("AKID1", epoch + 2.hours, stable)
        val second = testCredentials("AKID2", epoch + 2.hours, stable)
        val refresh = SelfManagedRefresh(
            source = { if (calls++ == 0) first else second },
            clock = clock,
        )

        assertEquals("AKID1", refresh.resolve(emptyAttributes()).accessKeyId)
        refresh.invalidate(first)
        assertEquals("AKID2", refresh.resolve(emptyAttributes()).accessKeyId)
        assertEquals(2, calls)
    }

    @Test
    fun testSelfManagedRefreshPassesTheGateDownToItsOwnSource() = runTest {
        // the wrap sets the attribute on what it calls, which is what makes passing a provider its own source safe
        val clock = ManualClock(epoch)
        var sawGate = false
        val refresh = SelfManagedRefresh(
            source = { attributes ->
                sawGate = attributes.getOrNull(CallerOwnsCredentialsRefresh) == true
                testCredentials("AKID1", epoch + 2.hours, stable)
            },
            clock = clock,
        )

        refresh.resolve(emptyAttributes())
        assertTrue(sawGate)
        assertFalse(emptyAttributes().getOrNull(CallerOwnsCredentialsRefresh) == true)
    }
}
