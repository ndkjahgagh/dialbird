package com.dialbird.app.windows.agent

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.windows.WindowsPlatformPaths

internal suspend fun seedCompanionOwner(paths: WindowsPlatformPaths) {
    val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
    try {
        db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Owner"))
    } finally {
        db.close()
    }
}
