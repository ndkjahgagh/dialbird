package com.dialbird.app.apple

import com.dialbird.app.data.config.PlexConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApplePlexCredentialsTest {
    private class Keychain : AppleKeychainStringStore {
        var stored: String? = null
        var unavailable = false
        var rejectChanges = false
        var attempts = 0

        override fun readCredential(key: String): AppleCredentialRead {
            assertEquals("plex_config", key)
            return AppleCredentialRead(if (unavailable) null else stored, unavailable)
        }

        override fun updateCredential(key: String, value: String?): Boolean {
            assertEquals("plex_config", key)
            attempts++
            if (rejectChanges) return false
            stored = value
            return true
        }

        override fun getString(key: String): String? = error("Unchecked credential read")
        override fun setString(key: String, value: String?) = error("Unchecked credential change")
        override fun allKeys(): List<String> = emptyList()
        override fun consumeCorruptionFlag() = false
    }

    private val original = PlexConfig(enabled = true, accountToken = "original", serverMachineId = "server")

    @Test
    fun rejectedEditAndDisconnectPreserveCachedAndRestartedConnection() {
        val keychain = Keychain()
        val store = AppleSecretStore(keychain)
        assertEquals(PlexConfig(), store.readPlexConfigOrNull())
        store.setPlexConfig(original)
        keychain.rejectChanges = true
        val edited = original.copy(smbUsername = "changed")
        assertFailsWith<IllegalStateException> { store.setPlexConfig(edited) }
        assertEquals(original, store.getPlexConfig())
        assertEquals(original, AppleSecretStore(keychain).getPlexConfig())
        assertFailsWith<IllegalStateException> { store.clearPlexConfig() }
        assertEquals(original, store.getPlexConfig())
        assertEquals(original, AppleSecretStore(keychain).getPlexConfig())
        keychain.rejectChanges = false
        store.setPlexConfig(edited)
        assertEquals(edited, AppleSecretStore(keychain).getPlexConfig())
        store.clearPlexConfig()
        assertNull(keychain.stored)
        assertEquals(PlexConfig(), AppleSecretStore(keychain).readPlexConfigOrNull())
    }

    @Test
    fun credentialsRoundTripAndItemsWithoutALockStateLoadUnlocked() {
        val keychain = Keychain()
        val saved = original.copy(
            homeUserTokens = mapOf("owner" to "owner-token", "kid" to "kid-token"),
            smbUsername = "nas-user",
            smbPassword = "nas-secret",
            homeSessionLocked = true,
        )
        AppleSecretStore(keychain).setPlexConfig(saved)
        assertEquals(saved, AppleSecretStore(keychain).getPlexConfig())
        keychain.stored = """{"enabled":true,"accountToken":"legacy"}"""
        val legacy = AppleSecretStore(keychain).getPlexConfig()
        assertEquals("legacy", legacy.accountToken)
        assertFalse(legacy.homeSessionLocked)
    }

    @Test
    fun unavailableAndMalformedItemsArePreservedUntilAReadSucceeds() {
        val keychain = Keychain()
        AppleSecretStore(keychain).setPlexConfig(original)
        val saved = keychain.stored
        val store = AppleSecretStore(keychain)
        for (unavailable in listOf(true, false)) {
            keychain.unavailable = unavailable
            if (!unavailable) keychain.stored = "{broken"
            assertNull(store.readPlexConfigOrNull())
            val fallback = store.getPlexConfig()
            assertFalse(fallback.isConfigured)
            assertTrue(fallback.homeSessionLocked)
            assertFailsWith<IllegalStateException> { store.setPlexConfig(PlexConfig()) }
            assertFailsWith<IllegalStateException> { store.clearPlexConfig() }
            assertEquals(1, keychain.attempts)
        }
        keychain.stored = saved
        assertFailsWith<IllegalStateException> { store.setPlexConfig(PlexConfig()) }
        assertEquals(saved, keychain.stored)
        assertEquals(original, store.readPlexConfigOrNull())
        assertEquals(original, store.getPlexConfig())
    }
}
