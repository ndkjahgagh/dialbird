package com.dialbird.app.apple

/**
 * Test-only helper triggering Kotlin/Native's tracing GC from Apple debug-framework tests
 * verifying weak-reference deallocation of Swift subclasses inheriting from `KotlinBase`
 * (`ApplePlaybackEngine`, `ApplePlayerSlotHandle`).
 *
 * Linked ONLY into DEBUG frameworks (`linkDebugFramework*`); excluded from Release/TestFlight builds.
 */
object AppleRuntimeGcHelper {
    @OptIn(kotlin.native.runtime.NativeRuntimeApi::class)
    fun collect() {
        kotlin.native.runtime.GC.collect()
    }
}
