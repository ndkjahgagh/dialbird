package com.dialbird.app.tvhome

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Dedicated read-only ContentProvider serving locally prefetched, sanitized WebP channel posters
 * to Android TV / Google TV launcher rows without delegating remote HTTP fetches to the launcher
 * and without ephemeral grantUriPermission expiring across TV reboots.
 */
class TvPosterContentProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? =
        if (extractValidFileName(uri) != null) "image/webp" else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("TvPosterContentProvider is read-only")
        val fileName = extractValidFileName(uri) ?: throw FileNotFoundException("Invalid poster path")
        val ctx = context?.applicationContext ?: throw FileNotFoundException("Missing context")
        val rootDir = posterCacheDir(ctx).canonicalFile
        val target = File(rootDir, fileName).canonicalFile
        if (target.parentFile == rootDir && target.isFile) {
            return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val fallbackFile = ensureFallbackPosterFile(ctx, rootDir)
            ?: throw FileNotFoundException("Poster not found")
        return ParcelFileDescriptor.open(fallbackFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = throw UnsupportedOperationException("Query not supported")

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read-only provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only provider")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("Read-only provider")

    companion object {
        private const val CACHE_SUBDIR = "tv_posters"
        internal const val FALLBACK_FILE = "fallback_banner.webp"
        private val VALID_FILE_RE = Regex("^[a-f0-9]{64}\\.webp$")
        private val fallbackLock = Any()

        fun authority(context: Context): String = "${context.applicationContext.packageName}.tvposters"

        fun posterCacheDir(context: Context): File =
            File(context.applicationContext.noBackupFilesDir, CACHE_SUBDIR)

        private fun ensureFallbackPosterFile(context: Context, rootDir: File): File? {
            val out = File(rootDir, FALLBACK_FILE)
            if (out.isFile && out.length() > 0L) return out
            return synchronized(fallbackLock) {
                if (out.isFile && out.length() > 0L) return@synchronized out
                runCatching {
                    if (!rootDir.exists()) rootDir.mkdirs()
                    val bmp = android.graphics.BitmapFactory.decodeResource(
                        context.resources,
                        com.dialbird.app.R.drawable.dialbird_banner,
                    ) ?: return@synchronized null
                    val tmp = File.createTempFile("fallback_banner_", ".tmp", rootDir)
                    try {
                        java.io.FileOutputStream(tmp).use { fos ->
                            val fmt = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                                android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
                            } else {
                                @Suppress("DEPRECATION")
                                android.graphics.Bitmap.CompressFormat.WEBP
                            }
                            if (!bmp.compress(fmt, 82, fos)) return@synchronized null
                            fos.fd.sync()
                        }
                        val moved = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            runCatching {
                                java.nio.file.Files.move(
                                    tmp.toPath(),
                                    out.toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                )
                                true
                            }.getOrElse {
                                runCatching {
                                    java.nio.file.Files.move(
                                        tmp.toPath(),
                                        out.toPath(),
                                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                    )
                                    true
                                }.getOrDefault(false)
                            }
                        } else {
                            tmp.renameTo(out)
                        }
                        if (moved) out else null
                    } finally {
                        bmp.recycle()
                        if (tmp.exists()) tmp.delete()
                    }
                }.getOrNull()
            }
        }

        fun uriFor(context: Context, fileName: String): Uri {
            require(VALID_FILE_RE.matches(fileName)) { "Invalid poster file name" }
            return Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(authority(context))
                .appendPath(fileName)
                .build()
        }

        internal fun extractValidFileName(uri: Uri): String? {
            val segments = uri.pathSegments
            if (segments.size != 1) return null
            val name = segments[0]
            return name.takeIf { VALID_FILE_RE.matches(it) }
        }
    }
}

/**
 * Pure poster file-name derivation. Names are `hex(HMAC-SHA256(perInstallSecret, cleanLogoUrl)).webp`
 * so another app cannot probe the exported provider with `sha256(knownLogoUrl).webp` to learn which
 * channels are on the TV Home row. The secret is random per install and never leaves app-private,
 * non-backed-up storage. Output always matches the provider's `^[a-f0-9]{64}\.webp$` validation.
 */
internal object TvPosterFileNaming {
    const val SECRET_BYTES = 32
    private const val MIN_SECRET_BYTES = 16
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private val HEX_SECRET_RE = Regex("^[a-f0-9]+$")

    fun fileNameFor(secret: ByteArray, cleanUrl: String): String {
        require(secret.size >= MIN_SECRET_BYTES) { "Poster naming secret too short" }
        val mac = javax.crypto.Mac.getInstance(HMAC_ALGORITHM)
        mac.init(javax.crypto.spec.SecretKeySpec(secret, HMAC_ALGORITHM))
        return toHex(mac.doFinal(cleanUrl.toByteArray(Charsets.UTF_8))) + ".webp"
    }

    fun newSecret(random: java.security.SecureRandom = java.security.SecureRandom()): ByteArray =
        ByteArray(SECRET_BYTES).also { random.nextBytes(it) }

    fun encodeSecret(secret: ByteArray): String = toHex(secret)

    /** Returns the decoded secret, or null when [encoded] is missing, malformed or too short. */
    fun decodeSecret(encoded: String?): ByteArray? {
        val s = encoded?.trim()?.lowercase(java.util.Locale.ROOT) ?: return null
        if (s.length % 2 != 0 || s.length < MIN_SECRET_BYTES * 2 || !HEX_SECRET_RE.matches(s)) return null
        return ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /**
     * Files in the poster cache that must be purged when a new secret is generated (first run after
     * upgrading from unsalted sha256 names, or after the secret was lost): every file except the
     * bundled fallback banner, since their names were derived under a different (or no) key.
     */
    fun namesToPurgeOnRekey(existingNames: Collection<String>): List<String> =
        existingNames.filter { name ->
            // Keep the fallback banner and any in-flight fallback temp file the provider may be
            // writing concurrently (File.createTempFile("fallback_banner_", ".tmp")).
            name != TvPosterContentProvider.FALLBACK_FILE && !name.startsWith(FALLBACK_TEMP_PREFIX)
        }

    private const val FALLBACK_TEMP_PREFIX = "fallback_banner_"

    private fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(chars)
    }
}
