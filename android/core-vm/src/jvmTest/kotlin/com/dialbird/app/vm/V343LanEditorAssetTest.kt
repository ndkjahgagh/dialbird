package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** D-09: a platform that does not bundle lan_editor.html must yield a null page (the server answers 404). */
class V343LanEditorAssetTest {
    private class Ui : UiStateAccess {
        val flow = MutableStateFlow(MainUiState())
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private object NoHost : LanHost {
        override fun openSettings() = Unit
        override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) = Unit
        override fun syncSingleSource(sourceId: String) = Unit
        override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean) = ""
        override suspend fun exportQuickClonePayload(includeCredentials: Boolean) = "{}"
        override suspend fun configureJellyfin(serverUrl: String, username: String, password: String) = ""
        override suspend fun configureSmb(sub: WebSmbSubmission) = ""
        override fun timeZone(): kotlinx.datetime.TimeZone = kotlinx.datetime.TimeZone.UTC
    }

    private class AssetPlatform(private val editorAsset: String) : LanPlatform {
        var captured: LanOnboardingCallbacks? = null
        val requested = mutableListOf<String>()
        override fun resolveLocalLanIp() = "192.168.1.10"
        override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = null
        override fun readAssetText(assetName: String): String {
            requested += assetName
            return editorAsset
        }
        override fun storedLanguageTag() = ""
        override fun activeLocaleTag() = "en"
        override fun discoverSharingTvs(): List<DiscoveredCloneTv> = emptyList()
        override fun probeServerCertificateFingerprint(host: String, port: Int) = ""
        override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String) = ""
        override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint? {
            captured = callbacks
            return null
        }
    }

    private object NoStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = key.name
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = key.name
    }

    private fun editorHtmlFor(asset: String): String? {
        val dispatcher = StandardTestDispatcher()
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = AssetPlatform(asset)
            val c = LanOnboardingController(
                parent, Ui(), NoHost, platform, ToastController(parent, mainImmediate = dispatcher), NoStrings,
                editorHandlerFactory = { null },
                ioDispatcher = dispatcher, mainImmediate = dispatcher,
            )
            c.setDefaultLanguage("en")
            c.startLanOnboarding()
            dispatcher.scheduler.runCurrent()
            val callbacks = checkNotNull(platform.captured) { "controller must build the onboarding callbacks" }
            val html = callbacks.editorHtmlProvider()
            assertEquals(listOf("lan_editor.html"), platform.requested)
            return html
        } finally {
            parent.cancel()
        }
    }

    @Test
    fun missingOrBlankEditorAssetIsReportedAsUnavailable() {
        assertNull(editorHtmlFor(""))
        assertNull(editorHtmlFor("  \n"))
        assertEquals("<html/>", editorHtmlFor("<html/>"))
    }
}
