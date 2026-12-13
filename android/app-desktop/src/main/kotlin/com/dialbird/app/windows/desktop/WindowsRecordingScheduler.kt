package com.dialbird.app.windows.desktop

/**
 * The desktop [com.dialbird.app.vm.core.DvrPlatform] now lives in `:dvr-agent` so the headless agent daemon can
 * schedule Auto-DVR matches with exactly the same conflict, quota, padding-trim and OS-task logic as the GUI (D-22).
 */
typealias WindowsRecordingScheduler = com.dialbird.app.windows.agent.WindowsRecordingScheduler
