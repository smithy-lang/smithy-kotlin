/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.auth.awscredentials

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.collections.toMutableAttributes
import aws.smithy.kotlin.runtime.identity.Identity
import aws.smithy.kotlin.runtime.io.closeIfCloseable
import aws.smithy.kotlin.runtime.telemetry.logging.logger
import aws.smithy.kotlin.runtime.telemetry.logging.trace
import aws.smithy.kotlin.runtime.time.Clock
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Source of jitter for the refresh lifecycle. Injectable so tests can pin the values.
 */
@InternalApi
public interface RefreshJitter {
    /**
     * Time to wait before another refresh is attempted after a failure, for cached credentials with [remaining] left
     * before they expire (zero once expired, [Duration.INFINITE] when they state no expiration). Uniform random from
     * 60s up to half of [remaining], with that upper bound kept between 90s and 600s, so credentials close to
     * expiring are retried sooner.
     */
    public fun refreshBackoff(remaining: Duration): Duration

    /** How long a non-recoverable error is cached. Uniform random 1-5s. */
    public fun errorCacheTtl(): Duration

    @InternalApi
    public companion object {
        public val Default: RefreshJitter = object : RefreshJitter {
            private val random = Random.Default
            override fun refreshBackoff(remaining: Duration): Duration {
                val upper = (remaining / 2).coerceIn(90.seconds, 600.seconds)
                return random.nextLong(60.seconds.inWholeMilliseconds, upper.inWholeMilliseconds + 1).milliseconds
            }
            override fun errorCacheTtl(): Duration = random.nextInt(1_000, 5_001).milliseconds
        }
    }
}

/**
 * Marks a [CredentialsProvider] as already implementing the refresh lifecycle, so wrapping it again would stack
 * two independent caches.
 *
 * A stable internal marker. It has no members, and public credentials providers in the AWS SDK for Kotlin implement
 * it, so it is part of their binary interface: it will not be removed or given members without a deprecation cycle.
 * It is still not for implementation outside the SDK, because implementing it tells the SDK that a provider caches and
 * refreshes its own credentials.
 */
@InternalApi
public interface RefreshAwareCredentialsProvider : CredentialsProvider

/**
 * A caching [CredentialsProvider] implementing the standard AWS SDK credential refresh behavior: two-window
 * refresh timing, static stability, rate-limited retry after failure, and immediate propagation of
 * non-recoverable errors.
 *
 * Which of those behaviors applies is decided **per resolved value**, from the [CredentialsRefreshBehavior] the
 * source declared on the credentials (see [policyFor]). One instance therefore wraps an entire provider chain while
 * still honoring per-provider scoping — IMDS credentials get static stability, Process credentials get caching
 * only, and a provider that declares nothing gets the conservative fail-safe.
 *
 * This class holds no policy of its own. Every decision it makes is a call into [urgency], [mayAttemptRefresh] or
 * [usableAt]; what remains here is the lock discipline, the call to the source, the logging, and `close`.
 *
 * @param source the provider to resolve credentials from
 * @param defaultLifetime the lifetime assumed for credentials that carry no expiration
 * @param configuredAdvisoryWindow overrides the computed advisory window. Must be at least
 * [mandatoryRefreshWindow]. Intended for testing; this is not exposed to customers.
 * @param mandatoryRefreshWindow how long before expiry a refresh becomes blocking
 * @param clock the source of time
 * @param jitter the source of jitter for backoff and error caching
 */
