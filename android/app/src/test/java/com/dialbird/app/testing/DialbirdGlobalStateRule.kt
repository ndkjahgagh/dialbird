package com.dialbird.app.testing

import com.dialbird.app.CustomSeedApplier
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.ViewerTransport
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

    private fun resetSharedSingletons() {
        PlaybackActivityGate.resetForTests()
        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        CustomSeedApplier.seedAssetOpenerOverride = null
        ViewerTransport.resetForTests()
        VodDownloadService.setRunningForTest(false)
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
