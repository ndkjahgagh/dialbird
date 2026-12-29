package com.dialbird.app

import android.app.Activity
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.InetAddress
import javax.xml.parsers.DocumentBuilderFactory

/** The stream URL (with Xtream login) may only reach another app after the one-time disclosure. */
class ExternalPlayerDisclosureGateTest {
    @get:Rule
    val globalState = DialbirdGlobalStateRule()
    @Test
    fun launchIsRefusedUntilDisclosureAcknowledged() {
        assertEquals(ExternalPlayerLauncher.Result.DISCLOSURE_REQUIRED, ExternalPlayerLauncher.disclosureGate(acknowledged = false))
        assertNull(ExternalPlayerLauncher.disclosureGate(acknowledged = true))
        val prefs = com.dialbird.app.testing.InMemorySharedPreferences()
        var launched = false
        val host = object : Activity(), ExternalPlayerLauncher.ExternalPlayerResultHost {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences = prefs
            override fun startActivity(intent: android.content.Intent) { launched = true }
            override fun launchExternalPlayerForResult(intent: android.content.Intent): Boolean {
                launched = true
                return true
            }
        }
        val result = ExternalPlayerLauncher.launchExternalPlayer(
            host,
            ResolvedPlaybackRequest(url = "https://media.example.invalid/stream.ts", userAgent = "Dialbird"),
            title = "Fixture",
        )
        assertEquals(ExternalPlayerLauncher.Result.DISCLOSURE_REQUIRED, result)
        assertFalse(launched)
    }

    @Test
    fun refusalCarriesUserVisibleMessage() {
        assertNull(ExternalPlayerLauncher.Result.LAUNCHED.messageRes)
        for (res in ExternalPlayerLauncher.Result.entries) {
            if (res == ExternalPlayerLauncher.Result.LAUNCHED) continue
            val msgId = res.messageRes
            assertNotNull("Expected messageRes for $res", msgId)
            assertNotEquals("Expected non-zero string res for $res", 0, msgId!!)
        }
    }

