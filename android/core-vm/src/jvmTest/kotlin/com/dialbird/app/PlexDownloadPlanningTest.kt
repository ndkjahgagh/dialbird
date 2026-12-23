package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.plex.PlexMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PlexDownloadPlanningTest {
    private val movie = PlexMediaItem(ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Movie")

    @Test
    fun refusedDownloadSettlesImmediately() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.setEnabledAppModules(EnabledAppModules(iptvLive = true, plex = false))
        val settled = AtomicInteger()
        store.enqueuePlexDownload(movie, onSettled = { settled.incrementAndGet() })
        assertEquals(1, settled.get())
    }

    @Test
    fun unreachableServerSettlesOnceAndReportsTheFailure() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.setEnabledAppModules(EnabledAppModules(iptvLive = true, plex = true))
        val settled = AtomicInteger()
        store.enqueuePlexDownload(movie, onSettled = { settled.incrementAndGet() })
        assertTrue(awaitCondition(timeoutMs = 10_000L) { settled.get() > 0 })
        assertEquals(1, settled.get())
        assertTrue(awaitCondition { store.toastState.value != null })
    }
}
