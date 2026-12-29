package com.dialbird.app.testing

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.CustomSeedApplier
import com.dialbird.app.cast.CastLease
import com.dialbird.app.data.config.HeadUnsupportedCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.CalmWorkGate
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vod.VodDownloadService
import org.junit.rules.ExternalResource
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * Shared JUnit rule isolating process-wide mutable singletons and JVM defaults across unit tests
 * so a single assertion failure never poisons subsequent tests in the same JVM (APP-P2-9).
 */
class DialbirdGlobalStateRule : ExternalResource() {
    private var savedLocale: Locale = Locale.US
    private var savedTimeZone: TimeZone = TimeZone.getTimeZone("UTC")
    private var savedStrictHttps: Boolean = false

    override fun before() {
        savedLocale = Locale.getDefault()
        savedTimeZone = TimeZone.getDefault()
        savedStrictHttps = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        resetSharedSingletons()
    }

    override fun after() {
        resetSharedSingletons()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(savedStrictHttps)
        Locale.setDefault(savedLocale)
        TimeZone.setDefault(savedTimeZone)
    }

    @OptIn(UnstableApi::class)
    private fun resetSharedSingletons() {
        PlaybackActivityGate.resetForTests()
        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        CustomSeedApplier.seedAssetOpenerOverride = null
        ViewerTransport.resetForTests()
        VodDownloadService.setRunningForTest(false)
        MediaPlaybackService.resetStateForTest()
        DeviceMediaCapabilities.resetDynamicCacheForTest()
        IptvPlayerPool.resetDynamicCachesForTest()
        AppLocaleContext.invalidateCache()
        HeadUnsupportedCache.shared.clear()
        CalmWorkGate.resetForTest()
        resetDeviceLeases()
    }

    private fun resetDeviceLeases() {
        runCatching {
            val castLease = CastLease.device
            val lockField = CastLease::class.java.getDeclaredField("lock").apply { isAccessible = true }
            val attachedField = CastLease::class.java.getDeclaredField("attached").apply { isAccessible = true }
            val holderField = CastLease::class.java.getDeclaredField("holder").apply { isAccessible = true }
            val holderQuotaField = CastLease::class.java.getDeclaredField("holderQuota").apply { isAccessible = true }
            val unattendedField = CastLease::class.java.getDeclaredField("unattended").apply { isAccessible = true }
            synchronized(checkNotNull(lockField.get(castLease))) {
                attachedField.set(castLease, null)
                holderField.set(castLease, null)
                holderQuotaField.set(castLease, null)
                unattendedField.set(castLease, null)
            }
        }
        StreamCapacity.device.release(CastLease.device.owner)
        runCatching {
            val capacity = StreamCapacity.device
            val lockField = StreamCapacity::class.java.getDeclaredField("lock").apply { isAccessible = true }
            val leasesField = StreamCapacity::class.java.getDeclaredField("leases").apply { isAccessible = true }
            synchronized(checkNotNull(lockField.get(capacity))) {
                (leasesField.get(capacity) as? MutableMap<*, *>)?.clear()
            }
        }
    }

    companion object {
        /**
         * Resolves the `:app` module root using the Gradle-injected `dialbird.appDir` system
         * property first, falling back to `user.dir` heuristics for IDE runs (APP-P3-5).
         */
        fun resolveAppDir(): File {
            val prop = System.getProperty("dialbird.appDir")?.trim()
            if (!prop.isNullOrEmpty()) {
                val explicit = File(prop)
                if (explicit.isDirectory) return explicit
            }
            val cwd = File(System.getProperty("user.dir") ?: ".")
            return if (File(cwd, "src/main").isDirectory) cwd else File(cwd, "app")
        }

        /** Android strings generated from shared-ui by the `generateSharedStrings` build task. */
        fun resolveSharedStringsDir(): File {
            val explicit = System.getProperty("dialbird.sharedStringsDir")?.trim()
            return if (!explicit.isNullOrEmpty()) File(explicit)
            else File(resolveAppDir(), "build/generated/res/generateSharedStrings")
        }

        fun resolveAndroidDir(): File {
            val prop = System.getProperty("dialbird.androidDir")?.trim()
            if (!prop.isNullOrEmpty()) {
                val explicit = File(prop)
                if (explicit.isDirectory) return explicit
            }
            val appDir = resolveAppDir()
            return appDir.parentFile ?: appDir
        }
    }
}
