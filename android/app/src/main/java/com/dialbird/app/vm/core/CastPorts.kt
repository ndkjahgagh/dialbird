package com.dialbird.app.vm.core

import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.cast.DialbirdCastController
import com.dialbird.app.cast.UnattendedCastSession
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest

/**
 * The Cast SDK surface that the cast session controller and the VM player core use. Production is
 * [DialbirdCastDevice], a straight delegate over [DialbirdCastController]; JVM tests use a fake.
 */
interface CastDevice {
    val state: StateFlow<CastSessionUiState>
    val progress: StateFlow<CastPlaybackProgress>

    var onSessionConnected: ((deviceName: String, isResume: Boolean) -> Unit)?
    var onSessionDisconnected: ((lastPositionMs: Long, lastDurationMs: Long) -> Unit)?
    var onMediaError: ((CastErrorReason) -> Unit)?
    var onMediaEnded: (() -> Unit)?
    var onMediaCanceled: ((lastPositionMs: Long, lastDurationMs: Long) -> Unit)?
    var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)?
    var onInitializedWithoutConnectedSession: (() -> Unit)?
        get() = null
        set(_) = Unit

    fun currentRemoteTargetRef(): CastTargetRef?
    fun currentRemoteContentHash(): String?
    fun isRemoteMediaIdle(): Boolean
    fun isAwaitingResumeHydration(): Boolean
    fun currentSessionId(): String?
    fun currentDeviceId(): String? = null
    fun checkSupportWithoutInit(isTvDevice: Boolean): Boolean = false
    fun initializeIfAllowed(isTvDevice: Boolean)
    fun hasActiveRemoteMedia(): Boolean
    fun load(payload: CastMediaPayload): Boolean
    fun togglePlayPause()
    fun seekRelative(deltaMs: Long)
    fun seekTo(positionMs: Long)
    fun setVolume(volume: Double)
    fun adjustVolume(delta: Double)
    fun toggleMute()
    fun stopRemoteMedia()
    fun disconnect(stopCasting: Boolean = true, notifyDisconnected: Boolean = false)
    fun handleVolumeKeyEvent(event: KeyEvent): Boolean
    fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean)
    /** Observes the running session independently of this device, which is about to be released. Null if there is none. */
    fun watchUnattended(ref: CastTargetRef, onFinished: (sessionEnded: Boolean) -> Unit): UnattendedCastSession? = null
    fun release()
}

/** Delegates every member to the real [DialbirdCastController]. */
class DialbirdCastDevice(private val controller: DialbirdCastController) : CastDevice {
    override val state: StateFlow<CastSessionUiState> get() = controller.state
    override val progress: StateFlow<CastPlaybackProgress> get() = controller.progress

    override var onSessionConnected: ((deviceName: String, isResume: Boolean) -> Unit)?
        get() = controller.onSessionConnected
        set(value) { controller.onSessionConnected = value }
    override var onSessionDisconnected: ((lastPositionMs: Long, lastDurationMs: Long) -> Unit)?
        get() = controller.onSessionDisconnected
        set(value) { controller.onSessionDisconnected = value }
    override var onMediaError: ((CastErrorReason) -> Unit)?
        get() = controller.onMediaError
        set(value) { controller.onMediaError = value }
    override var onMediaEnded: (() -> Unit)?
        get() = controller.onMediaEnded
        set(value) { controller.onMediaEnded = value }
    override var onMediaCanceled: ((lastPositionMs: Long, lastDurationMs: Long) -> Unit)?
        get() = controller.onMediaCanceled
        set(value) { controller.onMediaCanceled = value }
    override var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)?
        get() = controller.onRemoteMediaHydrated
        set(value) { controller.onRemoteMediaHydrated = value }
    override var onInitializedWithoutConnectedSession: (() -> Unit)?
        get() = controller.onInitializedWithoutConnectedSession
        set(value) { controller.onInitializedWithoutConnectedSession = value }

    override fun currentRemoteTargetRef(): CastTargetRef? = controller.currentRemoteTargetRef()
    override fun currentRemoteContentHash(): String? = controller.currentRemoteContentHash()
    override fun isRemoteMediaIdle(): Boolean = controller.isRemoteMediaIdle()
    override fun isAwaitingResumeHydration(): Boolean = controller.isAwaitingResumeHydration()
    override fun currentSessionId(): String? = controller.currentSessionId()
    override fun currentDeviceId(): String? = controller.currentDeviceId()
    override fun checkSupportWithoutInit(isTvDevice: Boolean): Boolean = controller.checkSupportWithoutInit(isTvDevice)
    override fun initializeIfAllowed(isTvDevice: Boolean) = controller.initializeIfAllowed(isTvDevice)
    override fun hasActiveRemoteMedia(): Boolean = controller.hasActiveRemoteMedia()
    override fun load(payload: CastMediaPayload): Boolean = controller.load(payload)
    override fun togglePlayPause() = controller.togglePlayPause()
    override fun seekRelative(deltaMs: Long) = controller.seekRelative(deltaMs)
    override fun seekTo(positionMs: Long) = controller.seekTo(positionMs)
    override fun setVolume(volume: Double) = controller.setVolume(volume)
    override fun adjustVolume(delta: Double) = controller.adjustVolume(delta)
    override fun toggleMute() = controller.toggleMute()
    override fun stopRemoteMedia() = controller.stopRemoteMedia()
    override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) =
        controller.disconnect(stopCasting = stopCasting, notifyDisconnected = notifyDisconnected)
    override fun handleVolumeKeyEvent(event: KeyEvent): Boolean = controller.handleVolumeKeyEvent(event)
    override fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) =
        controller.showRoutePicker(activity, isDarkPalette)
    override fun watchUnattended(ref: CastTargetRef, onFinished: (sessionEnded: Boolean) -> Unit): UnattendedCastSession? =
        controller.watchUnattended(ref, onFinished)
    override fun release() = controller.release()
}

