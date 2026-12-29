package com.dialbird.app.recording

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.BuildConfig
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.DialbirdDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in with -e futureAlarms true on a disposable API 36 emulator with exact alarms denied.
 * Revoking this permission kills the app process. Keep this separate from the normal device run.
 */
@RunWith(AndroidJUnit4::class)
class FutureAlarmRetentionTest {
    @get:Rule val restorePreferences = com.dialbird.app.ui.RestoreDialbirdPreferencesRule()

    @Test fun permissionHintPreservesBothFutureStarts() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("futureAlarms") == "true")
        val isEmulatorHardware = Build.HARDWARE in setOf("ranchu", "goldfish", "cutf_cvm") ||
            Build.HARDWARE.startsWith("vsoc_")
        val allowNonEmulator = args.getString("allowNonEmulator") == "true"
        check((isEmulatorHardware || allowNonEmulator) && BuildConfig.DEBUG) {
            "FutureAlarmRetentionTest requires a disposable debug emulator or -e allowNonEmulator true " +
                "(hardware=${Build.HARDWARE}, debug=${BuildConfig.DEBUG})"
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val dao = DialbirdDatabase.getInstance(ctx).recordingDao()
        check(dao.getAllIncludingDismissed().isEmpty())
        assertFalse(RecordingScheduler.hasExactAccess(ctx))
        val prefs = AndroidSharedPreferencesStore(ctx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE))
        ModuleGatingPolicy.persistModules(prefs,
            EnabledAppModules(iptvLive = true, sportsHub = true, dvrRecordings = true), configured = true)
        assertTrue(RecordingScheduler.isDvrModuleEnabled(ctx))
        val now = System.currentTimeMillis()
        val items = (1..2).map { i ->
            Recording(channelId = "fixture-$i", sourceId = "fixture", channelTitle = "Station",
                groupKey = "group", feedKey = "feed", title = "Fixture $i",
                startMs = now + i * 600000L, endMs = now + 3600000L + i * 600000L)
        }
        fun pendingTimes(): Set<Long> {
            val dump = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("dumpsys alarm"),
            ).bufferedReader().use { it.readText() }
            val timestamp = Regex("origWhen (\\d{13})")
            return dump.lineSequence().filter {
                it.contains("RTC_WAKEUP #") && it.contains(ctx.packageName + "}")
            }.mapNotNull { timestamp.find(it)?.groupValues?.get(1)?.toLong() }.toSet()
        }
        try {
            items.forEach { dao.upsert(it) }
            repeat(2) {
                RecordingScheduler.reconcile(ctx)
                val times = pendingTimes()
                assertTrue("No control alarm found in dumpsys", items.last().startMs in times)
                for (item in items) {
                    assertTrue("Missing start " + item.startMs, item.startMs in times)
                    assertFalse("End replaced a future start", item.endMs in times)
                }
            }
            val first = items.first()
            RecordingScheduler.armFinalizationAlarm(ctx, first)
            val both = pendingTimes()
            assertTrue(first.startMs in both && first.endMs in both)
            RecordingScheduler.cancelAlarmForRecording(ctx, first.id)
            val remaining = pendingTimes()
            assertFalse(first.startMs in remaining || first.endMs in remaining)
            assertTrue(items.last().startMs in remaining)
        } finally {
            items.forEach {
                RecordingScheduler.cancelAlarmForRecording(ctx, it.id)
                dao.deleteIdle(it.id)
            }
        }
    }
}
