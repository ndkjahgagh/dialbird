package com.dialbird.app.ui.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class WaveP34ASavedRecordingAppendTest {

    @Test
    fun m117_computeAppendedParts_handlesLateAppearingAndDisappearingNasLead() {
        // Case A: Initial [L1], later poll returns [NAS, L1] -> must NOT duplicate L1.
        assertEquals(
            emptyList<String>(),
            computeAppendedParts(
                committed = listOf("file:///rec/stream.ts"),
                refreshed = listOf("smb://nas/rec.ts", "file:///rec/stream.ts"),
            ),
        )
        // Case B: Initial [NAS, L1], NAS drops out and L2 arrives -> appends only L2.
        assertEquals(
            listOf("file:///rec/session-1/stream.ts"),
            computeAppendedParts(
                committed = listOf("smb://nas/rec.ts", "file:///rec/stream.ts"),
                refreshed = listOf("file:///rec/stream.ts", "file:///rec/session-1/stream.ts"),
            ),
        )
        // Case C: Initial [NAS, L1], later [NAS, L1, L2, L3] -> appends [L2, L3].
        assertEquals(
            listOf("file:///rec/session-1/stream.ts", "file:///rec/session-2/stream.ts"),
            computeAppendedParts(
                committed = listOf("smb://nas/rec.ts", "file:///rec/stream.ts"),
                refreshed = listOf(
                    "smb://nas/rec.ts",
                    "file:///rec/stream.ts",
                    "file:///rec/session-1/stream.ts",
                    "file:///rec/session-2/stream.ts",
                ),
            ),
        )
        // Case D: Empty committed takes distinct refreshed list.
        assertEquals(
            listOf("file:///a.ts", "file:///b.ts"),
            computeAppendedParts(
                committed = emptyList(),
                refreshed = listOf("file:///a.ts", "file:///b.ts", "file:///a.ts"),
            ),
        )
    }
}
