package com.dialbird.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MpvSurfaceOwnershipTest {
    private val state = MpvNativeSurfaceState()
    private val calls = mutableListOf<String>()

    private fun render(lease: MpvNativeSurfaceState.Lease, valid: Boolean = true) {
        state.attachOrResize(
            lease,
            isValid = { valid },
            attach = { calls.add("attach") },
            resize = { calls.add("resize") },
            restoreOutput = { calls.add("vo") },
        )
    }

    @Test
    fun changedBeforeCreatedAndRepeatedUpdatesAttachOnlyOnce() {
        val first = state.acquire {}
        render(first, valid = false)
        assertTrue(calls.isEmpty())
        render(first)
        val created = state.acquire {}
        assertSame(first, created)
        render(created)
        assertEquals(listOf("attach", "resize", "vo", "resize"), calls)
        assertSame(first, state.retire())
        assertFalse(first.awaitRelease(0))
        state.finishDetach(first)
        assertTrue(first.awaitRelease(0))
    }

    @Test
    fun queuedResizeAndAttachCannotFollowAReplacementIntoItsSurface() {
        val executor = MpvSerialExecutor(0, 1L)
        val gate = CountDownLatch(1)
        var primaryFailure: Throwable? = null
        try {
            val old = state.acquire {}
            assertTrue(executor.submit {
                gate.await(5, TimeUnit.SECONDS)
                render(old)
            })
            val pending = state.retire()
            assertTrue(executor.submit { state.finishDetach(pending) })
            val replacement = state.acquire {}
            assertNotSame(old, replacement)
            assertTrue(executor.submit { render(replacement) })
            assertTrue(executor.submit { render(old) })
            assertFalse(old.awaitRelease(0))
            gate.countDown()
            assertTrue(old.awaitRelease(5_000L))
            assertEquals(true, executor.querySync(timeoutMs = 5_000L) { state.attached })
            assertEquals(listOf("attach", "resize", "vo"), calls)
            assertFalse(replacement.awaitRelease(0))
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            gate.countDown()
            executor.dispose(quiesce = { state.finishDisposal() }, destroy = {})
            val destroyed = executor.awaitDestroy(5_000L)
            if (!destroyed) {
                val teardownError = AssertionError("MpvSerialExecutor did not destroy within 5s")
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(teardownError)
                } else {
                    throw teardownError
                }
            }
        }
    }

    @Test
    fun retirementDuringAttachSuppressesFurtherRendererCalls() {
        val lease = state.acquire {}
        state.attachOrResize(
            lease,
            isValid = { true },
            attach = { state.retire() },
            resize = { error("resize of retired surface") },
            restoreOutput = { error("vo restored on retired surface") },
        )
        assertTrue(state.attached)
        assertFalse(lease.awaitRelease(0))
        state.finishDetach(lease)
        assertTrue(lease.awaitRelease(0))
    }

    @Test
    fun disposalAcknowledgesEveryRetiredAndActiveSurfaceOnlyOnce() {
        val released = mutableListOf<MpvNativeSurfaceState.Lease>()
        val first = state.acquire { released.add(it) }
        state.retire()
        val last = state.acquire { released.add(it) }
        state.finishDisposal()
        state.finishDetach(first)
        state.finishDisposal()
        assertEquals(listOf(first, last), released)
        assertTrue(first.awaitRelease(0))
        assertTrue(last.awaitRelease(0))
        render(last)
        assertTrue(calls.isEmpty())
    }
}
