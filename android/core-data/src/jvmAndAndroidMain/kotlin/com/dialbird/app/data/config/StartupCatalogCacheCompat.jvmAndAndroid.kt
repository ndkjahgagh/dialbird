package com.dialbird.app.data.config

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import java.io.File

@OptIn(ExperimentalSerializationApi::class)
internal actual fun decodeStartupCatalogSnapshot(
    json: Json,
    file: Path,
    fs: FileSystem,
): StartupCatalogSnapshot? = runCatching {
    fs.read(file) {
        json.decodeFromStream(StartupCatalogSnapshot.serializer(), inputStream())
    }
}.getOrNull()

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
