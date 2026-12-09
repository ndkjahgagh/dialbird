package com.dialbird.app.data.config

import okio.Path.Companion.toOkioPath
import java.io.File

fun StartupCatalogCache.save(
    enabled: Boolean,
    parentalEnabled: Boolean,
    target: File,
    snapshot: StartupCatalogSnapshot,
): Boolean = savePath(enabled, parentalEnabled, target.toOkioPath(), snapshot)

fun StartupCatalogCache.saveWithStats(
    enabled: Boolean,
    parentalEnabled: Boolean,
    target: File,
    snapshot: StartupCatalogSnapshot,
): Pair<Boolean, StartupCacheStats> = saveWithStatsPath(enabled, parentalEnabled, target.toOkioPath(), snapshot)

fun StartupCatalogCache.read(
    enabled: Boolean,
    parentalEnabled: Boolean,
    file: File,
): StartupCatalogSnapshot? = readPath(enabled, parentalEnabled, file.toOkioPath())

fun StartupCatalogCache.readWithStats(
    enabled: Boolean,
    parentalEnabled: Boolean,
    file: File,
): Pair<StartupCatalogSnapshot?, StartupCacheStats> = readWithStatsPath(enabled, parentalEnabled, file.toOkioPath())

fun StartupCatalogCache.clear(file: File, requireSuccess: Boolean = false) =
    clearPath(file.toOkioPath(), requireSuccess = requireSuccess)

fun StartupCatalogCache.stats(file: File): StartupCacheStats = statsPath(file.toOkioPath())
