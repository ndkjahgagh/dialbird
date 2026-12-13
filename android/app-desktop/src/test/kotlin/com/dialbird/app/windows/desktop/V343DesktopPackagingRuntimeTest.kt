package com.dialbird.app.windows.desktop

import com.dialbird.app.data.net.DesktopSystemTrust
import com.dialbird.app.data.net.PlatformTrust
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.windows.desktop.player.OriginBoundPlaybackProxy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D-01 (packaging), D-09 (LAN editor page), D-10 (Windows trust store) and D-28 (Access Bridge) guards. */
class V343DesktopPackagingRuntimeTest {

    private fun repoFile(relativeToRepoRoot: String): File {
        val candidates = listOf(File("../../$relativeToRepoRoot"), File("../$relativeToRepoRoot"), File(relativeToRepoRoot))
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate $relativeToRepoRoot from ${File(".").absoluteFile}")
    }

    @Test
    fun sharedAndroidAssetsArePackagedOnTheDesktopClasspathUnderDialbirdPrefix() {
        val cl = WindowsPlatformUiBridge::class.java.classLoader
        for (name in listOf("default_sports_config.json", "lan_editor.html")) {
            val packaged = cl.getResourceAsStream("dialbird/$name")?.use { it.readBytes() }
            assertNotNull("desktop jar must contain dialbird/$name", packaged)
            val source = repoFile("android/app/src/main/assets/$name").readBytes()
            assertTrue("dialbird/$name must be the Android asset (single source of truth)", source.contentEquals(packaged!!))
        }
        // Only the two needed assets are copied, not the whole Android assets dir.
        assertNull(cl.getResource("dialbird/licenses"))

        val sports = Json.parseToJsonElement(
            String(cl.getResourceAsStream("dialbird/default_sports_config.json")!!.use { it.readBytes() }, Charsets.UTF_8),
        ) as JsonObject
        assertTrue(sports.getValue("regions").jsonArray.isNotEmpty())
        assertTrue(sports.getValue("scoreboards").jsonArray.isNotEmpty())
        assertTrue(sports.getValue("dma_directory").jsonObject.isNotEmpty())
    }

    @Test
    fun lanEditorPageResolvesAndMissingResourcesReturnNullInsteadOfBlank() {
        val html = WindowsPlatformUiBridge.readBundledResourceText("lan_editor.html")
        assertNotNull(html)
        assertTrue(html!!.contains("<html", ignoreCase = true))
        assertEquals(html, WindowsPlatformUiBridge.readBundledResourceText("/dialbird/lan_editor.html"))
        assertNull(WindowsPlatformUiBridge.readBundledResourceText("dialbird-missing-asset.html"))
        assertNull(WindowsPlatformUiBridge.readBundledResourceText(""))

        val lan = WindowsLanPlatform(
            localeHost = object : LocaleHost {},
            assetReader = { name -> WindowsPlatformUiBridge.readBundledResourceText(name) },
        )
        assertEquals(html, lan.readAssetText("lan_editor.html"))
        assertEquals("", lan.readAssetText("dialbird-missing-asset.html"))
    }

    private fun gradleModules(): Set<String> {
        val text = repoFile("android/app-desktop/build.gradle.kts").readText()
        val block = text.substringAfter("includeAllModules = false").substringAfter("modules(").substringBefore("\n            )")
        return Regex("\"([a-z][a-z0-9.]+)\"").findAll(block).map { it.groupValues[1] }.toSet()
    }

    private fun msixModules(): Set<String> {
        val text = repoFile("windows/scripts/build-msix.ps1").readText()
        val list = Regex("--add-modules \"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: error("jlink --add-modules not found")
        return list.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    @Test
    fun jlinkModuleListsMatchAndIncludeWindowsTrustStoreAndAccessBridge() {
        val gradle = gradleModules()
        val msix = msixModules()
        assertEquals("app-desktop/build.gradle.kts and build-msix.ps1 jlink module lists must be identical", msix, gradle)
        for (required in listOf("jdk.crypto.mscapi", "jdk.accessibility", "jdk.crypto.ec", "java.net.http")) {
            assertTrue("jlink runtime must include $required", required in msix)
        }
        val script = repoFile("windows/scripts/build-msix.ps1").readText()
        assertTrue(script.contains("assistive_technologies=com.sun.java.accessibility.AccessBridge"))
        assertTrue(script.contains("dialbird/default_sports_config.json") && script.contains("dialbird/lan_editor.html"))
        assertTrue(
            repoFile("android/app-desktop/build.gradle.kts").readText()
                .contains("-Djavax.accessibility.assistive_technologies=com.sun.java.accessibility.AccessBridge"),
        )
    }

    @Test
    fun playbackProxyAndSyncShareTheWindowsMergedTrust() {
        val proxyClient = OriginBoundPlaybackProxy.defaultClient()
        val trust = PlatformTrust.current
        if (!DesktopSystemTrust.isWindowsOs()) {
            assertNull(trust)
            return
        }
        assertNotNull("Windows desktop must merge Windows-ROOT into OkHttp trust", trust)
        assertSame(trust!!.trustManager, proxyClient.x509TrustManager)
        assertTrue(DesktopSystemTrust.loadWindowsRootCertificates().isNotEmpty())
    }
}
