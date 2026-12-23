package com.dialbird.app.windows.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [DeferredCompanionPairingState] (`A6`), verifying fail-closed initial state,
 * lazy off-EDT resolution/caching of the native DVR agent command and pairing secret, and
 * retry behavior when the OS keyring is initially unavailable.
 */
class DeferredCompanionPairingStateTest {

    @Test
    fun startsFailClosedWithoutInvokingLoaders() {
        val secretCalls = AtomicInteger(0)
        val commandCalls = AtomicInteger(0)
        val resolvedCalls = AtomicInteger(0)

        val state = DeferredCompanionPairingState(
            isPackaged = true,
            secretLoader = {
                secretCalls.incrementAndGet()
                "pairing-secret-placeholder"
            },
            commandLoader = {
                commandCalls.incrementAndGet()
                "dialbird-dvr-agent" to listOf("--data-dir", "C:\\example")
            },
            onResolved = { resolvedCalls.incrementAndGet() },
        )

        assertNull(state.companionPairingSecret)
        assertFalse(state.dvrAgentAvailable)
        assertFalse(state.isCopyReady)
        assertFalse(state.snapshot.secretResolved)
        assertEquals(0, secretCalls.get())
        assertEquals(0, commandCalls.get())
        assertEquals(0, resolvedCalls.get())
    }

    @Test
    fun ensureLoadedResolvesOnceCachesAndNotifies() {
        val secretCalls = AtomicInteger(0)
        val commandCalls = AtomicInteger(0)
        val resolvedCalls = AtomicInteger(0)

        val state = DeferredCompanionPairingState(
            isPackaged = false,
            secretLoader = {
                secretCalls.incrementAndGet()
                "pairing-secret-placeholder"
            },
            commandLoader = {
                commandCalls.incrementAndGet()
                "dialbird-dvr-agent" to listOf("--data-dir", "/example")
            },
            onResolved = { resolvedCalls.incrementAndGet() },
        )

        val first = state.ensureLoaded()
        assertEquals("pairing-secret-placeholder", first.pairingSecret)
        assertTrue(first.dvrAgentAvailable)
        assertTrue(first.isCopyReady)
        assertTrue(first.secretResolved)
        assertTrue(state.isCopyReady)
        assertEquals(1, secretCalls.get())
        assertEquals(1, commandCalls.get())
        assertEquals(1, resolvedCalls.get())

        val second = state.ensureLoaded()
        assertEquals(first, second)
        assertEquals(1, secretCalls.get())
        assertEquals(1, commandCalls.get())
        assertEquals(1, resolvedCalls.get())
    }

    @Test
    fun unpackagedRunWithoutNativeAgentRemainsNotCopyReady() {
        val state = DeferredCompanionPairingState(
            isPackaged = false,
            secretLoader = { "pairing-secret-placeholder" },
            commandLoader = { null },
        )

        val snap = state.ensureLoaded()
        assertEquals("pairing-secret-placeholder", snap.pairingSecret)
        assertFalse(snap.dvrAgentAvailable)
        assertFalse(snap.isCopyReady)
        assertFalse(state.isCopyReady)
    }

    @Test
    fun nullSecretStaysFailClosedAndRetriesWithoutRedoingCommandLookup() {
        val secretCalls = AtomicInteger(0)
        val commandCalls = AtomicInteger(0)
        val resolvedCalls = AtomicInteger(0)

        val state = DeferredCompanionPairingState(
            isPackaged = true,
            secretLoader = {
                if (secretCalls.incrementAndGet() == 1) null else "recovered-placeholder"
            },
            commandLoader = {
                commandCalls.incrementAndGet()
                null
            },
            onResolved = { resolvedCalls.incrementAndGet() },
        )

        val first = state.ensureLoaded()
        assertNull(first.pairingSecret)
        assertTrue(first.dvrAgentAvailable)
        assertTrue(first.secretResolved)
        assertFalse(first.isCopyReady)
        assertEquals(1, secretCalls.get())
        assertEquals(1, commandCalls.get())
        assertEquals(1, resolvedCalls.get())

        val second = state.ensureLoaded()
        assertEquals("recovered-placeholder", second.pairingSecret)
        assertTrue(second.isCopyReady)
        assertEquals(2, secretCalls.get())
        assertEquals("Cached null native agent lookup must not repeat", 1, commandCalls.get())
        assertEquals(2, resolvedCalls.get())
    }

    @Test
    fun resetPublishesOnlyTheNewSecretAndNotifies() {
        val resolvedCalls = AtomicInteger(0)
        lateinit var state: DeferredCompanionPairingState
        var secretDuringRotation: String? = "unset"
        state = DeferredCompanionPairingState(
            isPackaged = true,
            secretLoader = { "old-placeholder" },
            commandLoader = { null },
            secretRotator = {
                secretDuringRotation = state.companionPairingSecret
                "new-placeholder"
            },
            onResolved = { resolvedCalls.incrementAndGet() },
        )
        state.ensureLoaded()

        assertTrue(state.resetPairing())
        assertNull("The old secret must not be copyable while it is being replaced", secretDuringRotation)
        assertEquals("new-placeholder", state.companionPairingSecret)
        assertTrue(state.isCopyReady)
        assertEquals("new-placeholder", state.ensureLoaded().pairingSecret)
        assertEquals(2, resolvedCalls.get())
    }

    @Test
    fun failedResetReportsFailureAndFallsBackToWhatTheVaultHolds() {
        var vaultSecret: String? = "old-placeholder"
        val state = DeferredCompanionPairingState(
            isPackaged = true,
            secretLoader = { vaultSecret },
            commandLoader = { null },
            secretRotator = { throw IllegalStateException("vault unavailable") },
        )
        state.ensureLoaded()

        assertFalse(state.resetPairing())
        assertEquals("old-placeholder", state.companionPairingSecret)

        vaultSecret = null
        assertFalse(state.resetPairing())
        assertNull(state.companionPairingSecret)
        assertFalse(state.isCopyReady)
    }
}
