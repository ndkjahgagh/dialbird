package com.dialbird.app.vm

import com.dialbird.app.ToastAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ToastControllerTest {
    private val dispatcher = StandardTestDispatcher()

    private val scopes = mutableListOf<CoroutineScope>()

    @BeforeTest fun setUp() { Dispatchers.setMain(dispatcher) }
    @AfterTest fun tearDown() {
        scopes.forEach { it.cancel() }
        scopes.clear()
        Dispatchers.resetMain()
    }

    private fun TestScope.newController(): Pair<ToastController, CoroutineScope> {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        scopes += parent
        return ToastController(parent, mainImmediate = dispatcher) to parent
    }

    @Test fun plainToastAutoDismissesAfter3200ms() = runTest(dispatcher) {
        val (c, parent) = newController()
        c.showToast("hello")
        runCurrent()
        assertEquals("hello", c.state.value?.message)
        advanceTimeBy(3_199); runCurrent()
        assertEquals("hello", c.state.value?.message)
        advanceTimeBy(2); runCurrent()
        assertNull(c.state.value)
        parent.cancel()
    }

    @Test fun actionToastAutoDismissesAfter6000ms() = runTest(dispatcher) {
        val (c, parent) = newController()
        c.showToast("undo?", ToastAction("Undo") {})
        runCurrent()
        advanceTimeBy(5_999); runCurrent()
        assertEquals("undo?", c.state.value?.message)
        advanceTimeBy(2); runCurrent()
        assertNull(c.state.value)
        parent.cancel()
    }

    @Test fun newerToastReplacesOlderAndResetsTimer() = runTest(dispatcher) {
        val (c, parent) = newController()
        c.showToast("first"); runCurrent()
        advanceTimeBy(3_000); runCurrent()
        c.showToast("second"); runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals("second", c.state.value?.message)
        advanceTimeBy(2_201); runCurrent()
        assertNull(c.state.value)
        parent.cancel()
    }

    @Test fun pausedToastStaysThenResumesWithShorterTimer() = runTest(dispatcher) {
        val (c, parent) = newController()
        c.showToast("focus me"); runCurrent()
        c.setToastDismissPaused(true); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertEquals("focus me", c.state.value?.message)
        c.setToastDismissPaused(false); runCurrent()
        advanceTimeBy(2_499); runCurrent()
        assertEquals("focus me", c.state.value?.message)
        advanceTimeBy(2); runCurrent()
        assertNull(c.state.value)
        parent.cancel()
    }

    @Test fun invokeActionClearsAndRunsCallbackOnce() = runTest(dispatcher) {
        val (c, parent) = newController()
        var calls = 0
        c.showToast("x", ToastAction("Do") { calls++ }); runCurrent()
        c.invokeToastAction(); runCurrent()
        assertNull(c.state.value)
        assertEquals(1, calls)
        c.invokeToastAction(); runCurrent()
        assertEquals(1, calls)
        parent.cancel()
    }

    @Test fun dismissClearsImmediately() = runTest(dispatcher) {
        val (c, parent) = newController()
        c.showToast("bye"); runCurrent()
        c.dismissToast(); runCurrent()
        assertNull(c.state.value)
        parent.cancel()
    }

    @Test fun cancellingParentCancelsPendingDismiss() = runTest(dispatcher) {
        val (c, parent) = newController()
        c.showToast("stay"); runCurrent()
        parent.cancel()
        advanceTimeBy(10_000); runCurrent()
        assertTrue(c.state.value?.message == "stay")
    }
}
