package io.github.kikin81.atproto.oauth

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How long a [DpopAuthProvider] waits before it tries to refresh again, after
 * a refresh failed without ending the session.
 *
 * Every request answered 401 asks for a refresh. While the token endpoint
 * keeps failing (the server is down, a backend in front of it is unreachable,
 * the client is no longer allowed to refresh this way), one screen's worth of
 * requests would otherwise send one token request each. During the cooldown
 * they fail at once with [OAuthRefreshFailedException] instead.
 *
 * The first failure is followed by [initial]. Each further failure in a row
 * doubles the wait, up to [max]. A refresh that succeeds starts it over.
 *
 * @param initial The wait after a first failure. [Duration.ZERO] means no
 *   cooldown at all: every request answered 401 tries a refresh.
 * @param max The longest wait, however many failures there have been in a row.
 *   This is also the longest that requests keep failing after the token
 *   endpoint has recovered. Must not be shorter than [initial].
 * @param timeSource Measures the wait. Replace it in tests to move time by hand.
 */
class RefreshCooldown(
    internal val initial: Duration = 2.seconds,
    internal val max: Duration = 30.seconds,
    internal val timeSource: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(!initial.isNegative()) { "initial must not be negative, was $initial" }
        require(max >= initial) { "max ($max) must not be shorter than initial ($initial)" }
    }

    /** The wait that follows [consecutiveFailures] failed attempts in a row (at least one). */
    internal fun after(consecutiveFailures: Int): Duration {
        // Past this many doublings any wait of a nanosecond or more is over a
        // century, and the shift below would overflow.
        val doublings = (consecutiveFailures - 1).coerceIn(0, MAX_DOUBLINGS)
        return (initial * (1L shl doublings).toDouble()).coerceAtMost(max)
    }

    companion object {
        /** No cooldown: every request answered 401 tries a refresh, as before this existed. */
        val None: RefreshCooldown = RefreshCooldown(initial = Duration.ZERO, max = Duration.ZERO)
    }
}

private const val MAX_DOUBLINGS = 32
