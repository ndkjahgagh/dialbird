package com.dialbird.app

import com.dialbird.app.tvhome.TvHomeLiveExpiryPolicy
import com.dialbird.app.tvhome.TvPosterFileNaming
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class TvHomePosterNamingAndExpiryRearmTest {

    private val providerFileRe = Regex("^[a-f0-9]{64}\\.webp$")
    private val secretA = ByteArray(32) { it.toByte() }
    private val secretB = ByteArray(32) { (it * 7 + 3).toByte() }
    private val logo = "https://cdn.example.com/logos/espn.png"

    @Test
    fun posterFileName_isDeterministicForSameSecretAndUrl() {
        val first = TvPosterFileNaming.fileNameFor(secretA, logo)
        val second = TvPosterFileNaming.fileNameFor(secretA.copyOf(), logo)
        assertEquals(first, second)
        assertTrue(providerFileRe.matches(first))
    }

    @Test
    fun posterFileName_differsPerSecretAndPerUrl() {
        val a = TvPosterFileNaming.fileNameFor(secretA, logo)
        val b = TvPosterFileNaming.fileNameFor(secretB, logo)
        val otherUrl = TvPosterFileNaming.fileNameFor(secretA, "https://cdn.example.com/logos/cnn.png")
        assertNotEquals(a, b)
        assertNotEquals(a, otherUrl)
        assertTrue(providerFileRe.matches(b))
    }

    @Test
    fun posterFileName_isNotTheGuessableUnsaltedSha256() {
        val legacy = MessageDigest.getInstance("SHA-256")
            .digest(logo.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format("%02x", it) } + ".webp"
        assertNotEquals(legacy, TvPosterFileNaming.fileNameFor(secretA, logo))
    }

    @Test
    fun posterFileName_matchesKnownHmacSha256Vector() {
        // The name must be exactly hex(HMAC-SHA256(secret, cleanUrl)) + ".webp".
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secretA, "HmacSHA256"))
        val expected = mac.doFinal(logo.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format("%02x", it) } + ".webp"
        assertEquals(expected, TvPosterFileNaming.fileNameFor(secretA, logo))
    }

    @Test(expected = IllegalArgumentException::class)
    fun posterFileName_rejectsShortSecret() {
        TvPosterFileNaming.fileNameFor(ByteArray(8), logo)
    }

    @Test
    fun secret_roundTripsAndRejectsMalformedEncodings() {
        val fresh = TvPosterFileNaming.newSecret()
        assertEquals(TvPosterFileNaming.SECRET_BYTES, fresh.size)
        assertArrayEquals(fresh, TvPosterFileNaming.decodeSecret(TvPosterFileNaming.encodeSecret(fresh)))
        assertFalse(TvPosterFileNaming.newSecret().contentEquals(fresh))
        assertNull(TvPosterFileNaming.decodeSecret(null))
        assertNull(TvPosterFileNaming.decodeSecret(""))
        assertNull(TvPosterFileNaming.decodeSecret("abc"))
        assertNull(TvPosterFileNaming.decodeSecret("zz".repeat(32)))
        assertNull(TvPosterFileNaming.decodeSecret("ab".repeat(8)))
    }

    @Test
    fun rekeyPurge_removesLegacyPostersButKeepsFallbackBanner() {
        val legacy = "a".repeat(64) + ".webp"
        val tmp = "b".repeat(64) + ".webp.tmp"
        val purge = TvPosterFileNaming.namesToPurgeOnRekey(
            listOf(legacy, "fallback_banner.webp", "fallback_banner_12345.tmp", tmp),
        )
        assertEquals(listOf(legacy, tmp), purge)
    }

    @Test
    fun expiryPlan_pastDueCardsAreExpiredAndFutureOnesRearmed() {
        val now = 1_000_000L
        val stored = mapOf(
            "game:past" to now - 10_000L,
            "game:boundary" to now,
            "game:soon" to now + 5_000L,
            "game:later" to now + 600_000L,
        )
        val plan = TvHomeLiveExpiryPolicy.plan(stored, now)
        assertEquals(setOf("game:past", "game:boundary"), plan.expired)
        assertEquals(setOf("game:soon", "game:later"), plan.remaining.keys)
        // Earliest remaining is within the minimum delay, so it is pushed out to now + 60s.
        assertEquals(now + TvHomeLiveExpiryPolicy.MIN_RESCHEDULE_DELAY_MS, plan.nextTriggerAtMs)
    }

    @Test
    fun expiryPlan_futureOnlyRearmsAtEarliestExpiry() {
        val now = 1_000_000L
        val plan = TvHomeLiveExpiryPolicy.plan(mapOf("a" to now + 900_000L, "b" to now + 300_000L), now)
        assertTrue(plan.expired.isEmpty())
        assertEquals(now + 300_000L, plan.nextTriggerAtMs)
    }

    @Test
    fun expiryPlan_allPastDueOrEmptyCancelsAlarm() {
        val now = 1_000_000L
        val allPast = TvHomeLiveExpiryPolicy.plan(mapOf("a" to now - 1L, "b" to 0L), now)
        assertEquals(setOf("a", "b"), allPast.expired)
        assertTrue(allPast.remaining.isEmpty())
        assertNull(allPast.nextTriggerAtMs)
        val empty = TvHomeLiveExpiryPolicy.plan(emptyMap(), now)
        assertTrue(empty.expired.isEmpty())
        assertNull(empty.nextTriggerAtMs)
    }

    @Test
    fun pruneRetriesFailedLookupsAndPartialDeletesWithoutResurrectingExpiredCards() {
        val now = 999L
        val stored = mapOf("gone" to 2L, "partial" to 3L, "future" to 80_000L)
        val plan = TvHomeLiveExpiryPolicy.plan(stored, now)
        val failed = TvHomeLiveExpiryPolicy.prune(stored, plan, null) { error("No snapshot") }
        assertEquals(stored, failed.remaining)
        val partial = TvHomeLiveExpiryPolicy.prune(stored, plan, mapOf("partial" to listOf(5L, 6L))) { it == 5L }
        assertEquals(mapOf("partial" to 3L, "future" to 80_000L), partial.remaining)
        assertEquals(1, partial.deleted)
        assertEquals(now + TvHomeLiveExpiryPolicy.MIN_RESCHEDULE_DELAY_MS, TvHomeLiveExpiryPolicy.nextTriggerAt(partial.remaining, now))
    }

    @Test
    fun rearmActions_onlyBootAndPackageReplaced() {
        assertTrue(TvHomeLiveExpiryPolicy.isRearmAction("android.intent.action.BOOT_COMPLETED"))
        assertTrue(TvHomeLiveExpiryPolicy.isRearmAction("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(TvHomeLiveExpiryPolicy.isRearmAction("com.dialbird.app.action.PRUNE_TV_HOME_LIVE"))
        assertFalse(TvHomeLiveExpiryPolicy.isRearmAction(null))
    }
}
