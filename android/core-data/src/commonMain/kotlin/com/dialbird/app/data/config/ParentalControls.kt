package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.ChannelFeedKeys
import com.dialbird.app.data.platformElapsedRealtimeMs
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

interface ParentalUserMessageException

class ParentalLockoutException(message: String) :
    IllegalStateException(message),
    ParentalUserMessageException

class ParentalPinFormatException(message: String) :
    IllegalArgumentException(message),
    ParentalUserMessageException

data class ParentRules(
    val enabled: Boolean = false,
    val unlocked: Boolean = false,
    val channels: Set<String> = emptySet(),
    val groups: Set<String> = emptySet(),
    val lockReplays: Boolean = false,
    val blockAdult: Boolean = false,
    val maxRating: String? = null,
) {
    val restricted get() = enabled && !unlocked
    val hasRatingCeiling: Boolean get() = restricted && !maxRating.isNullOrBlank()

    // P18: Memoized immutable lookup tables and bounded per-group adult regex cache so 40k-channel
    // restricted projections avoid repeated string concatenations, linear group scans, and regex finds.
    private val foldedGroups: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (groups.isEmpty()) emptySet() else groups.mapTo(HashSet(groups.size * 2)) { it.trim().lowercase() }
    }
    private val feedIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (channels.isEmpty()) emptySet()
        else channels.mapNotNullTo(HashSet()) { if (it.startsWith(FEED_LOCK_PREFIX)) it.removePrefix(FEED_LOCK_PREFIX) else null }
    }
    private val exactFeedIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (channels.isEmpty()) emptySet()
        else channels.mapNotNullTo(HashSet()) { if (it.startsWith(EXACT_FEED_LOCK_PREFIX)) it.removePrefix(EXACT_FEED_LOCK_PREFIX) else null }
    }
    private val adultCacheLock = SynchronizedObject()
    private val adultGroupCache = HashMap<String, Boolean>()

    internal fun isAdultGroupCached(raw: String): Boolean {
        if (raw.isBlank()) return false
        synchronized(adultCacheLock) {
            adultGroupCache[raw]?.let { return it }
        }
        val match = ParentalGate.isAdultCategory(raw)
        synchronized(adultCacheLock) {
            if (adultGroupCache.size < MAX_ADULT_GROUP_CACHE_ENTRIES) {
                adultGroupCache[raw] = match
            }
        }
        return match
    }

    fun blocks(id: String, group: String, identity: String): Boolean {
        if (!restricted) return false
        if (id in channels ||
            isFeedLocked(identity) ||
            (group.isNotBlank() && foldedGroups.isNotEmpty() && group.trim().lowercase() in foldedGroups)
        ) {
            return true
        }
        return blockAdult && isAdultGroupCached(group)
    }

    /** A legacy unsuffixed `feed:` lock covers every country's copy of that feed; `efeed:` matches only the exact key (P06-01). */
    private fun isFeedLocked(identity: String): Boolean {
        if (identity.isEmpty() || (feedIds.isEmpty() && exactFeedIds.isEmpty())) return false
        if (identity in exactFeedIds || identity in feedIds) return true
        val unsuffixed = ChannelFeedKeys.withoutRegion(identity) ?: return false
        return unsuffixed in feedIds
    }

    /** Lock state shown for [channel]; [idsByCanonicalKey] lists the catalog's channel IDs per canonical key. */
    fun isChannelLocked(channel: ChannelEntity, idsByCanonicalKey: Map<String, Set<String>>): Boolean {
        if (channel.channelId in channels || isFeedLocked(channel.canonicalKey)) return true
        if ((feedIds.isNotEmpty() || exactFeedIds.isNotEmpty()) && isLegacyFeedLocked(channel)) return true
        return channel.canonicalKey.isNotEmpty() && idsByCanonicalKey[channel.canonicalKey].orEmpty().any { it in channels }
    }

    private fun isLegacyFeedLocked(channel: ChannelEntity): Boolean {
        val prev = ChannelFeedKeys.previousCanonicalKey(channel)
        return prev != channel.canonicalKey && isFeedLocked(prev)
    }

    /**
     * Adds or clears the lock on [channel] and its copies. Clearing a lock stored without a country suffix
     * must not silently open another country's station, so the other feeds it covered get their own locks.
     */
    fun toggleChannelLock(channel: ChannelEntity, idsByCanonicalKey: Map<String, Set<String>>): ParentRules {
        val key = channel.canonicalKey
        if (!isChannelLocked(channel, idsByCanonicalKey)) {
            val added = if (key.isEmpty()) {
                setOf(channel.channelId)
            } else {
                // P06-01: Write exact-feed prefix for untagged stations so locking untagged never locks UK/IE copies.
                val prefix = if (ChannelFeedKeys.withoutRegion(key) == null) EXACT_FEED_LOCK_PREFIX else FEED_LOCK_PREFIX
                setOf(prefix + key, channel.channelId)
            }
            return copy(channels = channels + added)
        }
        val next = channels.toMutableSet()
        next.remove(channel.channelId)
        val keysToClear = LinkedHashSet<String>()
        if (key.isNotEmpty()) {
            keysToClear.add(key)
            next.removeAll(idsByCanonicalKey[key].orEmpty())
        }
        if (feedIds.isNotEmpty() || exactFeedIds.isNotEmpty()) {
            val prev = ChannelFeedKeys.previousCanonicalKey(channel)
            if (prev.isNotEmpty() && prev != key) keysToClear.add(prev)
        }
        for (clearKey in keysToClear) {
            next.remove(FEED_LOCK_PREFIX + clearKey)
            next.remove(EXACT_FEED_LOCK_PREFIX + clearKey)
            val unsuffixed = ChannelFeedKeys.withoutRegion(clearKey)
            val shared = unsuffixed ?: clearKey
            if (shared in feedIds) {
                next.remove(FEED_LOCK_PREFIX + shared)
                for ((otherKey, ids) in idsByCanonicalKey) {
                    if (otherKey == clearKey || otherKey == key) continue
                    if (otherKey == shared) {
                        // Restoring the unsuffixed lock would lock this channel again.
                        next.addAll(ids)
                    } else if (ChannelFeedKeys.withoutRegion(otherKey) == shared) {
                        // P06-01: Always preserve every other regional feed covered by a legacy unsuffixed lock.
                        next.add(FEED_LOCK_PREFIX + otherKey)
                    }
                }
            }
        }
        return copy(channels = next)
    }

    fun allows(channel: ChannelEntity): Boolean {
        if (blocks(channel.channelId, channel.bucket, channel.canonicalKey)) return false
        if (restricted && (feedIds.isNotEmpty() || exactFeedIds.isNotEmpty()) && isLegacyFeedLocked(channel)) {
            return false
        }
        if (restricted && blockAdult &&
            (channel.isAdult || isAdultGroupCached(channel.rawGroup) || ParentalGate.isAdultCategory(channel.title))
        ) {
            return false
        }
        return true
    }

    companion object {
        private const val MAX_ADULT_GROUP_CACHE_ENTRIES = 4096
        private const val FEED_LOCK_PREFIX = "feed:"
        private const val EXACT_FEED_LOCK_PREFIX = "efeed:"
    }
}

