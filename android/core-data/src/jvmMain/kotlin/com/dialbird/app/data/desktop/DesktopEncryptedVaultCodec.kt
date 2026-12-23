package com.dialbird.app.data.desktop

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.windows.WindowsDpapi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64

/** The vault file itself is damaged. This is found before any key is used, so no key can ever open it. */
internal class DamagedVaultException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** The local file that holds a vault's key is damaged, so whatever it encrypted is lost. */
internal class DamagedVaultKeyException(val keyFile: File) :
    IllegalStateException("Desktop AES vault key file is corrupted: $keyFile")

/**
 * Shared v1 DPAPI / v2 AES-256-GCM encrypted vault codec used by [DesktopCredentialStore],
 * [com.dialbird.app.data.windows.WindowsTlsKeyStore], and sealed non-Windows parental stores
 * ([com.dialbird.app.data.windows.WindowsPreferencesStore]).
 *
 * Centralizing the envelope format ensures every desktop vault enforces identical IV/tag validation,
 * key zeroization, cache eviction on GCM authentication failure, and owner-only POSIX file permissions.
 */
internal object DesktopEncryptedVaultCodec {
    private const val ALG_AES_256_GCM = "AES-256-GCM"
    private const val GCM_IV_BYTES = 12
    private const val GCM_MIN_CIPHERTEXT_BYTES = 16

    @Serializable
    internal data class VaultEnvelope(
        val version: Int = 1,
        val algorithm: String? = null,
        val ivBase64: String? = null,
        val ciphertextBase64: String,
        val scopedAccount: Boolean = false,
    )

    private val envelopeJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun readDecryptedBytesLocked(
        file: File,
        os: DesktopOs,
        dpapiEntropy: ByteArray,
        vaultLabel: String,
        keyProvider: DesktopCredentialStore.AesVaultKeyProvider,
        legacyKeyProviderFactory: (() -> DesktopCredentialStore.AesVaultKeyProvider)? = null,
        hasCustomKeyProvider: Boolean = false,
        onDecryptFailure: () -> Unit = {},
    ): ByteArray {
        val rawText = file.readText(Charsets.UTF_8)
        if (rawText.isBlank()) {
            throw DamagedVaultException("Encrypted $vaultLabel file is empty/corrupted: $file")
        }
        val envelope = try {
            envelopeJson.decodeFromString(VaultEnvelope.serializer(), rawText)
        } catch (e: Exception) {
            throw DamagedVaultException("Encrypted $vaultLabel envelope is malformed: $file", e)
        }
        val cipherBytes = try {
            Base64.getDecoder().decode(envelope.ciphertextBase64)
        } catch (e: Exception) {
            throw DamagedVaultException("Encrypted $vaultLabel ciphertext is invalid Base64: $file", e)
        }
        return when (envelope.version) {
            1 -> {
                if (os != DesktopOs.WINDOWS) {
                    throw IllegalStateException("Windows DPAPI $vaultLabel cannot be decrypted on ${os.name}")
                }
                WindowsDpapi.unprotect(cipherBytes, dpapiEntropy)
            }
            2 -> {
                if (envelope.algorithm != ALG_AES_256_GCM) {
                    throw IllegalStateException("Unsupported $vaultLabel algorithm: ${envelope.algorithm}")
                }
                val iv = try {
                    Base64.getDecoder().decode(envelope.ivBase64 ?: "")
                } catch (e: Exception) {
                    throw DamagedVaultException("Invalid AES-GCM IV in $vaultLabel: $file", e)
                }
                if (iv.size != GCM_IV_BYTES || cipherBytes.size < GCM_MIN_CIPHERTEXT_BYTES) {
                    throw DamagedVaultException("Malformed AES-GCM envelope in $vaultLabel: $file")
                }
                val legacyFactory = if (
                    !hasCustomKeyProvider &&
                    !envelope.scopedAccount &&
                    DesktopCredentialStore.isCustomVault(file, os)
                ) {
                    legacyKeyProviderFactory
                } else {
                    null
                }
                val legacy = legacyFactory != null
                val provider = legacyFactory?.invoke() ?: keyProvider
                val key = DesktopCredentialStore.readOrFailClosedForExistingVault(file, provider)
                try {
                    PlatformCrypto.openAesGcm(key, iv, cipherBytes).also {
                        if (legacy) keyProvider.getOrCreateKey().fill(0)
                    }
                } catch (e: Throwable) {
                    (provider as? DesktopCredentialStore.CachingAesVaultKeyProvider)?.clearCache()
                    (keyProvider as? DesktopCredentialStore.CachingAesVaultKeyProvider)?.clearCache()
                    onDecryptFailure()
                    throw IllegalStateException("Failed to verify/decrypt AES-256-GCM $vaultLabel: $file", e)
                } finally {
                    key.fill(0)
                }
            }
            else -> throw IllegalStateException("Unsupported $vaultLabel envelope version: ${envelope.version}")
        }
    }

