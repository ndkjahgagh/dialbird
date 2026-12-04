package com.dialbird.app.recording

import okio.Path.Companion.toOkioPath
import java.io.File

fun MultipartTimeline.Companion.parseLocalHlsDurationMs(playlistFile: File): Long =
    parseLocalHlsDurationMsPath(playlistFile.toOkioPath())
