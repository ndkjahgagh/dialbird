package com.dialbird.app.vm.core

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.isChasePlayReady
import com.dialbird.app.recording.resolvePlaybackUris

/**
 * Android statics used by the DVR controller (RecordingScheduler, RecordingStorage, the
 * Recording context helpers, the SMB connection test and the "dialbird_prefs" DVR keys), so
 * the controller can be unit-tested on the JVM. [appContext] is only used by the NAS library
 * sync and auto-DVR evaluation bodies, which are not unit-tested.
 */
interface DvrPlatform {
    val appContext: Context

    fun putDvrPadding(pre: Int, post: Int)
    fun putCommercialSkipMode(mode: CommercialSkipMode)
    fun putCommercialJumpSec(sec: Int)

    suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording
    fun stopRecordingService(recordingId: String)
    suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult

    fun clearSafTreeUri()
    fun isSafTreeWritable(uri: Uri): Boolean
    fun persistSafTreeUri(uri: Uri): Boolean
    fun saveSafTreeUri(uri: Uri)
    fun describeConfiguredTree(): String?

    fun resolvePlaybackUris(item: Recording): List<Uri>
    fun isChasePlayReady(item: Recording): Boolean

    fun testSmbConnection(config: SmbDvrConfig): SmbTestResult
}

/** Production [DvrPlatform]: the exact calls MainViewModel made before the split. */
class AndroidDvrPlatform(
    private val app: Application,
    private val prefs: SharedPreferences,
) : DvrPlatform {
    override val appContext: Context get() = app

    override fun putDvrPadding(pre: Int, post: Int) {
        prefs.edit()
            .putInt("dvr_pre_padding_min", pre)
            .putInt("dvr_post_padding_min", post)
            .apply()
    }

    override fun putCommercialSkipMode(mode: CommercialSkipMode) {
        prefs.edit().putString("commercial_skip_mode", mode.name).apply()
    }

    override fun putCommercialJumpSec(sec: Int) {
        prefs.edit().putInt("commercial_jump_sec", sec).apply()
    }

    override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording =
        RecordingScheduler.schedule(
            context = app,
            item = item,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
        )

    override fun stopRecordingService(recordingId: String) {
        val ctx = app
        ctx.startService(RecordingScheduler.service(ctx, RecordingScheduler.STOP, recordingId))
    }

    override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult =
        RecordingScheduler.remove(app, item, forceRemoveRowOnly = forceRemoveRowOnly)

    override fun clearSafTreeUri() = RecordingStorage.clearSafTreeUri(app)
    override fun isSafTreeWritable(uri: Uri): Boolean = RecordingStorage.isSafTreeWritable(app, uri)
    override fun persistSafTreeUri(uri: Uri): Boolean = RecordingStorage.persistSafTreeUri(app, uri)
    override fun saveSafTreeUri(uri: Uri) = RecordingStorage.saveSafTreeUri(app, uri)
    override fun describeConfiguredTree(): String? = RecordingStorage.describeConfiguredTree(app)

    override fun resolvePlaybackUris(item: Recording): List<Uri> = item.resolvePlaybackUris(app)
    override fun isChasePlayReady(item: Recording): Boolean = item.isChasePlayReady(app)

    override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult = SmbRecordingStorage.testConnection(config)
}

/** The SMB DVR slice of [CredentialStore]. */
interface SmbDvrSecretStore {
    fun getSmbDvrConfig(): SmbDvrConfig
    fun setSmbDvrConfig(config: SmbDvrConfig)
    fun clearSmbDvrConfig()
}

class CredentialSmbDvrSecretStore(private val store: CredentialStore) : SmbDvrSecretStore {
    override fun getSmbDvrConfig(): SmbDvrConfig = store.getSmbDvrConfig()
    override fun setSmbDvrConfig(config: SmbDvrConfig) = store.setSmbDvrConfig(config)
    override fun clearSmbDvrConfig() = store.clearSmbDvrConfig()
}
