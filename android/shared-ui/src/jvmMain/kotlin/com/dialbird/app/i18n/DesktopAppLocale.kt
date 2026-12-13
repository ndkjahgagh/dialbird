package com.dialbird.app.i18n

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import org.jetbrains.compose.resources.DensityQualifier
import org.jetbrains.compose.resources.InternalResourceApi
import org.jetbrains.compose.resources.LanguageQualifier
import org.jetbrains.compose.resources.RegionQualifier
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.ThemeQualifier
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Desktop (JVM) in-app language support.
 *
 * Compose Multiplatform's default resource environment resolves `stringResource()` from
 * `java.util.Locale.getDefault()`. Android switches that through AppCompat's per-app locale;
 * desktop has no equivalent, so the in-app language picked in Settings is applied here:
 * the JVM default locale follows the selection (non-composable `getString()`, date/number
 * formatting) and [ProvideAppResourceLocale] pins the Compose resource environment so every
 * `stringResource()` recomposes in the selected language immediately.
 */
object DesktopAppLocale {

    private val capturedSystemLocale = AtomicReference<Locale?>()

    init {
        captureSystemLocaleIfNeeded()
    }

    /**
     * OS locale captured once before the app mutates [Locale.setDefault]; "System default"
     * restores it. Recovers the JVM startup locale from `user.language`/`user.country` if
     * another initializer mutated [Locale.setDefault] before [DesktopAppLocale] was loaded.
     */
    val systemLocale: Locale
        get() = captureSystemLocaleIfNeeded()

    fun captureSystemLocaleIfNeeded(locale: Locale = resolveInitialOsLocale()): Locale {
        capturedSystemLocale.compareAndSet(null, locale)
        return capturedSystemLocale.get() ?: locale
    }

    private fun resolveInitialOsLocale(): Locale {
        val currentDefault = Locale.getDefault()
        val propLang = System.getProperty("user.language")?.trim().orEmpty()
        if (propLang.isEmpty()) return currentDefault
        val propRegion = System.getProperty("user.country")?.trim()
            ?.ifEmpty { System.getProperty("user.region")?.trim().orEmpty() }
            .orEmpty()
        val propScript = System.getProperty("user.script")?.trim().orEmpty()
        val propVariant = System.getProperty("user.variant")?.trim().orEmpty()
        val matchesStartup = currentDefault.language.equals(propLang, ignoreCase = true) &&
            (propRegion.isEmpty() || currentDefault.country.equals(propRegion, ignoreCase = true))
        if (matchesStartup) return currentDefault
        return runCatching {
            Locale.Builder()
                .setLanguage(propLang)
                .apply {
                    if (propRegion.isNotEmpty()) setRegion(propRegion)
                    if (propScript.isNotEmpty()) setScript(propScript)
                    if (propVariant.isNotEmpty()) setVariant(propVariant)
                }
                .build()
        }.getOrDefault(currentDefault)
    }

    /** The supported UI locale for [languageTag]; blank/"system" resolves against [systemLocale]. */
    fun resolve(languageTag: String): Locale {
        val normalized = DialbirdLocales.normalizeTag(languageTag)
        val effective = normalized.ifEmpty { systemLocale.toLanguageTag() }
        return DialbirdLocales.resolveLocaleForTag(effective)
    }

    /**
     * Applies [languageTag] as the JVM default locale (restoring [systemLocale] for blank/"system")
     * and returns the resolved supported UI locale.
     */
    fun apply(languageTag: String): Locale {
        val baseSystemLocale = captureSystemLocaleIfNeeded()
        val normalized = DialbirdLocales.normalizeTag(languageTag)
        val target = if (normalized.isEmpty()) baseSystemLocale else Locale.forLanguageTag(normalized)
        if (Locale.getDefault() != target) {
            Locale.setDefault(target)
        }
        return resolve(languageTag)
    }
}

/**
 * Provides a Compose resource environment bound to [locale], so `stringResource()` /
 * `pluralStringResource()` beneath it resolve in the in-app language regardless of the JVM default.
 * The subtree is keyed on the locale so text cached in `remember {}` blocks is rebuilt too.
 *
 * Compose Multiplatform 1.8 keeps `LocalComposeEnvironment` / `ComposeEnvironment` Kotlin-internal, so the
 * override is installed reflectively. If a future CMP release renames them, the subtree still re-keys and
 * resolves through the JVM default locale, which [DesktopAppLocale.apply] keeps in sync with the selection.
 */
@OptIn(InternalResourceApi::class)
@Composable
fun ProvideAppResourceLocale(locale: Locale, content: @Composable () -> Unit) {
    key(locale.toLanguageTag()) {
        val dark = isSystemInDarkTheme()
        val density = LocalDensity.current.density
        val override = remember(locale, dark, density) {
            ComposeResourceStrings.newEnvironmentOrNull(
                language = LanguageQualifier(locale.language),
                region = RegionQualifier(locale.country),
                theme = ThemeQualifier.selectByValue(dark),
                density = DensityQualifier.selectByDensity(density),
            )?.let { env ->
                ComposeEnvironmentOverride.forEnvironment(env)
            }
        }
        if (override != null) {
            CompositionLocalProvider(override, content = content)
        } else {
            content()
        }
    }
}

/** Reflective bridge to CMP's Kotlin-internal `LocalComposeEnvironment` (public in bytecode). */
internal object ComposeEnvironmentOverride {
    private const val ENV_INTERFACE = "org.jetbrains.compose.resources.ComposeEnvironment"
    private const val ENV_FILE_CLASS = "org.jetbrains.compose.resources.ResourceEnvironmentKt"

    private class Bridge(
        val local: ProvidableCompositionLocal<Any?>,
        val environmentInterface: Class<*>,
    )

    private val bridge: Bridge? by lazy {
        runCatching {
            val envInterface = Class.forName(ENV_INTERFACE)
            val getter = Class.forName(ENV_FILE_CLASS).getMethod("getLocalComposeEnvironment")
            @Suppress("UNCHECKED_CAST")
            val local = getter.invoke(null) as ProvidableCompositionLocal<Any?>
            require(envInterface.methods.any { it.name == "rememberEnvironment" })
            Bridge(local, envInterface)
        }.getOrNull()
    }

    val isAvailable: Boolean get() = bridge != null

    /** A `LocalComposeEnvironment provides <fixed environment>` value, or null when the bridge is unavailable. */
    fun forEnvironment(environment: ResourceEnvironment): ProvidedValue<Any?>? {
        val b = bridge ?: return null
        val proxy = Proxy.newProxyInstance(b.environmentInterface.classLoader, arrayOf(b.environmentInterface)) { self, method, args ->
            when (method.name) {
                // @Composable rememberEnvironment(Composer, Int): the environment is already remembered by the caller.
                "rememberEnvironment" -> environment
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "AppLocaleComposeEnvironment($environment)"
                else -> null
            }
        }
        return b.local provides proxy
    }
}