    fun writeEncryptedBytesLocked(
        file: File,
        plainBytes: ByteArray,
        os: DesktopOs,
        useDpapi: Boolean,
        dpapiEntropy: ByteArray,
        dpapiDescription: String,
        keyProvider: DesktopCredentialStore.AesVaultKeyProvider,
        scopedAccount: Boolean,
    ) {
        val envelope = if (useDpapi) {
            val cipherBytes = WindowsDpapi.protect(plainBytes, dpapiEntropy, dpapiDescription)
            VaultEnvelope(
                version = 1,
                ciphertextBase64 = Base64.getEncoder().encodeToString(cipherBytes),
            )
        } else {
            val iv = PlatformCrypto.randomBytes(GCM_IV_BYTES)
            val key = DesktopCredentialStore.resolveKeyForVaultWrite(file, keyProvider)
            val cipherBytes = try {
                PlatformCrypto.sealAesGcm(key, iv, plainBytes)
            } finally {
                key.fill(0)
            }
            VaultEnvelope(
                version = 2,
                scopedAccount = scopedAccount,
                algorithm = ALG_AES_256_GCM,
                ivBase64 = Base64.getEncoder().encodeToString(iv),
                ciphertextBase64 = Base64.getEncoder().encodeToString(cipherBytes),
            )
        }
        WindowsDpapi.writeUtf8Atomic(file, envelopeJson.encodeToString(VaultEnvelope.serializer(), envelope))
        DesktopCredentialStore.applyPosixOwnerOnlyPermissions(file)
    }

    /**
     * Seals raw bytes with AES-256-GCM using the OS vault key provider for [targetFile], returning
     * `iv(12 bytes) || ciphertext || gcmTag(16 bytes)`. Used for non-Windows sealed parental stores.
     *
     * Note: callers (`WindowsPreferencesStore`) enforce the fail-closed `Tampered` invariant before
     * calling [sealAesGcmRaw], and may migrate an existing legacy plaintext file on first seal, so
     * creating the key on first use here is safe only under that caller invariant.
     */
    fun sealAesGcmRaw(
        targetFile: File,
        plaintext: ByteArray,
        keyProvider: DesktopCredentialStore.AesVaultKeyProvider,
    ): ByteArray {
        val iv = PlatformCrypto.randomBytes(GCM_IV_BYTES)
        val key = keyProvider.readExistingKey() ?: keyProvider.createKeyOnFirstUse()
        val cipherBytes = try {
            PlatformCrypto.sealAesGcm(key, iv, plaintext)
        } finally {
            key.fill(0)
        }
        return ByteArray(iv.size + cipherBytes.size).also { out ->
            iv.copyInto(out, destinationOffset = 0)
            cipherBytes.copyInto(out, destinationOffset = iv.size)
        }
    }

    /**
     * Opens raw `iv(12 bytes) || ciphertext || gcmTag(16 bytes)` produced by [sealAesGcmRaw],
     * clearing any cached key on authentication failure.
     */
    fun openAesGcmRaw(
        targetFile: File,
        sealedPayload: ByteArray,
        keyProvider: DesktopCredentialStore.AesVaultKeyProvider,
    ): ByteArray {
        if (sealedPayload.size < GCM_IV_BYTES + GCM_MIN_CIPHERTEXT_BYTES) {
            throw IllegalStateException("Malformed AES-256-GCM sealed payload for $targetFile")
        }
        val iv = sealedPayload.copyOfRange(0, GCM_IV_BYTES)
        val cipherBytes = sealedPayload.copyOfRange(GCM_IV_BYTES, sealedPayload.size)
        val key = DesktopCredentialStore.readOrFailClosedForExistingVault(targetFile, keyProvider)
        return try {
            PlatformCrypto.openAesGcm(key, iv, cipherBytes)
        } catch (e: Throwable) {
            (keyProvider as? DesktopCredentialStore.CachingAesVaultKeyProvider)?.clearCache()
            throw IllegalStateException("Failed to verify/decrypt AES-256-GCM sealed payload for $targetFile", e)
        } finally {
            key.fill(0)
        }
    }
}