data class LockoutEvaluation(
    val waitMs: Long,
    val sameBoot: Boolean,
    val shouldUpdateElapsedAnchor: Boolean,
    val shouldClearExpired: Boolean,
)

/**
 * Shared monotonic + wall-clock PIN lockout evaluator used by [ParentalControls] and
 * `ProfileController` so boot-reset (`boot < 0`) edge cases never resurrect stale lockouts.
 */
object ParentalLockoutPolicy {
    fun evaluateLockout(
        nowMs: Long,
        uptimeMs: Long,
        boot: Int,
        retryEndElapsedMs: Long,
        storedRetryBoot: Int,
        retryWallMs: Long,
        activeLockoutMs: Long,
    ): LockoutEvaluation {
        val wallWait = if (retryWallMs > 0L) (retryWallMs - nowMs).coerceIn(0L, activeLockoutMs) else 0L
        // A boot token can be missing or reused after power loss. Reject a monotonic
        // deadline that would put the start of this lockout in the future.
        val sameBoot = retryEndElapsedMs > 0L && storedRetryBoot == boot && uptimeMs >= 0L &&
            (retryEndElapsedMs - uptimeMs) <= activeLockoutMs
        val waitMs = when {
            retryEndElapsedMs <= 0L -> wallWait
            sameBoot -> (retryEndElapsedMs - uptimeMs).coerceIn(0L, activeLockoutMs)
            else -> {
                val boundedUptime = uptimeMs.coerceAtLeast(0L)
                minOf(wallWait, (activeLockoutMs - boundedUptime).coerceAtLeast(0L))
            }
        }
        return LockoutEvaluation(
            waitMs = waitMs,
            sameBoot = sameBoot,
            shouldUpdateElapsedAnchor = waitMs > 0L && (retryEndElapsedMs <= 0L || !sameBoot),
            shouldClearExpired = waitMs <= 0L && (retryEndElapsedMs != 0L || retryWallMs != 0L),
        )
    }
}

