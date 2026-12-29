package com.dialbird.app.ui

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import com.dialbird.app.MainActivity
import com.dialbird.app.MainViewModel
import com.dialbird.app.family.FamilySession
import org.junit.Assert.assertTrue

/** Only for player tests. FamilyEntry has separate tests and does not own a player store. */
internal fun ActivityScenario<MainActivity>.enterPlayerForTest(): MainViewModel {
    // Mirror the successful entry callback and retain the in-memory session across recreation.
    // This fixture is compiled only into the instrumentation APK. No PIN or preference is changed.
    onActivity { activity ->
        ViewModelProvider(activity)[FamilySession::class.java].apply {
            adult = true
            pendingLaunch = true
        }
    }
    recreate()
    lateinit var player: MainViewModel
    onActivity { activity ->
        player = ViewModelProvider(activity)[MainViewModel::class.java]
        assertTrue("The player activity must be in the foreground", player.store.isHostForeground)
    }
    return player
}
