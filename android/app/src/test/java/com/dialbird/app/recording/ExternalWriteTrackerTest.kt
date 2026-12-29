package com.dialbird.app.recording

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class ExternalWriteTrackerTest {
    @Test fun aPartialWriteCannotBeMistakenForAnEmptyRecording() {
        val state = ExternalWriteTracker()
        val disk = ByteArrayOutputStream()
        val stream = state.wrap(object : OutputStream() {
            override fun write(b: Int) {
                if (disk.size() == 188) throw IOException("Disconnected")
                disk.write(b)
            }
        })
        assertFalse(state.attempted)
        assertThrows(IOException::class.java) { stream.write(ByteArray(376)) }
        assertEquals(188, disk.size())
        assertTrue(state.attempted)
        assertEquals(0L, state.accepted)
    }
}
