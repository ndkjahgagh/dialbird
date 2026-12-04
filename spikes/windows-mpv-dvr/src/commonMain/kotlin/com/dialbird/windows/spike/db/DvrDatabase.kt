package com.dialbird.windows.spike.db

import androidx.room.ConstructedBy
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "recording_jobs")
data class RecordingJobEntity(
    @PrimaryKey val id: String,
    val title: String,
    val channelName: String,
    val sourceUrl: String,
    val outputPath: String,
    val status: String,
    val startedAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val bytesWritten: Long,
    val durationMs: Long,
    val framesProcessed: Long,
    val errorMessage: String? = null
)

@Entity(tableName = "recording_progress_ticks")
data class RecordingTickEntity(
    @PrimaryKey(autoGenerate = true) val seqId: Long = 0,
    val recordingId: String,
    val tickIndex: Long,
    val bytesWritten: Long,
    val durationMs: Long,
    val recordedAtEpochMs: Long
)

@Dao
interface DvrDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertJob(job: RecordingJobEntity)

    @Query(
        "UPDATE recording_jobs SET status = :status, updatedAtEpochMs = :updatedAt, " +
            "bytesWritten = :bytesWritten, durationMs = :durationMs, " +
            "framesProcessed = :framesProcessed, errorMessage = :errorMessage " +
            "WHERE id = :id"
    )
    suspend fun updateJobProgress(
        id: String,
        status: String,
        updatedAt: Long,
        bytesWritten: Long,
        durationMs: Long,
        framesProcessed: Long,
        errorMessage: String?
    )

    @Insert
    suspend fun insertTick(tick: RecordingTickEntity)

    @Query("SELECT * FROM recording_jobs WHERE id = :id LIMIT 1")
    suspend fun getJob(id: String): RecordingJobEntity?

    @Query("SELECT * FROM recording_jobs ORDER BY startedAtEpochMs DESC")
    suspend fun listJobs(): List<RecordingJobEntity>

    @Query("SELECT * FROM recording_jobs ORDER BY startedAtEpochMs DESC")
    fun observeJobs(): Flow<List<RecordingJobEntity>>

    @Query("SELECT COUNT(*) FROM recording_progress_ticks WHERE recordingId = :recordingId")
    suspend fun countTicks(recordingId: String): Long

    @Query("SELECT * FROM recording_progress_ticks WHERE recordingId = :recordingId ORDER BY seqId DESC LIMIT 1")
    suspend fun latestTick(recordingId: String): RecordingTickEntity?
}

@Database(
    entities = [RecordingJobEntity::class, RecordingTickEntity::class],
    version = 1,
    exportSchema = true
)
@ConstructedBy(DvrDatabaseConstructor::class)
abstract class DvrDatabase : RoomDatabase() {
    abstract fun dvrDao(): DvrDao
}

@Suppress("NO_ACTUAL_FOR_EXPECT")
expect object DvrDatabaseConstructor : RoomDatabaseConstructor<DvrDatabase> {
    override fun initialize(): DvrDatabase
}
