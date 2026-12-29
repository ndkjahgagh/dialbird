package com.dialbird.app.apple

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.vm.plex.PlexCredentialReadStatus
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
        // Temporarily unavailable Keychain preserves existing credentials against both edit and disconnect.
        keychain.unavailable = true
        assertNull(store.readPlexConfigOrNull())
        val unavailableFallback = store.getPlexConfig()
        assertFalse(unavailableFallback.isConfigured)
        assertTrue(unavailableFallback.homeSessionLocked)
        assertFailsWith<IllegalStateException> { store.setPlexConfig(PlexConfig()) }
        assertFailsWith<IllegalStateException> { store.clearPlexConfig() }
        assertEquals(1, keychain.attempts)

        // Recovery after Keychain becomes readable still rejects blind edits until a fresh read succeeds.
        keychain.unavailable = false
        assertFailsWith<IllegalStateException> { store.setPlexConfig(PlexConfig()) }
        assertEquals(saved, keychain.stored)
        assertEquals(original, store.readPlexConfigOrNull())
        assertEquals(original, store.getPlexConfig())
    }

    @Test
    fun corruptKeychainJsonAllowsSetPlexConfigAndReauthRecoveryWhileUnavailableStillFailsClosed() {
        val keychain = Keychain()
        keychain.stored = "{broken-json"
        val store = AppleSecretStore(keychain)

        // Corrupt JSON in an accessible Keychain returns null from readPlexConfigOrNull(),
        // reports CORRUPT from readPlexConfigChecked(), and returns locked/unconfigured fallback from
        // getPlexConfig(), while allowing direct setPlexConfig() overwrite for sign-in / manual setup recovery (VM-H-14).
        assertEquals(PlexCredentialReadStatus.CORRUPT, store.readPlexConfigChecked().status)
        assertNull(store.readPlexConfigOrNull())
        val corruptFallback = store.getPlexConfig()
        assertFalse(corruptFallback.isConfigured)
        assertTrue(corruptFallback.homeSessionLocked)

        val reauthed = original.copy(accountToken = "fresh-signin-token", serverName = "RecoveredPlex")
        store.setPlexConfig(reauthed)
        assertEquals(PlexCredentialReadStatus.OK, store.readPlexConfigChecked().status)
        assertEquals(reauthed, store.readPlexConfigOrNull())
        assertEquals(reauthed, store.getPlexConfig())
        assertEquals(reauthed, AppleSecretStore(keychain).getPlexConfig())

        // Corrupt JSON also remains cleanly removable via explicit clearPlexConfig().
        keychain.stored = "{corrupt-again"
        val resetStore = AppleSecretStore(keychain)
        assertNull(resetStore.readPlexConfigOrNull())
        resetStore.clearPlexConfig()
        assertNull(keychain.stored)
        assertEquals(PlexConfig(), resetStore.readPlexConfigOrNull())
        resetStore.setPlexConfig(original)
        assertEquals(original, resetStore.getPlexConfig())

        // Contrast: unavailable/locked Keychain (failed == true) must still fail closed on BOTH
        // setPlexConfig() and clearPlexConfig() without overwriting stored credentials.
        val savedValid = keychain.stored
        val attemptsBeforeLock = keychain.attempts
        keychain.unavailable = true
        val lockedStore = AppleSecretStore(keychain)
        assertEquals(PlexCredentialReadStatus.UNAVAILABLE, lockedStore.readPlexConfigChecked().status)
        assertNull(lockedStore.readPlexConfigOrNull())
        val lockedFallback = lockedStore.getPlexConfig()
        assertFalse(lockedFallback.isConfigured)
        assertTrue(lockedFallback.homeSessionLocked)
        assertFailsWith<IllegalStateException> { lockedStore.setPlexConfig(reauthed) }
        assertFailsWith<IllegalStateException> { lockedStore.clearPlexConfig() }
        assertEquals(attemptsBeforeLock, keychain.attempts)
        assertEquals(savedValid, keychain.stored)
    }
}