interface ParentalControlsMessageResolver {
    fun alreadyEnabled(): String
    fun pinDigitRequirement(): String
    fun tryAgainSeconds(seconds: Int): String
}

object DefaultParentalMessageResolver : ParentalControlsMessageResolver {
    override fun alreadyEnabled(): String = "Parental Controls is already enabled. Verify or disable the existing PIN first."
    override fun pinDigitRequirement(): String = "PIN must be 4 to 8 digits"
    override fun tryAgainSeconds(seconds: Int): String =
        if (seconds == 1) "Try again in 1 second" else "Try again in $seconds seconds"
}

class ParentalControls(
    private val prefs: PreferencesStore,
    private val elapsed: () -> Long = ::platformElapsedRealtimeMs,
    private val wall: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val bootCount: () -> Int = { defaultBootCountProvider?.invoke() ?: -1 },
    private val messageResolver: ParentalControlsMessageResolver = DefaultParentalMessageResolver,
) {
    private val lock = SynchronizedObject()
    private val verifyLock = SynchronizedObject()

    fun rules(unlocked: Boolean = false): ParentRules = synchronized(lock) {
        ParentRules(
            enabled = prefs.contains("verifier"),
            unlocked = unlocked,
            channels = prefs.getStringSet("channels", emptySet()).toSet(),
            groups = prefs.getStringSet("groups", emptySet()).toSet(),
            lockReplays = prefs.getBoolean("replays", false),
            blockAdult = prefs.getBoolean("blockAdult", false),
            maxRating = prefs.getString("maxRating", null)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    fun setPin(pin: String) {
        if (!PIN_RE.matches(pin)) {
            throw ParentalPinFormatException(messageResolver.pinDigitRequirement())
        }
        synchronized(verifyLock) {
            val alreadyEnabled = synchronized(lock) { prefs.contains("verifier") }
            if (alreadyEnabled) {
                throw ParentalLockoutException(messageResolver.alreadyEnabled())
            }
            val salt = PlatformCrypto.randomBytes(16)
            val derived = derive(pin, salt)
            synchronized(lock) {
                if (prefs.contains("verifier")) {
                    throw ParentalLockoutException(messageResolver.alreadyEnabled())
                }
                check(
                    prefs.edit(commit = true) {
                        putString("salt", encode(salt))
                        putString("verifier", encode(derived))
                        remove("attempts")
                        remove("retry")
                        remove("retryElapsed")
                        remove("retryBoot")
                        remove("lockoutLevel")
                        remove("lockoutDurationMs")
                    },
                )
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun verify(pin: String): Boolean = synchronized(verifyLock) {
        val snapshot = synchronized(lock) {
            val now = wall()
            val uptime = elapsed()
            val boot = bootCount()
            val retryEnd = prefs.getLong("retryElapsed", 0L)
            val storedRetryBoot = prefs.getInt("retryBoot", -2)
            val activeLockoutMs = prefs.getLong("lockoutDurationMs", LOCKOUT_DURATIONS_MS[0])
                .coerceIn(LOCKOUT_DURATIONS_MS[0], MAX_LOCKOUT_MS)
            val retryWall = prefs.getLong("retry", 0L)
            val eval = ParentalLockoutPolicy.evaluateLockout(
                nowMs = now,
                uptimeMs = uptime,
                boot = boot,
                retryEndElapsedMs = retryEnd,
                storedRetryBoot = storedRetryBoot,
                retryWallMs = retryWall,
                activeLockoutMs = activeLockoutMs,
            )
            val wait = eval.waitMs
            if (wait > 0L) {
                if (eval.shouldUpdateElapsedAnchor) {
                    val boundedEnd = (uptime + wait).coerceAtLeast(1L)
                    check(
                        prefs.edit(commit = true) {
                            putLong("retryElapsed", boundedEnd)
                            putInt("retryBoot", boot)
                        },
                    )
                }
                val secs = ((wait + 999L) / 1000L).toInt().coerceAtLeast(1)
                throw ParentalLockoutException(messageResolver.tryAgainSeconds(secs))
            } else if (eval.shouldClearExpired) {
                check(
                    prefs.edit(commit = true) {
                        putLong("retryElapsed", 0L)
                        putLong("retry", 0L)
                        putInt("retryBoot", boot)
                    },
                )
            }
            val salt = prefs.getString("salt", null) ?: return@synchronized null
            val hash = prefs.getString("verifier", null) ?: return@synchronized null
            val saltBytes = runCatching { Base64.Default.decode(salt) }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: return@synchronized null
            val hashBytes = runCatching { Base64.Default.decode(hash) }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: return@synchronized null
            VerifySnapshot(saltBytes = saltBytes, hashBytes = hashBytes)
        } ?: return@synchronized false

        // Execute 210k PBKDF2 rounds outside `lock` so UI/background callers reading `rules()` or
        // `lockoutRemainingSeconds()` never block on CPU-bound key derivation (P2-23), while `verifyLock`
        // keeps attempt counting strictly serialized against concurrent brute-force races.
        val matches = PIN_RE.matches(pin) && PlatformCrypto.constantTimeEquals(
            snapshot.hashBytes,
            derive(pin, snapshot.saltBytes),
        )

        synchronized(lock) {
            val now = wall()
            val uptime = elapsed()
            val boot = bootCount()
            if (matches) {
                check(
                    prefs.edit(commit = true) {
                        putInt("attempts", 0)
                        putInt("lockoutLevel", 0)
                        putLong("lockoutDurationMs", 0L)
                        putLong("retry", 0L)
                        putLong("retryElapsed", 0L)
                        putInt("retryBoot", boot)
                    },
                )
                return@synchronized true
            }
            val count = prefs.getInt("attempts", 0) + 1
            if (count >= 5) {
                val nextLevel = (prefs.getInt("lockoutLevel", 0).coerceAtLeast(0) + 1).coerceAtMost(LOCKOUT_DURATIONS_MS.size)
                val durationMs = LOCKOUT_DURATIONS_MS[nextLevel - 1]
                check(
                    prefs.edit(commit = true) {
                        putInt("attempts", 0)
                        putInt("lockoutLevel", nextLevel)
                        putLong("lockoutDurationMs", durationMs)
                        putLong("retry", now + durationMs)
                        putLong("retryElapsed", uptime + durationMs)
                        putInt("retryBoot", boot)
                    },
                )
            } else {
                check(
                    prefs.edit(commit = true) {
                        putInt("attempts", count)
                        putLong("retry", 0L)
                        putLong("retryElapsed", 0L)
                        putInt("retryBoot", boot)
                    },
                )
            }
            false
        }
    }

    private class VerifySnapshot(
        val saltBytes: ByteArray,
        val hashBytes: ByteArray,
    )

    /**
     * Seconds until [verify] accepts another attempt, or null when it is not locked out. Read-only: never
     * changes the attempt counter or the lockout anchors (UI countdowns only).
     */
    fun lockoutRemainingSeconds(): Int? = synchronized(lock) {
        val eval = ParentalLockoutPolicy.evaluateLockout(
            nowMs = wall(),
            uptimeMs = elapsed(),
            boot = bootCount(),
            retryEndElapsedMs = prefs.getLong("retryElapsed", 0L),
            storedRetryBoot = prefs.getInt("retryBoot", -2),
            retryWallMs = prefs.getLong("retry", 0L),
            activeLockoutMs = prefs.getLong("lockoutDurationMs", LOCKOUT_DURATIONS_MS[0])
                .coerceIn(LOCKOUT_DURATIONS_MS[0], MAX_LOCKOUT_MS),
        )
        if (eval.waitMs > 0L) ((eval.waitMs + 999L) / 1000L).toInt().coerceAtLeast(1) else null
    }

    fun save(rules: ParentRules) = synchronized(lock) {
        check(
            prefs.edit(commit = true) {
                putStringSet("channels", rules.channels)
                putStringSet("groups", rules.groups)
                putBoolean("replays", rules.lockReplays)
                putBoolean("blockAdult", rules.blockAdult)
                val cleanRating = rules.maxRating?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanRating != null) putString("maxRating", cleanRating) else remove("maxRating")
            },
        )
    }

    /**
     * D-43: true when the platform store failed closed (desktop: a DPAPI-sealed parental store that is
     * missing, unreadable or was modified), so no PIN can match until the store is reset.
     */
    fun integrityFailed(): Boolean = synchronized(lock) {
        prefs.getString("verifier", null) == INTEGRITY_FAILED_VERIFIER
    }

    fun disable() = synchronized(lock) {
        // H56: Remove only ParentalControls' own keys rather than calling clear() so shared prefs stores
        // (e.g., Apple UserDefaults if ever passed directly) never lose unrelated app preferences.
        check(
            prefs.edit(commit = true) {
                remove("salt")
                remove("verifier")
                remove("channels")
                remove("groups")
                remove("replays")
                remove("blockAdult")
                remove("maxRating")
                remove("attempts")
                remove("lockoutLevel")
                remove("lockoutDurationMs")
                remove("retry")
                remove("retryElapsed")
                remove("retryBoot")
            },
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun encode(data: ByteArray): String = Base64.Default.encode(data)

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val chars = pin.toCharArray()
        return try {
            PlatformCrypto.pbkdf2HmacSha256(chars, salt, 210_000, 256)
        } finally {
            chars.fill('\u0000')
        }
    }

    companion object {
        /**
         * Optional process-wide OS boot-counter hook registered by platform hosts (Android/Desktop/Apple)
         * so [ParentalControls] instances constructed with the default `bootCount` argument also bind
         * monotonic lockout anchors to the host OS boot count.
         */
        @kotlin.concurrent.Volatile
        var defaultBootCountProvider: (() -> Int)? = null

        /** Sentinel verifier a fail-closed store reports; it never matches a PIN (there is no salt). */
        const val INTEGRITY_FAILED_VERIFIER = "!parental-store-integrity-failed"
        private val PIN_RE = Regex("[0-9]{4,8}")
        private val LOCKOUT_DURATIONS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)
        private val MAX_LOCKOUT_MS = LOCKOUT_DURATIONS_MS.last()

        private val LEGACY_STRING_KEYS = listOf("salt", "verifier", "maxRating")
        private val LEGACY_STRING_SET_KEYS = listOf("channels", "groups")
        private val LEGACY_BOOLEAN_KEYS = listOf("replays", "blockAdult")
        private val LEGACY_INT_KEYS = listOf("attempts", "lockoutLevel", "retryBoot")
        private val LEGACY_LONG_KEYS = listOf("lockoutDurationMs", "retry", "retryElapsed")
        private val ALL_PARENTAL_KEYS =
            LEGACY_STRING_KEYS + LEGACY_STRING_SET_KEYS + LEGACY_BOOLEAN_KEYS + LEGACY_INT_KEYS + LEGACY_LONG_KEYS

        /**
         * One-time migration moving all persisted parental-control keys out of a shared app [PreferencesStore]
         * into a dedicated isolated [PreferencesStore] so [disable]'s `clear()` can never erase unrelated app
         * settings (C01). Commits to [to] first before removing only the known parental keys from [from].
         */
        fun migrateLegacyKeys(from: PreferencesStore, to: PreferencesStore): Boolean {
            if (from === to) return false
            if (to.contains("verifier") || to.contains("salt")) return false
            val hasAnyLegacyKey = ALL_PARENTAL_KEYS.any { from.contains(it) }
            if (!hasAnyLegacyKey) return false

            check(
                to.edit(commit = true) {
                    for (key in LEGACY_STRING_KEYS) {
                        if (from.contains(key)) {
                            val value = from.getString(key, null)
                            if (value != null) putString(key, value)
                        }
                    }
                    for (key in LEGACY_STRING_SET_KEYS) {
                        if (from.contains(key)) {
                            putStringSet(key, from.getStringSet(key, emptySet()))
                        }
                    }
                    for (key in LEGACY_BOOLEAN_KEYS) {
                        if (from.contains(key)) {
                            putBoolean(key, from.getBoolean(key, false))
                        }
                    }
                    for (key in LEGACY_INT_KEYS) {
                        if (from.contains(key)) {
                            putInt(key, from.getInt(key, 0))
                        }
                    }
                    for (key in LEGACY_LONG_KEYS) {
                        if (from.contains(key)) {
                            putLong(key, from.getLong(key, 0L))
                        }
                    }
                },
            )
            check(
                from.edit(commit = true) {
                    for (key in ALL_PARENTAL_KEYS) {
                        if (from.contains(key)) remove(key)
                    }
                },
            )
            return true
        }
    }
}