/** The "dialbird_prefs" keys the cast session uses (persisted target ref + credential warning ack). */
interface CastPrefs {
    fun lastCastSessionId(): String?
    fun lastCastRefJson(): String?
    /** One edit: remove the ref JSON and the session id, then apply(). */
    fun clearLastCastRef()
    /** One edit: put the ref JSON and the session id, then apply(). */
    fun putLastCastRef(json: String, sessionId: String)
    /** The saved session that a background reconnect could not reach. Reset when the saved reference changes. */
    fun unreachableCastSessionId(): String? = null
    fun markCastSessionUnreachable(sessionId: String) = Unit
    fun isCastWarningAcknowledged(scopeKey: String): Boolean
    fun acknowledgeCastWarning(scopeKey: String)
}

class SharedPrefsCastPrefs(private val prefs: SharedPreferences) : CastPrefs {
    override fun lastCastSessionId(): String? = prefs.getString(KEY_LAST_CAST_SESSION_ID, null)
    override fun lastCastRefJson(): String? = prefs.getString(KEY_LAST_CAST_REF_JSON, null)
    override fun clearLastCastRef() {
        prefs.edit {
            remove(KEY_LAST_CAST_REF_JSON)
            remove(KEY_LAST_CAST_SESSION_ID)
            remove(KEY_UNREACHABLE_CAST_SESSION_ID)
        }
    }
    override fun putLastCastRef(json: String, sessionId: String) {
        prefs.edit {
            putString(KEY_LAST_CAST_REF_JSON, json)
            putString(KEY_LAST_CAST_SESSION_ID, sessionId)
            remove(KEY_UNREACHABLE_CAST_SESSION_ID)
        }
    }
    override fun unreachableCastSessionId(): String? = prefs.getString(KEY_UNREACHABLE_CAST_SESSION_ID, null)
    override fun markCastSessionUnreachable(sessionId: String) {
        prefs.edit { putString(KEY_UNREACHABLE_CAST_SESSION_ID, sessionId) }
    }
    override fun isCastWarningAcknowledged(scopeKey: String): Boolean {
        val key = scopePrefKey(scopeKey) ?: return false
        return prefs.getBoolean(key, false)
    }
    override fun acknowledgeCastWarning(scopeKey: String) {
        val key = scopePrefKey(scopeKey) ?: return
        prefs.edit { putBoolean(key, true) }
    }

    companion object {
        const val KEY_LAST_CAST_REF_JSON = "last_cast_target_ref_json"
        const val KEY_LAST_CAST_SESSION_ID = "last_cast_session_id"
        private const val KEY_UNREACHABLE_CAST_SESSION_ID = "last_cast_unreachable_session_id"
        internal const val KEY_WARNING_ACK_PREFIX = "cast_credential_warning_ack_v3_"

        internal fun scopePrefKey(scopeKey: String): String? {
            val clean = scopeKey.trim()
            if (clean.isEmpty()) return null
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(clean.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return "$KEY_WARNING_ACK_PREFIX$digest"
        }
    }
}
