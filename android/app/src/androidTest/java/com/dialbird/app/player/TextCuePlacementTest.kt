package com.dialbird.app.player

import android.text.Layout
import androidx.media3.common.text.Cue
import org.junit.Assert.assertEquals
import org.junit.Test

class TextCuePlacementTest {
    @Test fun delayedTextPlacementSurvivesRoundTrip() {
        for ((line, type) in listOf(-1f to Cue.LINE_TYPE_NUMBER, -2f to Cue.LINE_TYPE_NUMBER, 0.7f to Cue.LINE_TYPE_FRACTION)) {
            val input = Cue.Builder().setText("Speaker").setLine(line, type)
                .setLineAnchor(Cue.ANCHOR_TYPE_END)
                .setPosition(1f).setPositionAnchor(Cue.ANCHOR_TYPE_END)
                .setTextAlignment(Layout.Alignment.ALIGN_OPPOSITE).build()
            val output = toTextCue(input, null).copy().toMedia3TextCue()
            assertEquals(line, output.line, 0f)
            assertEquals(type, output.lineType)
            assertEquals(input.position, output.position, 0f)
            assertEquals(input.lineAnchor, output.lineAnchor)
            assertEquals(input.positionAnchor, output.positionAnchor)
            assertEquals(input.textAlignment, output.textAlignment)
        }
    }
}
