package com.dialbird.app.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.os.Process
import android.system.Os
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class BackupExportDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sweepDeletesOnlyExpiredUnretainedExportFiles() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "backup-sweep-test-").toFile()
        try {
            val now = System.currentTimeMillis()
            val expired = now - TimeUnit.HOURS.toMillis(25)
            fun fixture(name: String, modified: Long = expired): File = File(dir, name).apply {
                writeText("fixture")
                assertTrue(setLastModified(modified))
            }
            val stale = fixture("dialbird_export_stale.tmp")
            val recent = fixture("dialbird_export_recent.tmp", now - TimeUnit.HOURS.toMillis(23))
            val retained = fixture("dialbird_export_retained.tmp")
            val otherPrefix = fixture("another_export_file.tmp")
            val otherSuffix = fixture("dialbird_export_archive.json")
            val nested = File(dir, "dialbird_export_nested.tmp").apply { assertTrue(mkdir()) }
            val child = File(nested, "dialbird_export_child.tmp").apply {
                writeText("nested")
                assertTrue(setLastModified(expired))
            }
            assertTrue(nested.setLastModified(expired))

            sweepStaleBackupExports(dir, retained.name)
            assertFalse(stale.exists())
            for (preserved in listOf(recent, retained, otherPrefix, otherSuffix, child)) {
                assertTrue(preserved.name, preserved.isFile)
            }
            sweepStaleBackupExports(dir)
            assertFalse(retained.exists())
            assertTrue(recent.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun launcherStagesOwnerOnlyExportAndRemovesItOnPickerCancellation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "backup-launcher-test-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getCacheDir(): File = dir
        }
        val picker = AtomicReference<Pair<Int, Intent>>()
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                picker.set(requestCode to contract.createIntent(context, input))
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val result = AtomicReference<DocumentSaveOutcome?>()
        val content = """{"test":"private export"}"""
        lateinit var save: (String, String) -> Unit
        try {
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context, LocalActivityResultRegistryOwner provides owner) {
                    save = rememberPlatformSaveTextDocumentLauncher { result.set(it) }
                }
            }
            compose.runOnIdle { save("fixture.json", content) }
            compose.waitUntil(timeoutMillis = 5_000) { picker.get() != null || result.get() != null }
            val (requestCode, intent) = requireNotNull(picker.get()) { "Export failed to open the document picker" }
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
            assertEquals("application/json", intent.type)
            assertEquals("fixture.json", intent.getStringExtra(Intent.EXTRA_TITLE))
            val staged = requireNotNull(dir.listFiles()).single()
            assertTrue(staged.name.startsWith("dialbird_export_") && staged.name.endsWith(".tmp"))
            val stat = Os.stat(staged.absolutePath)
            assertEquals(Process.myUid(), stat.st_uid)
            assertEquals(0x180, stat.st_mode and 0x1ff) // POSIX 0600
            assertEquals(content, staged.readText())

            compose.runOnIdle { assertTrue(registry.dispatchResult(requestCode, Activity.RESULT_CANCELED, null)) }
            compose.waitUntil(timeoutMillis = 5_000) { result.get() != null }
            assertEquals(DocumentSaveOutcome.CANCELLED, result.get())
            assertFalse(staged.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun launcherWritesStagedContentOnResultOkAndCleansUpTempFile() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "backup-launcher-ok-").toFile()
        val destFile = File(dir, "exported-output.json")
        val context = object : ContextWrapper(app) {
            override fun getCacheDir(): File = dir
        }
        val picker = AtomicReference<Pair<Int, Intent>>()
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                picker.set(requestCode to contract.createIntent(context, input))
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val result = AtomicReference<DocumentSaveOutcome?>()
        val content = """{"schemaVersion":7,"ok":true,"secret":"preserved"}"""
        lateinit var save: (String, String) -> Unit
        try {
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context, LocalActivityResultRegistryOwner provides owner) {
                    save = rememberPlatformSaveTextDocumentLauncher { result.set(it) }
                }
            }
            compose.runOnIdle { save("ok-fixture.json", content) }
            compose.waitUntil(timeoutMillis = 5_000) { picker.get() != null || result.get() != null }
            val (requestCode, _) = requireNotNull(picker.get()) { "Export failed to open document picker" }
            val staged = requireNotNull(dir.listFiles { f -> f.name.endsWith(".tmp") }).single()

            val okIntent = Intent().setData(android.net.Uri.fromFile(destFile))
            compose.runOnIdle { assertTrue(registry.dispatchResult(requestCode, Activity.RESULT_OK, okIntent)) }
            compose.waitUntil(timeoutMillis = 5_000) { result.get() != null }
            assertEquals(DocumentSaveOutcome.SAVED, result.get())
            assertEquals(content, destFile.readText())
            assertFalse("Staged temp export file must be removed after RESULT_OK write", staged.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun launcherReportsFailedAndCleansUpTempFileWhenDestinationStreamCannotOpen() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "backup-launcher-fail-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getCacheDir(): File = dir
        }
        val picker = AtomicReference<Pair<Int, Intent>>()
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                picker.set(requestCode to contract.createIntent(context, input))
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val result = AtomicReference<DocumentSaveOutcome?>()
        lateinit var save: (String, String) -> Unit
        try {
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context, LocalActivityResultRegistryOwner provides owner) {
                    save = rememberPlatformSaveTextDocumentLauncher { result.set(it) }
                }
            }
            compose.runOnIdle { save("fail-fixture.json", """{"test":"fail"}""") }
            compose.waitUntil(timeoutMillis = 5_000) { picker.get() != null || result.get() != null }
            val (requestCode, _) = requireNotNull(picker.get()) { "Export failed to open document picker" }
            val staged = requireNotNull(dir.listFiles { f -> f.name.endsWith(".tmp") }).single()

            // Unresolvable content authority causes ContentResolver.openOutputStream to throw/return null.
            val badIntent = Intent().setData(android.net.Uri.parse("content://com.dialbird.invalid.authority/doc/1"))
            compose.runOnIdle { assertTrue(registry.dispatchResult(requestCode, Activity.RESULT_OK, badIntent)) }
            compose.waitUntil(timeoutMillis = 5_000) { result.get() != null }
            assertEquals(DocumentSaveOutcome.FAILED, result.get())
            assertFalse("Staged temp export file must be cleaned up on write failure", staged.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
