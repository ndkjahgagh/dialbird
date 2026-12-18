package com.dialbird.app.data.config

import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StartupCatalogCacheBase

internal actual fun decodeStartupCatalogSnapshot(
    json: Json,
    file: Path,
    fs: FileSystem,
): StartupCatalogSnapshot? = runCatching {
    val raw = fs.read(file) { readUtf8() }
    json.decodeFromString(StartupCatalogSnapshot.serializer(), raw)
}.getOrNull()
