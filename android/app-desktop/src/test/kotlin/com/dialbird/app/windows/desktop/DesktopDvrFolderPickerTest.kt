package com.dialbird.app.windows.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException

class DesktopDvrFolderPickerTest {

    @Test
    fun pickerFailureYieldsNoFolderInsteadOfEscaping() = runBlocking {
        assertNull(pickedFolderUriOrNull { throw IOException("volume offline") })
        assertNull(pickedFolderUriOrNull { null })
        val folder = File("recordings").absoluteFile
        assertEquals(folder.toURI().toString(), pickedFolderUriOrNull { folder })
    }

    @Test
    fun pickerCancellationStillPropagates() {
        assertThrows(CancellationException::class.java) {
            runBlocking { pickedFolderUriOrNull { throw CancellationException("window closed") } }
        }
    }
}
