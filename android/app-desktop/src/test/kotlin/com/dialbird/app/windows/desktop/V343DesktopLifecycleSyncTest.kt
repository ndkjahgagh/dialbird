package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncMessageResolver
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.SyncStringKey
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.i18n.ComposeSyncMessageResolver
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.vm.core.InProcessPeriodicSyncScheduler
import com.dialbird.app.vm.PeriodicRefreshOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/** v3.4.3 desktop lifecycle & sync: D-04, D-11, D-12, D-36, D-37. */
class V343DesktopLifecycleSyncTest {

    private class MemorySecrets : SourceSecretProvider {
        private val map = ConcurrentHashMap<String, SourceSecrets>()
        override fun getSecrets(sourceId: String): SourceSecrets = map[sourceId] ?: SourceSecrets()
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
            map[sourceId] = secrets
        }
        override fun deleteSecrets(sourceId: String) {
            map.remove(sourceId)
        }
        override fun allSecrets(): Map<String, SourceSecrets> = map.toMap()
        override fun markPendingDeletion(id: String) = Unit
        override fun pendingDeletions(): Set<String> = emptySet()
        override fun clearPendingDeletion(id: String) = Unit
    }

    private inline fun withPaths(block: (WindowsPlatformPaths, WindowsPreferencesStore) -> Unit) {
        val tempDir = Files.createTempDirectory("dialbird v343 lifecycle ").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            block(paths, WindowsPreferencesStore(paths))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** D-12: process-death SavedState must not survive a desktop relaunch (and 3.4.2 leftovers are purged). */
    @Test
    fun savedStateIsProcessScopedAndLegacyPersistedKeysArePurged() = withPaths { paths, prefs ->
        prefs.edit {
            putString("saved_state_${DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID}", "ch-legacy")
            putString("saved_state_${DialbirdStoreKeys.KEY_DIRECTORY_SEARCH}", "news")
            putString("saved_state_list_${DialbirdStoreKeys.KEY_MV_TILE_IDS}", "a\u0001b")
            putString("unrelated_pref", "kept")
        }
        val host = WindowsStorePlatformHost(paths = paths, prefs = prefs)
        assertFalse(prefs.contains("saved_state_${DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID}"))
        assertFalse(prefs.contains("saved_state_${DialbirdStoreKeys.KEY_DIRECTORY_SEARCH}"))
        assertFalse(prefs.contains("saved_state_list_${DialbirdStoreKeys.KEY_MV_TILE_IDS}"))
        assertEquals("kept", prefs.getString("unrelated_pref"))
        assertNull(host.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID))

        host.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, "ch-1")
        host.savedStateSetStringList(DialbirdStoreKeys.KEY_MV_TILE_IDS, listOf("x", "y"))
        assertEquals("ch-1", host.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID))
        assertEquals(listOf("x", "y"), host.savedStateGetStringList(DialbirdStoreKeys.KEY_MV_TILE_IDS))
        assertFalse(prefs.contains("saved_state_${DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID}"))

        // A relaunch (new host over the same prefs file) starts clean: no forced last-channel deep link.
        val relaunched = WindowsStorePlatformHost(paths = paths, prefs = WindowsPreferencesStore(paths))
        assertNull(relaunched.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID))
        assertNull(relaunched.savedStateGetStringList(DialbirdStoreKeys.KEY_MV_TILE_IDS))

        host.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        assertNull(host.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID))
    }

    /** D-36: desktop SyncRepository gets a localized message resolver and persisted extra-EPG scope prefs. */
    @Test
    fun desktopSyncRepositoryIsLocalizedAndPersistsExtraEpgScope() = withPaths { paths, prefs ->
        val scopePrefs = WindowsPreferencesStore(File(paths.rootDir, "extra-epg-scope.json"))
        val resolver = ComposeSyncMessageResolver { "es" }
        val host = WindowsStorePlatformHost(
            paths = paths,
            prefs = prefs,
            syncMessageResolver = resolver,
            extraEpgScopePrefs = scopePrefs,
        )
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val repo = host.createSyncRepository(db, MemorySecrets(), IptvHttpClient())
            assertSame(resolver, repo.privateField<SyncMessageResolver?>("messageResolver"))
            assertSame(scopePrefs, repo.privateField<PreferencesStore?>("extraEpgScopePrefs"))
        } finally {
            db.close()
        }
    }

    @Test
    fun composeSyncMessageResolverFollowsTheAppLanguage() {
        var tag = "es"
        val resolver = ComposeSyncMessageResolver { tag }
        val english = "Invalid playlist. Existing catalog retained."
        assertEquals(
            "Lista no válida. Se conservó el catálogo existente.",
            resolver.resolveString(SyncStringKey.ERR_INVALID_PLAYLIST, english),
        )
        assertEquals(
            "Se leyeron 3 entradas en vivo. No se pudo mostrar ninguna.",
            resolver.resolvePlural(SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN, 3, "fallback", 3),
        )
        tag = "en"
        assertEquals(english, resolver.resolveString(SyncStringKey.ERR_INVALID_PLAYLIST, "fallback"))
        // Every key resolves to real text in every shipped language.
        for (lang in listOf("en", "es", "fr", "pt-BR", "zh-CN", "hi", "ar")) {
            tag = lang
            for (key in SyncStringKey.entries) {
                val text = if (key.name.startsWith("PLURAL_")) {
                    resolver.resolvePlural(key, 2, "<fallback>", 2)
                } else {
                    resolver.resolveString(key, "<fallback>")
                }
                assertNotEquals("$lang/$key fell back to English", "<fallback>", text)
            }
        }
    }

    /** D-04: Settings' refresh interval/toggle drive the in-process scheduler instead of a no-op. */
    @Test
    fun schedulePeriodicSyncConfiguresTheInProcessScheduler() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val scheduler = InProcessPeriodicSyncScheduler(
                scope = scope,
                refresh = { PeriodicRefreshOutcome.NOT_DUE },
                initialDelayMs = 60_000L,
            )
            val platform = WindowsSourceSyncPlatform(
                playbackActiveProvider = { false },
                runningRecordingsProvider = { false },
                periodicScheduler = scheduler,
            )
            platform.schedulePeriodicSync(intervalHours = 6, enabled = true, allowMetered = false, forceUpdate = false)
            assertTrue(scheduler.enabled)
            assertTrue(scheduler.isRunning)
            assertEquals(6, scheduler.intervalHours)
            platform.schedulePeriodicSync(intervalHours = 6, enabled = false, allowMetered = false, forceUpdate = true)
            assertFalse(scheduler.enabled)
            assertFalse(scheduler.isRunning)
        } finally {
            scope.cancel()
        }
    }

    /** D-11: hidden-window reminders become localized tray notifications. */
    @Test
    fun desktopReminderAlarmsPostLocalizedTrayNotifications() {
        val posted = mutableListOf<Triple<String, String, String>>()
        val alarms = DesktopReminderAlarms(
            parental = ParentalControls(InMemoryPreferencesStore()),
            languageTagProvider = { "es" },
            notifier = { caption, body, reminder ->
                posted += Triple(caption, body, reminder.reminderId)
                true
            },
        )
        val reminder = ReminderEntity(
            reminderId = "epg_ch1_1",
            title = "Noticias de la noche",
            subtitle = "",
            channelId = "ch1",
            triggerEpochSec = 1L,
        )
        assertTrue("the in-process watcher times desktop reminders", alarms.schedule(reminder))
        assertFalse(alarms.warnsOnInexactAlarm())
        alarms.postNotificationNow(reminder)
        assertEquals(1, posted.size)
        assertEquals("Noticias de la noche", posted[0].first)
        assertEquals("Comienza pronto en Dialbird\nVer ahora", posted[0].second)
        assertEquals("epg_ch1_1", posted[0].third)

        val (caption, body) = DesktopReminderAlarms.notificationText(
            reminder.copy(title = "", subtitle = "Final", channelId = ""),
            "en",
        )
        assertEquals("Dialbird", caption)
        assertEquals("Final", body)
    }

    /** D-37: a stale cached JVM default zone is replaced by the OS zone and the UI revision is bumped. */
    @Test
    fun timeZoneRefresherPicksUpTheOperatingSystemZone() {
        val original = TimeZone.getDefault()
        try {
            DesktopTimeZoneRefresher.refresh()
            val osZone = TimeZone.getDefault().id
            assertFalse("unchanged zone must not bump the revision", DesktopTimeZoneRefresher.refresh())
            val stale = if (osZone == "Pacific/Kiritimati") "America/Godthab" else "Pacific/Kiritimati"
            TimeZone.setDefault(TimeZone.getTimeZone(stale))
            val before = SystemTimeZoneRevision.current
            assertTrue(DesktopTimeZoneRefresher.refresh())
            assertEquals(osZone, TimeZone.getDefault().id)
            assertEquals(before + 1, SystemTimeZoneRevision.current)
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> SyncRepository.privateField(name: String): T {
        val field = SyncRepository::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(this) as T
    }

    @Test
    fun timeZoneRefresherParsesJdkMappingsAndDoesNotClearGlobalPropertyDuringRefresh() {
        val sampleLines = listOf(
            "# OpenJDK Windows tzmappings sample",
            "Eastern Standard Time:001:America/New_York:",
            "Eastern Standard Time:CA:America/Toronto:",
            "Pacific Standard Time:001:America/Los_Angeles:",
        )
        assertEquals(
            "America/Toronto",
            DesktopTimeZoneRefresher.parseJdkTzMappings(sampleLines, "Eastern Standard Time", "CA"),
        )
        assertEquals(
            "America/New_York",
            DesktopTimeZoneRefresher.parseJdkTzMappings(sampleLines, "Eastern Standard Time", "US"),
        )

        val original = TimeZone.getDefault()
        val originalProp = System.getProperty("user.timezone")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
            System.setProperty("user.timezone", "America/Chicago")
            val observedPropDuringDetect = mutableListOf<String?>()
            val changed = DesktopTimeZoneRefresher.refresh {
                // VP2-DSK-06: user.timezone must never be blanked globally during detection.
                observedPropDuringDetect += System.getProperty("user.timezone")
                "America/New_York"
            }
            assertTrue(changed)
            assertEquals(listOf("America/Chicago"), observedPropDuringDetect)
            assertEquals("America/New_York", TimeZone.getDefault().id)
        } finally {
            TimeZone.setDefault(original)
            if (originalProp != null) System.setProperty("user.timezone", originalProp) else System.clearProperty("user.timezone")
        }
    }

    @Test
    fun eachTimeZoneChangeReconcilesDvrTasksOnceEvenAfterAFailure() = kotlinx.coroutines.runBlocking {
        var runs = 0
        reconcileDvrOnTimeZoneChange(flowOf(4, 4, 5, 5, 6)) {
            runs++
            if (runs == 1) throw java.io.IOException("scheduler unavailable")
        }
        assertEquals(2, runs)
    }

    @Test
    fun rejectedTrayDeliveryIsReportedToWatcher() = kotlinx.coroutines.runBlocking {
        val alarms = DesktopReminderAlarms(
            parental = ParentalControls(InMemoryPreferencesStore()),
            languageTagProvider = { "en" },
            notifier = { _, _, _ -> false },
            notificationScope = this,
        )
        val reminder = ReminderEntity(reminderId = "denied", title = "Subject",
            subtitle = "", channelId = "ch1", triggerEpochSec = 1L)
        assertTrue(!alarms.postNotificationConfirmed(reminder))
        assertTrue(!alarms.postNotificationNow(reminder))
    }

    @Test
    fun desktopReminderAlarmsDispatchesWhenScopeProvided() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val received = java.util.concurrent.atomic.AtomicReference<Pair<String, String>?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val alarms = DesktopReminderAlarms(
                parental = ParentalControls(InMemoryPreferencesStore()),
                languageTagProvider = { "en" },
                notifier = { caption, body, _ ->
                    received.set(caption to body)
                    latch.countDown()
                    true
                },
                notificationScope = scope,
            )
            alarms.postNotificationNow(
                ReminderEntity(
                    reminderId = "async-1",
                    title = "Kickoff",
                    subtitle = "",
                    channelId = "ch-1",
                    triggerEpochSec = 10L,
                ),
            )
            assertTrue("async reminder notification must complete", latch.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("Kickoff", received.get()?.first)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun preferenceWriterCloseFlushesDebouncedWritesImmediatelyWithoutWaitingForDelay() {
        val writer = DesktopPreferenceWriter()
        val written = java.util.concurrent.atomic.AtomicInteger(0)
        val startNs = System.nanoTime()
        writer.queue("vol", delayMs = 60_000L) {
            written.set(77)
        }
        writer.close()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals("VP2-DSK-09: debounced write must flush on close()", 77, written.get())
        assertTrue("close() must flush immediately instead of waiting 60s (took ${elapsedMs}ms)", elapsedMs < 5_000L)
    }
}
