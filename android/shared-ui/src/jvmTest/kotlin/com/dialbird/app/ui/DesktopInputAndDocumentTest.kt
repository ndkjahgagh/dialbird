package com.dialbird.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import java.awt.Canvas
import java.awt.event.KeyEvent as AwtKeyEvent
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(InternalComposeUiApi::class)
class DesktopInputAndDocumentTest {
    @Before
    fun before() = resetJvmKeyRepeatState()

    @After
    fun after() = resetJvmKeyRepeatState()

    @Test
    fun heldX11KeySuppressesOnlyTheMatchingSyntheticRelease() {
        val component = Canvas()
        fun event(id: Int, at: Long, target: Canvas = component, code: Int = AwtKeyEvent.VK_RIGHT) =
            AwtKeyEvent(target, id, at, 0, code, AwtKeyEvent.CHAR_UNDEFINED)
        fun down() = KeyEvent(key = Key.DirectionRight, type = KeyEventType.KeyDown)
        val release = event(AwtKeyEvent.KEY_RELEASED, 500L)
        val next = event(AwtKeyEvent.KEY_PRESSED, 500L)

        assertFalse("Untracked events belong to their own window", JvmKeyRepeatTracker.handleAwtRelease(release, next))
        assertEquals(0, down().dialbirdRepeatCount)
        assertTrue(JvmKeyRepeatTracker.handleAwtRelease(release, next))
        val repeat = down()
        assertEquals(1, repeat.dialbirdRepeatCount)
        assertEquals("One event may cross several handlers", 1, repeat.dialbirdRepeatCount)
        for (other in listOf(
            event(AwtKeyEvent.KEY_PRESSED, 501L),
            event(AwtKeyEvent.KEY_PRESSED, 500L, Canvas()),
            event(AwtKeyEvent.KEY_PRESSED, 500L, code = AwtKeyEvent.VK_LEFT),
            null,
        )) {
            assertFalse(JvmKeyRepeatTracker.handleAwtRelease(release, other))
            assertEquals(0, down().dialbirdRepeatCount)
        }
    }

    @Test
    fun plusVariantsWorkWithoutTurningForwardDeleteIntoBackspace() {
        fun press(key: Key) = KeyEvent(key = key, type = KeyEventType.KeyDown)
        for (plus in listOf(Key.Plus, Key.Equals, Key.NumPadAdd)) assertTrue(press(plus).isPlusKey())
        assertFalse(press(Key.Minus).isPlusKey())
        assertTrue(press(Key.Backspace).isDeleteKey())
        assertFalse(press(Key.Delete).isDeleteKey())
        assertFalse(press(Key.NumPadDelete).isDeleteKey())
    }

    @Test
    fun nestedAndPendingPickersCannotOpenAnotherDialogAndCancellationFreesTheSlot() = runBlocking {
        val gate = DesktopDocumentGate()
        val caller = Job()
        val scope = CoroutineScope(coroutineContext + caller)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        assertTrue(gate.launch(scope) {
            calls += "first"
            assertFalse(gate.launch(scope) { calls += "nested" })
            entered.complete(Unit)
            release.await()
        })
        assertFalse(gate.launch(this) { calls += "queued" })
        withTimeout(5_000L) { entered.await() }
        assertFalse(gate.launch(this) { calls += "parallel" })
        caller.cancelAndJoin()
        assertFalse(gate.launch(scope) { calls += "cancelled" })
        assertTrue(gate.launch(this) { calls += "after" })
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf("first", "after"), calls)
    }

    @Test
    fun pickerChecksTheActualSelectedFileWhenWindowsIgnoresFiltering() {
        val root = Files.createTempDirectory("dialbird-documents-").toFile()
        try {
            val json = mimeTypesToAllowedExtensions(arrayOf("application/json"))
            val selected = root.resolve("backup.JsOn").apply { writeText("{}") }
            val wrong = root.resolve("backup.json.bak").apply { writeText("{}") }
            val directory = root.resolve("folder.json").apply { mkdir() }
            assertTrue(selected.isReadableDesktopDocument(json))
            assertFalse(wrong.isReadableDesktopDocument(json))
            assertFalse(directory.isReadableDesktopDocument(json))
            assertFalse(root.resolve("missing.json").isReadableDesktopDocument(json))
            val playlist = root.resolve("channels.M3U8").apply { writeText("#EXTM3U") }
            assertTrue(playlist.isReadableDesktopDocument(mimeTypesToAllowedExtensions(arrayOf("audio/x-mpegurl"))))
            val wildcard = mimeTypesToAllowedExtensions(arrayOf("*/*"))
            val noExtension = root.resolve("playlist").apply { writeText("#EXTM3U") }
            assertTrue(noExtension.isReadableDesktopDocument(wildcard))
            assertFalse(directory.isReadableDesktopDocument(wildcard))
        } finally {
            root.deleteRecursively()
        }
    }
}
