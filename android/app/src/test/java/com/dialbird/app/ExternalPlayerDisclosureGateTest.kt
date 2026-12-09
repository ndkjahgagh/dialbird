package com.dialbird.app

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.ExternalPlayerLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import javax.xml.parsers.DocumentBuilderFactory

/** The stream URL (with Xtream login) may only reach another app after the one-time disclosure. */
class ExternalPlayerDisclosureGateTest {
    @Test
    fun launchIsRefusedUntilDisclosureAcknowledged() {
        assertEquals(ExternalPlayerLauncher.Result.DISCLOSURE_REQUIRED, ExternalPlayerLauncher.disclosureGate(acknowledged = false))
        assertNull(ExternalPlayerLauncher.disclosureGate(acknowledged = true))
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
    fun launcherValidatesSchemeAndBlocksLoopbackDestinations() {
        // DialbirdStore.acknowledgeExternalPlayerWarning() persists PREF_DISCLOSURE_ACK in "dialbird_prefs".
        assertEquals("external_player_warning_ack", ExternalPlayerLauncher.PREF_DISCLOSURE_ACK)
        assertEquals(
            ExternalPlayerLauncher.Result.INVALID_STREAM,
            ExternalPlayerLauncher.validateDestination(
                ResolvedPlaybackRequest(url = "file:///tmp/secret.ts", userAgent = "Dialbird/3.4.0"),
            ),
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(
                request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.ts", userAgent = "Dialbird/3.4.0"),
                dnsLookup = { arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) },
            ),
        )
    }

    @Test
    fun manifestQueriesUseOneDataElementPerIntentForHttpAndHttpsVideo() {
        val appDir = File(System.getProperty("user.dir") ?: ".").let { dir ->
            if (File(dir, "src/main").isDirectory) dir else File(dir, "app")
        }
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
