package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Every programme of an enabled source in the window, whichever channel it belongs to, in guide order. */
internal suspend fun DialbirdDatabase.storedProgramsInWindow(
    windowStartSec: Long,
    windowEndSec: Long,
): List<EpgProgramEntity> {
    val guideIds = ArrayList<String>()
    useReaderConnection { connection ->
        connection.usePrepared("SELECT DISTINCT tvgIdLower FROM epg_programs") { statement ->
            while (statement.step()) guideIds.add(statement.getText(0))
        }
    }
    return epgProgramDao().getProgramsForTvgsInWindow(guideIds, windowStartSec, windowEndSec)
}

/** Resolves exported Room schema JSON whether tests run from the `core-data` module or repo root. */
internal fun resolveSchemaFile(schemaVersion: Int): File {
    val relative = "schemas/com.dialbird.app.data.db.DialbirdDatabase/$schemaVersion.json"
    val candidates = listOf(
        File(relative),
        File("android/core-data/$relative"),
        File("core-data/$relative"),
    )
    return candidates.firstOrNull { it.isFile } ?: candidates.first()
}

/** Creates a database file exactly as the exported schema of an older version describes it. */
internal fun createSchemaDatabase(dbFile: File, schemaVersion: Int, populate: (SQLiteConnection) -> Unit) {
    val schema = Json.parseToJsonElement(
        resolveSchemaFile(schemaVersion).readText(),
    ).jsonObject["database"]!!.jsonObject
    val connection = BundledSQLiteDriver().open(dbFile.absolutePath)
    try {
        for (entity in schema["entities"]!!.jsonArray) {
            val obj = entity.jsonObject
            val table = obj["tableName"]!!.jsonPrimitive.content
            connection.execSQL(obj["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
            obj["indices"]?.jsonArray?.forEach { index ->
                connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
            }
            obj["contentSyncTriggers"]?.jsonArray?.forEach { trigger ->
                connection.execSQL(trigger.jsonPrimitive.content)
            }
        }
        for (query in schema["setupQueries"]!!.jsonArray) {
            connection.execSQL(query.jsonPrimitive.content)
        }
        populate(connection)
        connection.execSQL("PRAGMA user_version = $schemaVersion")
    } finally {
        connection.close()
    }
}