@InternalApi
public class ResilientCachingCredentialsProvider(
    private val source: CredentialsProvider,
    defaultLifetime: Duration = DEFAULT_CREDENTIALS_REFRESH_SECONDS.seconds,
    configuredAdvisoryWindow: Duration? = null,
    mandatoryRefreshWindow: Duration = 1.minutes,
    private val clock: Clock = Clock.System,
    private val jitter: RefreshJitter = RefreshJitter.Default,
) : CloseableCredentialsProvider,
    RefreshAwareCredentialsProvider {

    private val timing = RefreshTiming(defaultLifetime, configuredAdvisoryWindow, mandatoryRefreshWindow)
    private val errors = NonRecoverableErrorCache(clock)
    private val invalidation = InvalidationSignal()

    // Serializes refreshes. Advisory refreshes use tryLock (skip if busy); mandatory refreshes wait. Internal so tests
    // can hold it, to reproduce a call that holds the lock without refreshing.
    internal val refreshLock = Mutex()

    // Read on every resolve without holding the lock, so it must be atomic. Written only under refreshLock.
    private val state = atomic<CacheEntry?>(null)

    /** The cached entry, for tests that check its refresh deadlines. */
    internal val cachedEntry: CacheEntry? get() = state.value

    private val closed = atomic(false)

    // How many refreshes have completed, successfully or not. Incremented only under refreshLock.
    private val completedRefreshes = atomic(0L)

    override suspend fun resolve(attributes: Attributes): Credentials {
        check(!closed.value) { "Credentials provider is closed" }

        // Read before the entry: if a refresh completes in between, a caller that goes on to wait shares its result.
        val refreshesSeen = completedRefreshes.value
        val entry = state.value ?: return refreshBlocking(attributes, refreshesSeen)
        // Rejected credentials take the mandatory path, except while a refresh holds the lock: that refresh applies the
        // rejection (it fails if it returns the rejected credentials, and expires them if it fails), and until it ends,
        // callers that can be served keep using the cached credentials. With the lock free, a rejection that nothing
        // applied -- recorded while the lock was held by a call that returned without refreshing, or of credentials
        // whose expiration isn't moved (without static stability) -- still routes this call to a refresh, instead of
        // the rejected credentials being served as valid until their refresh window. invalidate() expires the cached
        // credentials when it can take the lock, so those are mandatory by their expiration anyway. Either way, the
        // path is still subject to the refresh backoff.
        val invalidated = invalidation.isRejected(entry.credentials) && (!entry.expiresOnRejection || !refreshLock.isLocked)
        val now = clock.now()

        return when (entry.urgency(now, invalidated)) {
            RefreshUrgency.None -> entry.credentials
            RefreshUrgency.Advisory -> refreshAdvisory(attributes, entry)
            // The backoff is checked before the lock, so while it holds, callers are served without queuing on it.
            RefreshUrgency.Mandatory -> if (entry.mayAttemptRefresh(now)) {
                refreshBlocking(attributes, refreshesSeen)
            } else {
                errors.throwIfLive()
                staleOrThrow(entry, null)
            }
        }
    }

    /**
     * Best-effort refresh inside the advisory window. Never blocks: if another coroutine is already refreshing, the
     * caller gets the cached credentials. A failure here is swallowed unless it is non-recoverable.
     */
    private suspend fun refreshAdvisory(attributes: Attributes, fallback: CacheEntry): Credentials {
        errors.throwIfLive()
        if (!fallback.mayAttemptRefresh(clock.now())) return fallback.credentials
        if (!refreshLock.tryLock()) return fallback.credentials

        return try {
            // Re-check: another coroutine may have refreshed, or recorded a non-recoverable error, between the read
            // and acquiring the lock.
            errors.throwIfLive()
            val current = state.value ?: fallback
            val now = clock.now()
            if (current.urgency(now) == RefreshUrgency.None) return current.credentials
            if (!current.mayAttemptRefresh(now)) return current.credentials

            try {
                install(fetch(attributes, current), current).credentials
            } catch (ex: Exception) {
                if (ex.isNonRecoverableCredentialsError()) {
                    errors.record(ex, jitter.errorCacheTtl())
                    throw ex
                }
                onRefreshFailed(current, ex).credentials
            }
        } finally {
            refreshLock.unlock()
        }
    }

    /**
     * Refresh, waiting for the lock. Used for the initial resolution, inside the mandatory window, and after a
     * rejection. On failure, [usableAt] decides whether the stale credentials are returned or the error is raised.
     *
     * [refreshesSeen] is how many refreshes had completed when the caller read the cache. If more have completed by the
     * time it holds the lock, another caller refreshed while it waited: that outcome is this caller's too, success or
     * failure, and it does not call the source again. Without this, credentials installed already inside a refresh
     * window, such as short-lived or already-expired ones, would send each waiting caller to the source in turn. A
     * change made by [invalidate] is not a refresh, so it doesn't count.
     */
    private suspend fun refreshBlocking(attributes: Attributes, refreshesSeen: Long): Credentials = refreshLock.withLock {
        errors.throwIfLive()

        val current = state.value
        if (current != null && completedRefreshes.value != refreshesSeen) return@withLock staleOrThrow(current, null)

        val rejected = current != null && invalidation.isRejected(current.credentials)

        if (current != null) {
            val now = clock.now()
            val eligible = current.mayAttemptRefresh(now)
            if (!rejected) {
                when (current.urgency(now)) {
                    // Another coroutine refreshed while we waited for the lock.
                    RefreshUrgency.None -> return@withLock current.credentials
                    // Still inside the advisory window: a live backoff means there is nothing useful to do.
                    RefreshUrgency.Advisory -> if (!eligible) return@withLock current.credentials
                    // Past the mandatory deadline with a live backoff: serve the stale value if policy allows it.
                    RefreshUrgency.Mandatory -> if (!eligible) return@withLock staleOrThrow(current, null)
                }
            } else if (!eligible) {
                // A rejection deliberately does not bypass the backoff. It stays recorded, so the refresh happens once
                // the backoff lapses.
                return@withLock staleOrThrow(current, null)
            }
        }

        try {
            install(fetch(attributes, current), current).credentials
        } catch (ex: Exception) {
            if (ex.isNonRecoverableCredentialsError()) {
                errors.record(ex, jitter.errorCacheTtl())
                throw ex
            }
            if (current == null) throw ex // nothing cached: nothing to be stable against
            // With nothing left to serve there is no backoff to install, and no cached credentials to continue with.
            val kept = if (current.usableAt(clock.now()) != null) onRefreshFailed(current, ex) else current
            staleOrThrow(kept, ex)
        }
    }

    /**
     * The one place this class calls its source.
     *
     * [CallerOwnsCredentialsRefresh] is added to the attributes passed down so that a provider which would otherwise
     * pace or cache on its own resolves straight through instead - this instance is the lifecycle. The copy costs one
     * small allocation per source call, not per request. [CallerHasCachedCredentials] tells the source whether a
     * failure would leave this instance with credentials to fall back on.
     * [CallerRejectedAccessKeyId] names the cached credentials when a target service rejected them, so a source that
     * would return them unchanged obtains new ones. [CallerHasValidCachedCredentials] tells it whether those
     * credentials are still valid: cached, unexpired and not rejected.
     */
    private suspend fun fetch(attributes: Attributes, current: CacheEntry?): Credentials = source.resolve(
        attributes.toMutableAttributes().apply {
            set(CallerOwnsCredentialsRefresh, true)
            set(CallerHasCachedCredentials, current != null)
            set(CallerHasValidCachedCredentials, current != null && current.isValidAt(clock.now()))
            if (current != null && invalidation.isRejected(current.credentials)) {
                set(CallerRejectedAccessKeyId, current.credentials.accessKeyId)
            } else {
                remove(CallerRejectedAccessKeyId)
            }
        },
    )

    /**
     * Installs a freshly resolved credential, computing its policy and deadlines.
     *
     * The policy is always computed from the value being installed, never carried over from [previous]. This is the
     * invariant that makes a single cache safe in front of a chain whose composition can change between resolutions:
     * [CacheEntry.policy] describes [CacheEntry.credentials] and nothing else. A `ProfileCredentialsProvider`
     * re-reads the config file on every resolve, so consecutive refreshes through one cache can legitimately
     * produce credentials from different providers with different policies.
     *
     * A source that returns already-expired credentials while others are cached is treated as a failed refresh, not a
     * success — the credential-expiration-extension case, generalized from IMDS to every static-stability provider. So
     * is a source that returns credentials a target service rejected, including a rejection recorded while this refresh
     * was in flight.
     */
    private suspend fun install(fetched: Credentials, previous: CacheEntry?): CacheEntry {
        val policy = policyFor(fetched)
        val now = clock.now()

        // An already-expired response means the source is reachable but is no longer producing fresh credentials. For a
        // static-stability provider that counts as a failed refresh: the previously cached set is retained rather than
        // replaced by the expired one, and the backoff is applied, so the caller keeps signing with credentials that
        // were valid when they were issued.
        //
        // On a cold cache the expired response is the only entry there is, so it is installed like any other below and
        // returned. It is already past its mandatory deadline, so the next resolution refreshes, and the backoff applies
        // only if that refresh fails too.
        //
        // A provider outside that scope keeps the behavior it already had, and the response is installed and returned
        // like any other. Refusing to sign with a credential the source just handed back is not this layer's call to
        // make — whether the credential is still accepted is the target service's answer, and for these sources we have
        // no visibility into what that service is.
        val expired = fetched.expiration?.let { it <= now } == true
        if (policy.staticStability && expired && previous != null) {
            // Fall back to the previous entry, which keeps its own policy — it describes its own credentials.
            return keepCachedAfter(previous, "the credential source returned credentials that have already expired (expiration=${fetched.expiration})")
        }

        // Credentials without an expiration cannot follow the refresh windows or the backoff. Obtained that way on the
        // initial fetch they keep the existing behavior for their whole lifetime, but from a static-stability source
        // whose cached credentials do have one, such a response is an anomaly rather than a replacement: a failed
        // refresh. A source this feature does not govern keeps its existing behavior: a chain can legitimately move
        // from dated credentials to, say, long-term keys.
        // Decided by what the source returned for the cached credentials, not by the expiration a rejection gave them.
        if (policy.staticStability && fetched.expiration == null && previous != null && !previous.obtainedWithoutExpiration) {
            return keepCachedAfter(previous, "the credential source returned credentials without an expiration")
        }

        // Sources such as IMDS and container endpoints keep returning the same credentials until they rotate them, so
        // the refresh a rejection triggers can hand the rejected credentials straight back. Installing them would
        // count as a success and clear the backoff, and every rejected request would call the source again. It is a
        // failed refresh instead, and the rejection stays recorded, so the next refresh is checked too. A rejection
        // recorded while this refresh was in flight is honored the same way.
        if (previous != null && invalidation.isRejected(fetched)) {
            return keepCachedAfter(previous, "the credential source returned the credentials the target service rejected")
        }

        val entry = timing.entryFor(fetched, policy, now)
        if (policy.staticStability && expired) {
            coroutineContext.logger<ResilientCachingCredentialsProvider>().warn {
                "The credential source returned credentials that have already expired (expiration=${fetched.expiration}). " +
                    "No other credentials are cached, so the SDK will use these credentials and refresh them on the next " +
                    "request for credentials."
            }
        }
        state.value = entry
        completedRefreshes.incrementAndGet()
        errors.clear()
        // The installed credentials are none of the rejected ones, so every recorded rejection is now stale.
        invalidation.clear()
        coroutineContext.trace<ResilientCachingCredentialsProvider> {
            "refreshed credentials from ${fetched.providerName ?: "unknown provider"}; " +
                "expiration=${entry.expiresAt ?: "none"}, advisory=${entry.advisoryAt}, " +
                "mandatory=${entry.mandatoryAt ?: "none"}"
        }
        return entry
    }

    /**
     * The source answered, but with credentials that cannot replace [entry]: keep using what we have and back off, as
     * after any other failed refresh. [reason] says why the response was refused.
     */
    private suspend fun keepCachedAfter(entry: CacheEntry, reason: String): CacheEntry {
        val now = clock.now()
        val kept = expireIfRejected(entry, now)
        val backoff = jitter.refreshBackoff(backoffLifetime(kept, now))
        val updated = kept.withBackoff(now, backoff)
        state.value = updated
        completedRefreshes.incrementAndGet()
        coroutineContext.logger<ResilientCachingCredentialsProvider>().warn {
            "Credential refresh failed: $reason. The SDK will continue using cached credentials. " +
                "A refresh of these credentials will be attempted again after ${backoff.inWholeSeconds} seconds."
        }
        return updated
    }

    /**
     * A refresh failed for a recoverable reason: install the backoff, warn, and return the entry now cached.
     *
     * [withBackoff] is what keeps the refresh windows fixed across repeated failures; see its documentation. The
     * message wording is chosen so the text is comparable across AWS SDKs, and `ex` is passed to the logger so the
     * credential source's own error is included.
     */
    private suspend fun onRefreshFailed(entry: CacheEntry, ex: Throwable): CacheEntry {
        val now = clock.now()
        val kept = expireIfRejected(entry, now)
        val backoff = jitter.refreshBackoff(backoffLifetime(kept, now))
        val updated = kept.withBackoff(now, backoff)
        state.value = updated
        completedRefreshes.incrementAndGet()
        coroutineContext.logger<ResilientCachingCredentialsProvider>().warn(ex) {
            "Credential refresh failed: ${ex.message}. The SDK will continue using cached credentials. " +
                "A refresh of these credentials will be attempted again after ${backoff.inWholeSeconds} seconds."
        }
        return updated
    }

    /**
     * After a failed refresh, the cached credentials expire now if a target service rejected them. [invalidate] does
     * this itself when it can take the refresh lock; a rejection recorded while a refresh held the lock is applied
     * here, before the backoff is computed.
     */
    private fun expireIfRejected(entry: CacheEntry, now: Instant): CacheEntry = if (invalidation.isRejected(entry.credentials)) entry.withExpirationAt(now) else entry

    /**
     * The remaining lifetime the refresh backoff is computed from. Rejected credentials count as expired, so a refresh
     * that fails after an invalidation backs off as it would for expired credentials. For credentials with static
     * stability, dated or not, [CacheEntry.withExpirationAt] already makes that so; this also covers the credentials it
     * leaves unchanged.
     */
    private fun backoffLifetime(entry: CacheEntry, now: Instant): Duration = if (invalidation.isRejected(entry.credentials)) Duration.ZERO else entry.remainingLifetime(now)

    /** Whether the cached credentials still authorize requests: not past their expiration, and not rejected. */
    private fun CacheEntry.isValidAt(now: Instant): Boolean = !invalidation.isRejected(credentials) && (expiresAt == null || now < expiresAt)

    private fun staleOrThrow(entry: CacheEntry, cause: Throwable?): Credentials = entry.usableAt(clock.now()) ?: throw CredentialsProviderException(
        "Credential refresh failed and the cached credentials for " +
            "${entry.credentials.providerName ?: "an unknown provider"} are expired",
        cause,
    )

    /**
     * Records that a target service rejected [rejectedIdentity], so that the next resolution refreshes rather than
     * returning it again.
     *
     * By design this does **not** discard the credentials and does **not** bypass the refresh backoff — it upgrades
     * the next resolution to the mandatory path, which is still gated. It can shorten an active backoff: a backoff
     * installed while the credentials had lifetime left can last up to 10 minutes, so if more than 90 seconds of it
     * remain, it is redrawn as for expired credentials (60 to 90 seconds), to limit how long requests are signed with
     * credentials the service rejected. The cached credentials expire now ([CacheEntry.withExpirationAt]), so until a refresh
     * succeeds, what this cache returns is marked as expired.
     *
     * Recording the rejection never waits for the refresh lock. The expiration and the backoff are changed here only
     * when the lock is free. Otherwise the rejection stays recorded, and a refresh that holds the lock fails if it
     * returns the rejected credentials; if it fails for any reason, the cached credentials expire then. A call that holds
     * the lock but returns without refreshing leaves the expiration unchanged; the rejection still routes the next
     * resolution through the mandatory refresh path.
     *
     * The parameter stays [Identity] because [invalidate] is declared on `IdentityProvider`, whose implementors
     * include token providers that have no access key. Narrowing to [Credentials] is this cache's business, not
     * the interface's.
     */
    override suspend fun invalidate(rejectedIdentity: Identity) {
        if (closed.value) return
        val rejected = rejectedIdentity as? Credentials ?: return
        if (refreshLock.tryLock()) {
            try {
                // A rejection of credentials this cache no longer holds is stale: a refresh has already replaced
                // them. Recording it would make a later refresh that legitimately returns them count as failed.
                val current = state.value ?: return
                if (current.credentials.accessKeyId != rejected.accessKeyId) return
                invalidation.record(rejected)
                val now = clock.now()
                val expired = current.withExpirationAt(now)
                val allowedAt = expired.nextRefreshAllowedAt
                val updated = if (allowedAt != null && allowedAt > now + MAX_BACKOFF_AFTER_INVALIDATION) {
                    expired.withBackoff(now, jitter.refreshBackoff(Duration.ZERO))
                } else {
                    expired
                }
                state.value = updated
            } finally {
                refreshLock.unlock()
            }
        } else {
            // A refresh holds the lock. Record without waiting for it: it checks what it fetched against the recorded
            // rejections. Skipped when the cached credentials already have a different access key ID, so the
            // rejection is already stale.
            val current = state.value
            if (current == null || current.credentials.accessKeyId == rejected.accessKeyId) invalidation.record(rejected)
        }
        coroutineContext.trace<ResilientCachingCredentialsProvider> {
            "credentials were rejected by the target service; a refresh is due on the next resolution"
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        state.value = null
        errors.clear()
        invalidation.clear()
        source.closeIfCloseable()
    }

    override fun toString(): String = "${this.simpleClassName}: ${this.source}"
}

/**
 * The longest refresh backoff left in place when a target service rejects the cached credentials: the upper bound of
 * the backoff for credentials with no remaining lifetime.
 */
private val MAX_BACKOFF_AFTER_INVALIDATION = 90.seconds

/**
 * Caches and refreshes this provider's credentials with the standard AWS SDK credential refresh behavior: a refresh
 * ahead of expiration, continued use of the cached credentials when a refresh fails, a rate limit on refresh attempts
 * after a failure, and immediate propagation of a non-recoverable error.
 *
 * Use it for a credentials provider that doesn't cache its own credentials, such as `ProcessCredentialsProvider` or a
 * custom provider. The other AWS SDK for Kotlin credentials providers already cache and refresh their own, so wrapping
 * them isn't needed. Close the returned provider when you're done with it; that also closes this one.
 *
 * Which behavior applies depends on the credentials: credentials whose provider declares static stability, such as
 * the AWS SDK for Kotlin providers' credentials, keep being served after a failed refresh; credentials from other
 * providers are served only while they are valid.
 */
public fun CredentialsProvider.resilientlyCached(): CloseableCredentialsProvider = ResilientCachingCredentialsProvider(source = this)

/**
 * Wraps this provider in a [ResilientCachingCredentialsProvider], with refresh timing that can be configured. For the
 * SDK's own providers and tests; customers use the overload without parameters.
 */
@InternalApi
public fun CredentialsProvider.resilientlyCached(
    defaultLifetime: Duration = DEFAULT_CREDENTIALS_REFRESH_SECONDS.seconds,
    configuredAdvisoryWindow: Duration? = null,
    mandatoryRefreshWindow: Duration = 1.minutes,
    clock: Clock = Clock.System,
    jitter: RefreshJitter = RefreshJitter.Default,
): CredentialsProvider = ResilientCachingCredentialsProvider(
    source = this,
    defaultLifetime = defaultLifetime,
    configuredAdvisoryWindow = configuredAdvisoryWindow,
    mandatoryRefreshWindow = mandatoryRefreshWindow,
    clock = clock,
    jitter = jitter,
)

/**
 * Wraps this provider in a [ResilientCachingCredentialsProvider] unless it already implements the refresh
 * lifecycle, so that wrapping a provider twice does not produce two caches with independent state.
 */
@InternalApi
public fun CredentialsProvider.resilientlyCachedIfNeeded(): CredentialsProvider = if (this is RefreshAwareCredentialsProvider) this else resilientlyCached()
