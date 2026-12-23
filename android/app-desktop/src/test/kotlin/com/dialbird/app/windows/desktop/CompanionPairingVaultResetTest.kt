package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.PlatformTlsKeyStoreRegistry
import com.dialbird.app.data.config.forgetCachedCompanionServerIdentity
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The confirmed pairing reset must repair both companion vaults, and keep the certificate when it is still readable. */
class CompanionPairingVaultResetTest {

    private fun withStore(block: (File, WindowsTlsKeyStore) -> Unit) {
        val dir = Files.createTempDirectory("dialbird-pairing-vaults-").toFile()
        val previous = PlatformTlsKeyStoreRegistry.currentOrNull()
        try {
            block(dir, WindowsTlsKeyStore.withLocalKeyFiles(DesktopPlatformPaths.detect(dir).ensureDirectories()).registerGlobally())
        } finally {
            PlatformTlsKeyStoreRegistry.unregister()
            previous?.let(PlatformTlsKeyStoreRegistry::register)
            forgetCachedCompanionServerIdentity()
            dir.deleteRecursively()
        }
    }

    private fun setAside(store: WindowsTlsKeyStore) =
        store.tlsKeysFile.parentFile.listFiles().orEmpty().filter { it.name.startsWith(".${store.tlsKeysFile.name}.unreadable.") }

    @Test
    fun resetReplacesAnUnreadableTlsKeyVault() = withStore { _, store ->
        val oldSecret = store.getOrCreateCompanionPairingSecret()
        store.upsertPairedClient(PairedCompanionClient("tv", "TV", null, "token", 1L))
        forgetCachedCompanionServerIdentity()
        val (_, oldChain) = PairingTls.loadOrCreateCompanionServerIdentity()
        store.tlsKeysFile.writeText("damaged")

        val newSecret = resetCompanionPairing(store)

        assertNotEquals(oldSecret, newSecret)
        assertTrue(store.listPairedClients().isEmpty())
        assertEquals("damaged", setAside(store).single().readText())
        val stored = store.load(PairingTls.COMPANION_ALIAS)
        assertNotNull("The new identity must be stored before the reset reports success", stored)
        assertFalse(stored!!.certDerChain.first().contentEquals(oldChain.first().encoded))
        assertArrayEquals(stored.certDerChain.first(), PairingTls.loadOrCreateCompanionServerIdentity().second.first().encoded)
    }

    @Test
    fun resetKeepsAReadableTlsIdentity() = withStore { _, store ->
        forgetCachedCompanionServerIdentity()
        PairingTls.loadOrCreateCompanionServerIdentity()
        val before = store.tlsKeysFile.readBytes()

        resetCompanionPairing(store)

        assertArrayEquals(before, store.tlsKeysFile.readBytes())
        assertTrue(setAside(store).isEmpty())
    }
}
