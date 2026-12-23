package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.InvalidBackupPassphraseException
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QuickCloneAndBackupSecurityTest {

    @Test
    fun udpDiscovery_neverPopulatesFingerprintPrefixEvenIfForged() {
        val forged = LanTvCloneClient.parseDiscoveryReply(
            "DIALBIRD_CLONE_HERE_V1|8787|AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899|Attacker TV",
            "192.168.1.99",
        )
        assertNotNull(forged)
        assertEquals("", forged!!.fingerprintPrefix)
        assertEquals(8787, forged.port)
        assertEquals("Attacker TV", forged.deviceLabel)
    }

    @Test
    fun fingerprintPinning_enforcesAtLeast32HexChars() {
        val full = "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:FE:DC:BA:98:76:54:32:10:FE:DC:BA:98:76:54:32:10"
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(full, ""))
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(full, "01234567"))
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(full, "01:23:45:67:89:ab:cd:ef"))
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(full, "0123456789abcdef0123456789abcde")) // 31 hex chars
        assertTrue(LanTvCloneClient.fingerprintMatchesPrefix(full, "0123456789abcdef0123456789abcdef")) // 32 hex chars
        assertTrue(LanTvCloneClient.fingerprintMatchesPrefix(full, "01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef"))
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(full, "0123456789abcdef0123456789abcde0"))
    }

    @Test
    fun encryptedBackupV6_roundTripWrongPassphraseAndShortPassphraseRejection() {
        val secrets = InMemorySecretStore()
        secrets.setSecrets(
            "src_xtream",
            SourceSecrets(
                xtreamBaseUrl = "https://panel.example.com",
                xtreamUsername = "alice",
                xtreamPassword = "superSecretXtreamPassword!",
            ),
        )
        val source = PlaylistSourceEntity(
            id = "src_xtream",
            name = "My Panel",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        )
        val smb = SmbDvrConfig(
            enabled = true,
            host = "192.168.1.10",
            share = "Recordings",
            subdir = "Dialbird",
            username = "nasuser",
            password = "superSecretNasPassword!",
            allowUnencryptedSmb2Fallback = true,
        )

        // Passphrase < 8 chars rejected
        try {
            ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
                sources = listOf(source),
                secretProvider = secrets,
                favoriteIds = listOf("ch_1"),
                groupPrefs = emptyList(),
                myTeams = emptyList(),
                settings = BackupPlaybackSettings(),
                includeCredentials = true,
                smbDvrConfig = smb,
            ), "short")
            fail("Expected short passphrase to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val encrypted = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = listOf(source),
            secretProvider = secrets,
            favoriteIds = listOf("ch_1"),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
            smbDvrConfig = smb,
        ), "correct-horse-battery")
        assertTrue(ConfigBackupCodec.isEncryptedEnvelope(encrypted))
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(encrypted))
        assertFalse(encrypted.contains("superSecretXtreamPassword!"))
        assertFalse(encrypted.contains("superSecretNasPassword!"))

        // Missing passphrase throws EncryptedBackupPassphraseRequiredException
        try {
            ConfigBackupCodec.decodeJson(encrypted, passphrase = null)
            fail("Expected EncryptedBackupPassphraseRequiredException")
        } catch (_: EncryptedBackupPassphraseRequiredException) {
            // expected
        }

        // Wrong passphrase throws InvalidBackupPassphraseException
        try {
            ConfigBackupCodec.decodeJson(encrypted, passphrase = "wrong-passphrase-123")
            fail("Expected InvalidBackupPassphraseException")
        } catch (_: InvalidBackupPassphraseException) {
            // expected
        }

        val decoded = ConfigBackupCodec.decodeJson(encrypted, passphrase = "correct-horse-battery")
        assertTrue(decoded.includesCredentials)
        assertEquals("superSecretXtreamPassword!", decoded.sources.single().secrets?.xtreamPassword)
        assertEquals("superSecretNasPassword!", decoded.settings.smbPassword)
        assertTrue(decoded.settings.smbAllowUnencryptedSmb2Fallback)
        assertEquals(listOf("ch_1"), decoded.favoriteChannelIds)

        // AEAD ciphertext bit-flip tampering MUST be rejected with InvalidBackupPassphraseException / validation failure
        val parsedEnv = kotlinx.serialization.json.Json.parseToJsonElement(encrypted) as kotlinx.serialization.json.JsonObject
        for (tamperField in listOf("ciphertextB64", "ivB64", "saltB64")) {
            val origB64 = (parsedEnv.getValue(tamperField) as kotlinx.serialization.json.JsonPrimitive).content
            assertTrue(origB64.isNotEmpty())
            val bytes = java.util.Base64.getDecoder().decode(origB64)
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
            val mutated = kotlinx.serialization.json.JsonObject(
                parsedEnv.toMutableMap().apply {
                    put(tamperField, kotlinx.serialization.json.JsonPrimitive(java.util.Base64.getEncoder().encodeToString(bytes)))
                },
            ).toString()
            try {
                ConfigBackupCodec.decodeJson(mutated, passphrase = "correct-horse-battery")
                fail("Expected AEAD tamper rejection for flipped $tamperField")
            } catch (_: InvalidBackupPassphraseException) {
                // Expected authenticated-encryption tamper failure
            }
        }
    }

    @Test
    fun sanitizedExport_stripsSecretsAndCredentialedExtraEpgUrls() {
        val secrets = InMemorySecretStore()
        secrets.setSecrets(
            "src_1",
            SourceSecrets(
                playlistUrl = "https://iptv.example.com/get.php?username=bob&password=myPassword99",
            ),
        )
        val source = PlaylistSourceEntity(
            id = "src_1",
            name = "M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        )
        val extraEpgs = listOf(
            ExtraEpgSourceEntity(id = "epg_public", name = "Public", epgUrl = "https://epg.example.org/guide.xml", enabled = true),
            ExtraEpgSourceEntity(id = "epg_tok", name = "Tokenized", epgUrl = "https://epg.example.org/xmltv?token=abc123secret", enabled = true),
            ExtraEpgSourceEntity(id = "epg_hex", name = "OpaquePath", epgUrl = "https://epg.example.org/a1b2c3d4e5f6a7b8c9d0e1f2/guide.xml", enabled = true),
        )
        val exported = ConfigBackupCodec.exportJson(
            sources = listOf(source),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
            extraEpgSources = extraEpgs,
            smbDvrConfig = SmbDvrConfig(enabled = true, host = "192.168.1.20", share = "DVR", username = "nas", password = "secret"),
        )
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(exported))
        assertFalse(exported.contains("myPassword99"))
        assertFalse(exported.contains("abc123secret"))
        assertFalse(exported.contains("a1b2c3d4e5f6a7b8c9d0e1f2"))
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals("https://epg.example.org/guide.xml", decoded.extraEpgSources.first { it.id == "epg_public" }.epgUrl)
        assertEquals("", decoded.extraEpgSources.first { it.id == "epg_tok" }.epgUrl)
        assertEquals("", decoded.extraEpgSources.first { it.id == "epg_hex" }.epgUrl)
        assertEquals("", decoded.settings.smbPassword)
        assertEquals("", decoded.settings.smbUsername)
    }
}
