package com.dialbird.app.vm

import com.dialbird.app.LanSetupUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.CloneClientErrorCode
import com.dialbird.app.data.config.CloneClientException
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LanOnboardingControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : LanHost {
        var settingsOpened = 0
        val imports = mutableListOf<Triple<String, String?, Boolean>>()
        override fun openSettings() { settingsOpened++ }
        override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) = Unit
        override fun syncSingleSource(sourceId: String) = Unit
        override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean): String {
            imports += Triple(raw, passphrase, allowPlaintextCredentials)
            return "imported"
        }
        override suspend fun exportQuickClonePayload(includeCredentials: Boolean) = "{}"
        override suspend fun configureJellyfin(serverUrl: String, username: String, password: String) = "jf"
        override suspend fun configureSmb(sub: WebSmbSubmission) = "smb"
        override fun timeZone(): kotlinx.datetime.TimeZone = kotlinx.datetime.TimeZone.UTC
    }

    private class FakePlatform : LanPlatform {
        var ip = ""
        var ipCalls = 0
        var discover: () -> List<DiscoveredCloneTv> = { emptyList() }
        var probe: (String, Int) -> String = { _, _ -> "AB:CD" }
        var pull: () -> String = { "{\"backup\":true}" }
        val pullArgs = mutableListOf<List<Any>>()
        var createEndpointCalls = 0
        override fun resolveLocalLanIp(): String { ipCalls++; return ip }
        override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = null
        override fun readAssetText(assetName: String) = "<html/>"
        override fun storedLanguageTag() = ""
        override fun activeLocaleTag() = "en"
        override fun discoverSharingTvs() = discover()
        override fun probeServerCertificateFingerprint(host: String, port: Int) = probe(host, port)
        override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String {
            pullArgs += listOf(host, port, pin, expectedFingerprintPrefix)
            return pull()
        }
        override fun createOnboardingEndpoint(
            callbacks: com.dialbird.app.vm.core.LanOnboardingCallbacks,
        ): com.dialbird.app.data.config.LanOnboardingEndpoint? {
            createEndpointCalls++
            return null
        }
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: LanOnboardingController,
        val parent: CoroutineScope,
        val ui: FakeUi,
        val host: FakeHost,
        val platform: FakePlatform,
        val toasts: ToastController,
    )

    private val restricted = ParentRules(enabled = true, unlocked = false)

    private fun TestScope.env(initial: MainUiState = MainUiState()): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ui = FakeUi(initial); val host = FakeHost(); val platform = FakePlatform()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val c = LanOnboardingController(
            parent, ui, host, platform, toasts, FakeStrings,
            editorHandlerFactory = { null },
            ioDispatcher = dispatcher, mainImmediate = dispatcher,
        )
        return Env(c, parent, ui, host, platform, toasts)
    }

    @Test fun startWhileRestrictedOpensSettingsAndDoesNotResolveIp() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.c.startLanOnboarding()
        runCurrent()
        assertEquals(1, e.host.settingsOpened)
        assertEquals(0, e.platform.ipCalls)
        assertFalse(e.ui.value.lanSetup.isActive)
        e.parent.cancel()
    }

    @Test fun startWithoutLanIpShowsConnectWifiToast() = runTest(dispatcher) {
        val e = env()
        e.platform.ip = ""
        e.c.startLanOnboarding()
        runCurrent()
        assertEquals(1, e.platform.ipCalls)
        assertEquals("${VmStringKey.ERR_LAN_CONNECT_WIFI}:", e.toasts.state.value?.message)
        assertFalse(e.ui.value.lanSetup.isActive)
        e.parent.cancel()
    }

    @Test fun startWithLoopbackIpShowsConnectWifiToast() = runTest(dispatcher) {
        val e = env()
        e.platform.ip = "127.0.0.1"
        e.c.startLanOnboarding()
        runCurrent()
        assertEquals("${VmStringKey.ERR_LAN_CONNECT_WIFI}:", e.toasts.state.value?.message)
        e.parent.cancel()
    }

    @Test fun stopBeforeStartRunsSupersedesPendingStart() = runTest(dispatcher) {
        val e = env()
        e.platform.ip = "127.0.0.1"
        e.c.startLanOnboarding()
        e.c.stopLanOnboarding()
        runCurrent()
        // The start job was cancelled (and its seq superseded) before it ran, so no IP lookup happened.
        assertEquals(0, e.platform.ipCalls)
        assertNull(e.toasts.state.value)
        e.parent.cancel()
    }

    @Test fun stopResetsLanSetupSynchronously() = runTest(dispatcher) {
        val e = env(MainUiState(lanSetup = LanSetupUiState(isActive = true, url = "https://10.0.0.2:8443", pin = "1234")))
        e.c.stopLanOnboarding()
        assertEquals(LanSetupUiState(), e.ui.value.lanSetup)
        runCurrent()
        e.parent.cancel()
    }

    @Test fun loopbackDetection() = runTest(dispatcher) {
        val e = env()
        assertTrue(e.c.isLoopbackIpString(""))
        assertTrue(e.c.isLoopbackIpString(" 127.0.0.1 "))
        assertTrue(e.c.isLoopbackIpString("[::1]"))
        assertFalse(e.c.isLoopbackIpString("192.168.1.20"))
        e.parent.cancel()
    }

    @Test fun discoverSwallowsErrors() = runTest(dispatcher) {
        val e = env()
        e.platform.discover = { throw RuntimeException("boom") }
        assertEquals(emptyList<DiscoveredCloneTv>(), e.c.discoverLanCloneTvs())
        e.parent.cancel()
    }

    @Test fun probeReturnsFingerprint() = runTest(dispatcher) {
        val e = env()
        assertEquals("AB:CD", e.c.probeLanCloneFingerprint("10.0.0.3", 8443))
        e.parent.cancel()
    }

    @Test fun probeMapsCloneErrorsToLocalizedMessages() = runTest(dispatcher) {
        val e = env()
        val cases = mapOf(
            CloneClientErrorCode.INVALID_HOST to VmStringKey.TV_CLONE_ERR_HOST,
            CloneClientErrorCode.INVALID_PORT to VmStringKey.TV_CLONE_ERR_PORT,
            CloneClientErrorCode.FINGERPRINT_MISMATCH to VmStringKey.TV_CLONE_ERR_MISMATCH,
            CloneClientErrorCode.INVALID_PIN to VmStringKey.TV_CLONE_ERR_NETWORK,
        )
        for ((code, res) in cases) {
            val cause = CloneClientException(code, message = "x")
            e.platform.probe = { _, _ -> throw cause }
            try {
                e.c.probeLanCloneFingerprint("h", 1)
                fail("expected IllegalStateException for $code")
            } catch (err: IllegalStateException) {
                assertEquals("$res:", err.message)
                assertSame(cause, err.cause)
            }
        }
        e.parent.cancel()
    }

    @Test fun pullImportsWithPlaintextCredentialsAllowed() = runTest(dispatcher) {
        val e = env()
        assertEquals("imported", e.c.pullLanCloneAndImport("10.0.0.3", 8443, "1234", "ABCDEF"))
        assertEquals(listOf(listOf<Any>("10.0.0.3", 8443, "1234", "ABCDEF")), e.platform.pullArgs)
        assertEquals(listOf(Triple("{\"backup\":true}", null as String?, true)), e.host.imports)
        e.parent.cancel()
    }

    @Test fun pullRejectsMismatchedOrShortSasCodeBeforeNetwork() = runTest(dispatcher) {
        val e = env()
        val certHex = (0 until 32).joinToString(":") { "%02X".format(it) }
        val fullSas = com.dialbird.app.data.config.LanTvCloneClient.formatVisualVerificationCode(certHex)
        try {
            e.c.pullLanCloneAndImport("10.0.0.3", 8443, "123456", certHex, typedVerificationCode = "0000-0000-0000-0000")
            fail("expected IllegalArgumentException for mismatched SAS")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertTrue(e.platform.pullArgs.isEmpty())
        assertEquals("imported", e.c.pullLanCloneAndImport("10.0.0.3", 8443, "123456", certHex, typedVerificationCode = fullSas))
        assertEquals(1, e.platform.pullArgs.size)
        e.parent.cancel()
    }

    @Test fun pullWhileRestrictedThrowsBeforeNetwork() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        try {
            e.c.pullLanCloneAndImport("h", 1, "1234", "AB")
            fail("expected IllegalStateException")
        } catch (err: IllegalStateException) {
            assertEquals("${VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT}:", err.message)
        }
        assertTrue(e.platform.pullArgs.isEmpty())
        assertTrue(e.host.imports.isEmpty())
        e.parent.cancel()
    }

    @Test fun pullMapsCloneErrors() = runTest(dispatcher) {
        val e = env()
        e.platform.pull = { throw CloneClientException(CloneClientErrorCode.INVALID_FINGERPRINT, message = "x") }
        try {
            e.c.pullLanCloneAndImport("h", 1, "1234", "AB")
            fail("expected IllegalStateException")
        } catch (err: IllegalStateException) {
            assertEquals("${VmStringKey.TV_CLONE_ERR_FINGERPRINT}:32", err.message)
        }
        e.platform.pull = { throw CloneClientException(CloneClientErrorCode.SERVER_REJECTED, message = "Nope") }
        try {
            e.c.pullLanCloneAndImport("h", 1, "1234", "AB")
            fail("expected IllegalStateException")
        } catch (err: IllegalStateException) {
            assertEquals("Nope", err.message)
        }
        assertTrue(e.host.imports.isEmpty())
        e.parent.cancel()
    }

    @Test fun onClearedAndSetDefaultLanguageWorkWithoutStart() = runTest(dispatcher) {
        val e = env()
        e.c.setDefaultLanguage("es")
        e.c.onCleared()
        e.c.onCleared()
        assertEquals(0, e.platform.createEndpointCalls)
        assertFalse(e.ui.value.lanSetup.isActive)
        assertEquals(0, e.host.settingsOpened)
        assertNull(e.toasts.state.value)
        e.parent.cancel()
    }
}
