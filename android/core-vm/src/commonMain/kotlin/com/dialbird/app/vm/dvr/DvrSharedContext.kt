package com.dialbird.app.vm.dvr

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.withProviderTitle
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.DvrScheduleFailure
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Shared runtime dependencies and policy helpers for the DVR controller delegates. */
internal class DvrSharedContext(
    val scope: CoroutineScope,
    val ui: UiStateAccess,
    val host: DvrHost,
    val platform: DvrPlatform,
    val secretStore: SmbDvrSecretStore,
    val dbProvider: () -> DialbirdDatabase,
    val configMutex: Mutex,
    val toasts: ToastController,
    val strings: Strings,
    val ioDispatcher: CoroutineDispatcher,
    val mainImmediate: CoroutineDispatcher,
    val nowMs: () -> Long,
    val sourceSecretProvider: SourceSecretProvider?,
    val dispatcharrDvrClient: DispatcharrDvrClient,
) {
    val db: DialbirdDatabase get() = dbProvider()

    fun showToast(msg: String) = toasts.showToast(msg)
    fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
    fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = strings.quantity(key, count, *args)

    /** D-45: platform schedulers throw typed failures; show the user's language instead of the English log text. */
    fun localizedScheduleFailure(failure: DvrScheduleFailure): String = when (failure.reason) {
        DvrScheduleErrorReason.WINDOW_ENDED -> str(VmStringKey.RECORDINGS_ERR_WINDOW_ENDED)
        DvrScheduleErrorReason.SOURCE_DISABLED -> str(VmStringKey.RECORDINGS_ERR_ENABLE_SOURCE)
        DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN -> str(VmStringKey.RECORDINGS_ERR_DUPLICATE_TIME)
        DvrScheduleErrorReason.CONNECTION_OVERLAP -> str(VmStringKey.RECORDINGS_ERR_CONNECTION_OVERLAP)
        DvrScheduleErrorReason.DEVICE_LIMIT -> str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, failure.limit)
        DvrScheduleErrorReason.MODULE_DISABLED,
        DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
        -> str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED)
    }

    fun reportDvrError(throwable: Throwable, showUserToast: Boolean = true) {
        if (throwable is DvrScheduleFailure) {
            if (showUserToast) showToast(localizedScheduleFailure(throwable))
            return
        }
        val detail = ControllerAccessPolicy.scrubErrorMessage(
            throwable = throwable,
            fallback = str(VmStringKey.ERR_RECORDING_SCHEDULE_FAILED),
        )
        if (showUserToast) {
            showToast(detail)
        }
    }

    private val dvrExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        reportDvrError(throwable, showUserToast = true)
    }

    fun launchDvr(
        context: CoroutineContext = EmptyCoroutineContext,
        silent: Boolean = false,
        block: suspend CoroutineScope.() -> Unit,
    ): Job = scope.launch(dvrExceptionHandler + context) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            reportDvrError(e, showUserToast = !silent)
        }
    }

    fun channelAllowedForState(
        channel: ChannelEntity,
        state: MainUiState,
        effRules: ParentRules = ParentalGate.effectiveRules(state.parent, state.activeProfile),
    ): Boolean {
        val customGroup = state.channelPrefs[channel.channelId]?.customGroup
        if (!ParentalGate.allowsChannel(channel, effRules, customGroup)) return false
        if (!host.allowsChannelWithPrefs(channel, effRules, state.channelPrefs, state.activeProfile)) return false
        val srcType = state.sources.firstOrNull { it.id == channel.sourceId }?.sourceType
        val forProfile = channel.withProviderTitle(host.resolveAuthoritativeChannel(channel))
        return ProfileController.allowsChannel(forProfile, state.activeProfile, customGroup, srcType)
    }
}