    @Test
    fun launcherValidatesDestinationMatrixAcrossSchemesCredentialsAndDnsZones() {
        // DialbirdStore.acknowledgeExternalPlayerWarning() persists PREF_DISCLOSURE_ACK in "dialbird_prefs".
        assertEquals("external_player_warning_ack", ExternalPlayerLauncher.PREF_DISCLOSURE_ACK)
        assertEquals(
            ExternalPlayerLauncher.Result.INVALID_STREAM,
            ExternalPlayerLauncher.validateDestination(
                ResolvedPlaybackRequest(url = "file:///tmp/secret.ts", userAgent = "Dialbird/3.4.0"),
            ),
        )
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        assertEquals(
            ExternalPlayerLauncher.Result.INSECURE_CREDENTIALS,
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(
                    url = "http://cdn.example.com/live.ts",
                    userAgent = "Dialbird/3.4.0",
                    headers = mapOf("Authorization" to "Bearer secret-token"),
                ),
                dnsLookup = { arrayOf(InetAddress.getByName("93.184.216.34")) },
            ),
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0"),
                dnsLookup = { arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) },
            ),
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0", allowPrivateLan = true),
                dnsLookup = { arrayOf(InetAddress.getByName("169.254.169.254")) },
            ),
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0", allowPrivateLan = false),
                dnsLookup = { arrayOf(InetAddress.getByName("192.168.1.50")) },
            ),
        )
        assertNull(
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0", allowPrivateLan = true),
                dnsLookup = { arrayOf(InetAddress.getByName("192.168.1.50")) },
            ),
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0"),
                dnsLookup = { emptyArray() },
            ),
        )
        assertNull(
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0"),
                dnsLookup = { arrayOf(InetAddress.getByName("93.184.216.34")) },
            ),
        )
    }

    @Test
    fun parseResultExtrasGatesResultCodeErrorsAndCompletionThreshold() {
        val okProgress = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_OK,
            endBy = "user",
            positionRaw = 42_000L,
            durationRaw = 120_000L,
        )
        assertNotNull(okProgress)
        assertEquals(42_000L, okProgress!!.positionMs)
        assertEquals(120_000L, okProgress.durationMs)
        assertFalse(okProgress.completed)

        val completedByThreshold = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_OK,
            endBy = "user",
            positionRaw = 96_000L,
            durationRaw = 100_000L,
        )
        assertFalse(completedByThreshold!!.completed)
        assertEquals(96_000L, completedByThreshold.positionMs)

        // Explicit playback_completion signal marks the item completed and clamps positionMs to durationMs.
        val completedExplicitly = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_OK,
            endBy = "playback_completion",
            positionRaw = 98_000L,
            durationRaw = 100_000L,
        )
        assertNotNull(completedExplicitly)
        assertTrue(completedExplicitly!!.completed)
        assertEquals(100_000L, completedExplicitly.positionMs)
        assertEquals(100_000L, completedExplicitly.durationMs)

        // VLC returns RESULT_CANCELED with genuine positive progress; zero/missing position must be rejected.
        val vlcCanceled = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_CANCELED,
            endBy = "user",
            positionRaw = 30_000L,
            durationRaw = 120_000L,
        )
        assertEquals(30_000L, vlcCanceled?.positionMs)
        assertNull(ExternalPlayerLauncher.parseResultExtras(Activity.RESULT_CANCELED, "user", 0L, 120_000L))
        assertNull(ExternalPlayerLauncher.parseResultExtras(Activity.RESULT_CANCELED, null, null, 120_000L))

        // Error / abort / unknown resultCode are always discarded
        assertNull(ExternalPlayerLauncher.parseResultExtras(Activity.RESULT_OK, "error", 30_000L, 120_000L))
        assertNull(ExternalPlayerLauncher.parseResultExtras(Activity.RESULT_OK, "failed", 30_000L, 120_000L))
        assertNull(ExternalPlayerLauncher.parseResultExtras(Activity.RESULT_OK, "abort", 30_000L, 120_000L))
        assertNull(ExternalPlayerLauncher.parseResultExtras(42, "user", 30_000L, 120_000L))
    }

    @Test
    fun manifestQueriesUseOneDataElementPerIntentForHttpAndHttpsVideo() {
        val appDir = DialbirdGlobalStateRule.resolveAppDir()
        val manifestFile = File(appDir, "src/main/AndroidManifest.xml")
        assertTrue("Expected manifest at ${manifestFile.path}", manifestFile.isFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val queriesNodes = doc.documentElement.getElementsByTagName("queries")
        assertEquals(1, queriesNodes.length)
        val intents = (queriesNodes.item(0) as org.w3c.dom.Element).getElementsByTagName("intent")
        assertTrue("Expected at least 3 <queries>/<intent> entries", intents.length >= 3)

        val viewVideoSchemes = mutableSetOf<String>()
        val forbiddenAttrs = listOf("port", "path", "pathPrefix", "pathPattern", "pathSuffix", "pathAdvancedPattern")
        for (i in 0 until intents.length) {
            val intentEl = intents.item(i) as org.w3c.dom.Element
            val actions = intentEl.getElementsByTagName("action")
            assertEquals("Each <queries>/<intent> must have exactly 1 <action>", 1, actions.length)
            val actionName = (actions.item(0) as org.w3c.dom.Element).getAttributeNS(androidNs, "name")
            val dataNodes = intentEl.getElementsByTagName("data")
            assertTrue("Android allows at most 1 <data> element per <queries>/<intent>", dataNodes.length <= 1)
            if (dataNodes.length == 1) {
                val dataEl = dataNodes.item(0) as org.w3c.dom.Element
                for (attr in forbiddenAttrs) {
                    assertFalse("Forbidden <queries>/<data android:$attr>", dataEl.hasAttributeNS(androidNs, attr))
                }
                if (actionName == "android.intent.action.VIEW" &&
                    dataEl.getAttributeNS(androidNs, "mimeType") == "video/*"
                ) {
                    val scheme = dataEl.getAttributeNS(androidNs, "scheme")
                    if (scheme.isNotBlank()) viewVideoSchemes += scheme
                }
            }
        }
        assertEquals(setOf("http", "https"), viewVideoSchemes)
    }
}
