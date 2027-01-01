package com.dialbird.app.family

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FamilySurfaceHandoffTest {
    @Test
    fun ordinaryRetirementReturnsImmediatelyWhileDestructionWaitsForSurfaceOnly() {
        val handoff = FamilySurfaceHandoff()
        val detached = handoff.begin()
        assertTrue(handoff.isPending)
        assertFalse(handoff.awaitDestruction(0))
        assertFalse(handoff.complete(detached))
        detached.countDown()
        assertTrue(handoff.awaitDestruction(0))
        assertTrue(handoff.complete(detached))
        assertFalse(handoff.isPending)

        val replacement = handoff.begin()
        assertFalse(handoff.complete(detached))
        assertFalse(handoff.awaitDestruction(0))
        replacement.countDown()
        assertTrue(handoff.complete(replacement))
    }
}
