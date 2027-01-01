package com.dialbird.app.vm

import com.dialbird.app.ReminderBannerState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.SynchronizedVmSet
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Follow IDs end with the full channel ID and provider timestamp. Both the channel
 * and rule can contain underscores, so match the exact suffix instead of a prefix. */
fun ReminderEntity.followRuleId(): String? {
    if (!reminderId.startsWith("follow_") || reminderId.substringAfterLast('_').toLongOrNull() == null) return null
    val head = reminderId.substringBeforeLast('_').removePrefix("follow_")
    val suffix = "_$channelId"
    return if (head.endsWith(suffix)) head.removeSuffix(suffix).takeIf { it.isNotBlank() } else null
}

private fun isMissed(triggerSec: Long, nowSec: Long): Boolean = triggerSec < nowSec - 15L

/** What the reminder domain needs from the rest of MainViewModel. Never called from construction. */
interface ReminderHost {
    fun isHostForeground(): Boolean
    fun isSavedRecordingOpen(): Boolean
    /** enabledChannelsById[channelId] */
    fun enabledChannel(channelId: String): ChannelEntity?
    /** enabledChannelsById.containsKey(channelId) */
    fun hasEnabledChannel(channelId: String): Boolean
    /** allowsChannelIdWithPrefs(channelId) */
    fun allowsChannelId(channelId: String): Boolean
    /** The same rules for a channel read from the database, for use before the catalog is in memory. */
    fun allowsStoredChannel(channel: ChannelEntity, customGroup: String?): Boolean = false
    suspend fun allowsProgramme(reminder: ReminderEntity, rules: ParentRules): Boolean =
        !ReminderProgrammePolicy.needsRating(reminder, rules)
    /** openChannelInSinglePlayer(channel, gameId) */
    fun tune(channel: ChannelEntity, gameId: String?)

    /**
     * True while the app keeps running but its window cannot be seen (desktop hide-to-tray or minimized).
     * Due reminders are then delivered through [ReminderAlarms.postNotificationNow] instead of the in-app
     * banner, and the banner countdown never auto-tunes a channel into the hidden window.
     */
    fun isHostWindowHidden(): Boolean = false
}

/**
 * Foreground reminder watcher, due-reminder banner + 15 s countdown, the foreground alarm
 * handoff (ForegroundReminderCoordinator) and schedule/cancel/acknowledge.
 * Moved verbatim from MainViewModel; dispatchers, clock and SDK level are injectable with
 * production defaults equal to what the VM used.
 */
class ReminderController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: ReminderHost,
    private val store: ReminderStore,
    private val alarms: ReminderAlarms,
    private val toasts: ToastController,
    private val strings: Strings,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    private val missedBannerAutoDismissMs: Long = 60_000L,
    private val watcherPollIntervalMs: Long = 10_000L,
) : DomainController(parent) {
    private var exactAlarmReminderWarned = false
    private var reminderTickerJob: Job? = null
    private var reminderCountdownJob: Job? = null
    private val autoDismissedMissedIds = LinkedHashSet<String>()

    /** Pending reminders whose system request was withdrawn, or may have been by an earlier process. */
    private val withdrawnDeliveries = SynchronizedVmSet<String>()
    private val deliveryAccessMutex = Mutex()
    private var deliveryAccessJob: Job? = null

    /**
     * Seconds left on the active (non-missed) reminder banner's auto-tune countdown, or null when
     * no countdown is running. Split out of MainUiState (state slicing 2b) so the 1 Hz tick only
     * recomposes the banner's headline text, not the whole root that collects uiState.
     */
    private val _countdown = MutableStateFlow<Int?>(null)
    val countdown: StateFlow<Int?> = _countdown.asStateFlow()

    private val isHostForeground: Boolean get() = host.isHostForeground()
    private val savedRecordingOpen: Boolean get() = host.isSavedRecordingOpen()
    private val hostWindowHidden: Boolean get() = host.isHostWindowHidden()

    /** The in-app banner (and its auto-tune countdown) can only be presented in a visible foreground window. */
    private val canPresentInApp: Boolean
        get() = ui.value.enabledModules.iptvLive && isHostForeground && !hostWindowHidden && !ui.value.isInPictureInPictureMode && !savedRecordingOpen

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    fun startReminderWatcher() {
        reminderTickerJob?.cancel()
        reminderTickerJob = scope.launch {
            val nowSec = nowMs() / 1000L
            withContext(ioDispatcher) { store.pruneExpired(nowSec - 3600L) }
            while (isHostForeground && ui.value.enabledModules.iptvLive && !ui.value.isInPictureInPictureMode) {
                val state = ui.value
                val now = nowMs() / 1000L
                val hidden = hostWindowHidden
                val activeBanner = state.activeReminderBanner
                // M104: An ignored 'missed' banner must not block a newly due on-time reminder on desktop/Apple.
                // M106: Suppress in-app banner creation while a blocking overlay hides it (hidden-window OS notifications still fire).
                val canEvaluateWatcher = (activeBanner == null || activeBanner.missed) &&
                    (hidden || (!savedRecordingOpen && !state.isReminderPresentationBlocked))
                if (canEvaluateWatcher) {
                    val effRules = com.dialbird.app.data.config.ParentalGate.effectiveRules(
                        state.parent,
                        state.activeProfile,
                    )
                    val restrictionActive = effRules.restricted ||
                        !state.activeProfile.allowedGroupsJson.isNullOrBlank() ||
                        !state.activeProfile.countryFilterJson.isNullOrBlank()
                    val onTimeOnly = hidden || activeBanner?.missed == true
                    val eligible = state.reminders.filter { reminder ->
                        val isMissed = isMissed(reminder.triggerEpochSec, now)
                        !reminder.fired && hasActiveFollow(reminder) &&
                            reminder.reminderId != activeBanner?.reminder?.reminderId &&
                            reminder.triggerEpochSec in (now - 3600L)..(now + 15L) &&
                            (!onTimeOnly || !isMissed) &&
                            (!isMissed || reminder.reminderId !in autoDismissedMissedIds) &&
                            (!restrictionActive || host.hasEnabledChannel(reminder.channelId)) &&
                            visibleChannel(reminder) && host.allowsChannelId(reminder.channelId)
                    }
                    val due = eligible.sortedBy { isMissed(it.triggerEpochSec, now) }.firstOrNull {
                        !ReminderProgrammePolicy.needsRating(it, effRules) ||
                            withContext(ioDispatcher) { host.allowsProgramme(it, effRules) }
                    }
                    val current = ui.value
                    if (due != null && current.activeProfile == state.activeProfile &&
                        current.effectiveParentRules == effRules && due in current.reminders &&
                        visibleChannel(due) && host.allowsChannelId(due.channelId) &&
                        current.activeReminderBanner == activeBanner && hidden == hostWindowHidden &&
                        (hidden || (canPresentInApp && !current.isReminderPresentationBlocked))) {
                        if (hidden) {
                            postNotificationIfStillPending(due)
                        } else {
                            // D06: Confirm the stored row has not been fired or rescheduled to a different
                            // triggerEpochSec before raising the in-app banner.
                            val stored = withContext(ioDispatcher) { store.getById(due.reminderId) }
                            val staleInStore = stored == null ||
                                stored.fired ||
                                stored.triggerEpochSec != due.triggerEpochSec
                            val latestUi = ui.value
                            if (!staleInStore &&
                                latestUi.activeProfile == state.activeProfile &&
                                latestUi.effectiveParentRules == effRules &&
                                due in latestUi.reminders &&
                                latestUi.activeReminderBanner == activeBanner &&
                                !hostWindowHidden &&
                                canPresentInApp &&
                                !latestUi.isReminderPresentationBlocked
                            ) {
                                val title = host.enabledChannel(due.channelId)?.title
                                triggerReminderBanner(due, title ?: due.subtitle, missed = isMissed(due.triggerEpochSec, now))
                            }
                        }
                    }
                }
                delay(watcherPollIntervalMs)
            }
        }
    }

    /** Replaces the raw `reminderTickerJob?.cancel()` call sites in the VM. */
    fun stopWatcher() {
        reminderTickerJob?.cancel()
    }

    fun syncForegroundReminderHandler() {
        if (canPresentInApp) {
            alarms.registerForegroundEntityHandler { reminder ->
                handleForegroundAlarmReminderSync(reminder)
            }
            alarms.registerForegroundHandler { reminderId ->
                handleForegroundAlarmReminderByIdSync(reminderId)
            }
        } else {
            alarms.registerForegroundEntityHandler(null)
            alarms.registerForegroundHandler(null)
            handoffActiveReminderBannerToNotificationIfNeeded()
        }
    }

    internal fun handleForegroundAlarmReminderByIdSync(reminderId: String): Boolean {
        val rem = ui.value.reminders.firstOrNull { it.reminderId == reminderId } ?: return false
        return handleForegroundAlarmReminderSync(rem)
    }

    private fun hasActiveFollow(reminder: ReminderEntity): Boolean {
        val id = reminder.followRuleId() ?: return true
        return ui.value.followedProgrammes.any { it.id == id && !it.deleted && it.notifyEnabled }
    }

    private fun visibleChannel(reminder: ReminderEntity): Boolean =
        ui.value.channelPrefs[reminder.channelId]?.hidden != true &&
            host.enabledChannel(reminder.channelId)?.visibility != "hidden"

    internal fun handleForegroundAlarmReminderSync(reminder: ReminderEntity): Boolean {
        if (!canPresentInApp || !hasActiveFollow(reminder)) return false
        val st = ui.value
        if (st.isReminderPresentationBlocked || !visibleChannel(reminder)) return false
        // Do not perform a Room lookup in the synchronous alarm callback. The watcher
        // and OS receiver both perform the programme check on their IO dispatchers.
        if (ReminderProgrammePolicy.needsRating(reminder, st.effectiveParentRules)) return false
        if (st.activeReminderBanner?.reminder?.reminderId == reminder.reminderId) return true
        val matchingActive = st.reminders.firstOrNull { it.reminderId == reminder.reminderId }
        if (matchingActive != null && (matchingActive.fired || matchingActive.triggerEpochSec != reminder.triggerEpochSec)) {
            return false
        }
        if (reminder.fired || !host.allowsChannelId(reminder.channelId)) return false
        val restricted = st.effectiveParentRules.restricted || !st.activeProfile.allowedGroupsJson.isNullOrBlank() ||
            !st.activeProfile.countryFilterJson.isNullOrBlank()
        if (restricted && !host.hasEnabledChannel(reminder.channelId)) return false
        val title = host.enabledChannel(reminder.channelId)?.title
        triggerReminderBanner(reminder, title ?: reminder.subtitle, missed = isMissed(reminder.triggerEpochSec, nowMs() / 1000L))
        return ui.value.activeReminderBanner?.reminder?.reminderId == reminder.reminderId
    }

    private fun handoffActiveReminderBannerToNotificationIfNeeded() {
        val activeBanner = ui.value.activeReminderBanner ?: return
        reminderCountdownJob?.cancel()
        alarms.activeBannerReminderId = null
        ui.update { it.copy(activeReminderBanner = null) }
        _countdown.value = null
        val reminder = activeBanner.reminder
        if (reminder.fired) return
        postNotificationIfStillPending(reminder)
    }

    // A rejected notification must remain eligible for a later visible banner.
    // D06: Conditionally mark fired on exact triggerEpochSec so an interleaved reschedule
    // between read and mark can never mark a postponed occurrence fired.
    private suspend fun finishDelivery(current: ReminderEntity): Boolean {
        val claimed = store.markFiredIfTriggerMatches(current.reminderId, current.triggerEpochSec) > 0
        if (!claimed) return false
        ui.update { state ->
            state.copy(
                reminders = state.reminders.filterNot {
                    it.reminderId == current.reminderId && it.triggerEpochSec == current.triggerEpochSec
                },
            )
        }
        return true
    }

    private fun postNotificationIfStillPending(reminder: ReminderEntity) {
        scope.launch(ioDispatcher) {
            val current = store.getById(reminder.reminderId) ?: return@launch
            if (!current.fired && current == reminder && hasActiveFollow(current) && ui.value.enabledModules.iptvLive) {
                val profile = ui.value.activeProfile
                val rules = ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(alarms.parentRules(), profile))
                if (!visibleChannel(current) || !host.allowsProgramme(current, rules) ||
                    ui.value.activeProfile != profile) return@launch
                if (rules.restricted && current.channelId.isNotBlank()) {
                    val channel = store.channelById(current.channelId)
                    val customGroup = store.customGroupFor(current.channelId)
                    val blocked = if (channel != null) {
                        !com.dialbird.app.data.config.ParentalGate.allowsChannel(channel, rules, customGroup)
                    } else {
                        true
                    }
                    if (blocked) {
                        finishDelivery(current)
                        return@launch
                    }
                }
                if (!host.allowsChannelId(current.channelId)) {
                    finishDelivery(current)
                    return@launch
                }
                // H52 / D06: Only mark fired if the OS notification was actually posted/enqueued,
                // and atomically guard on triggerEpochSec so a concurrent reschedule is preserved.
                if (alarms.postNotificationConfirmed(current)) {
                    val latest = store.getById(current.reminderId)
                    when {
                        latest == null -> alarms.cancel(current.reminderId)
                        latest == current && hasActiveFollow(current) -> {
                            if (!finishDelivery(current)) {
                                // An interleaved reschedule changed triggerEpochSec between getById and
                                // markFiredIfTriggerMatches; keep the replacement active and scheduled.
                                val replacement = store.getById(current.reminderId)
                                if (replacement != null && !replacement.fired && hasActiveFollow(replacement)) {
                                    registerPersistedReminder(replacement)
                                }
                            }
                        }
                        !latest.fired && hasActiveFollow(latest) -> registerPersistedReminder(latest)
                        else -> alarms.cancel(current.reminderId)
                    }
                }
            }
        }
    }

    private fun triggerReminderBanner(reminder: ReminderEntity, channelTitle: String, missed: Boolean) {
        reminderCountdownJob?.cancel()
        alarms.activeBannerReminderId = reminder.reminderId
        _countdown.value = if (missed) null else 15
        ui.update {
            it.copy(
                activeReminderBanner = ReminderBannerState(
                    reminder = reminder,
                    channelTitle = channelTitle,
                    missed = missed,
                )
            )
        }
        if (missed) {
            // M104: Auto-dismiss an ignored missed banner after 60 s (unacknowledged) so it cannot linger forever.
            if (missedBannerAutoDismissMs > 0L) {
                reminderCountdownJob = scope.launch {
                    delay(missedBannerAutoDismissMs)
                    val cur = ui.value.activeReminderBanner
                    if (cur != null && cur.missed && cur.reminder.reminderId == reminder.reminderId) {
                        if (autoDismissedMissedIds.size >= 256) {
                            autoDismissedMissedIds.iterator().let { it.next(); it.remove() }
                        }
                        autoDismissedMissedIds.add(reminder.reminderId)
                        dismissReminderBanner(acknowledge = false)
                    }
                }
            }
            return
        }
        reminderCountdownJob = scope.launch {
            var sec = 15
            while (sec > 0) {
                delay(1_000L)
                val cur = ui.value.activeReminderBanner ?: return@launch
                if (cur.reminder.reminderId != reminder.reminderId) return@launch
                // M106: Hold countdown at 15 s while a blocking overlay hides the banner.
                if (ui.value.isReminderPresentationBlocked) {
                    sec = 15
                    _countdown.value = 15
                    continue
                }
                sec--
                _countdown.value = sec
            }
            tuneActiveReminderBanner()
        }
    }

    fun dismissReminderBanner(acknowledge: Boolean = true) {
        reminderCountdownJob?.cancel()
        val banner = ui.value.activeReminderBanner ?: return
        _countdown.value = null
        val id = banner.reminder.reminderId
        if (alarms.activeBannerReminderId == id) {
            alarms.activeBannerReminderId = null
        }
        val expectedTrigger = banner.reminder.triggerEpochSec
        ui.update { state ->
            state.copy(
                activeReminderBanner = null,
                reminders = if (acknowledge) {
                    state.reminders.filterNot { it.reminderId == id && it.triggerEpochSec == expectedTrigger }
                } else {
                    state.reminders
                },
            )
        }
        if (acknowledge) scope.launch(ioDispatcher) {
            val updated = store.markFiredIfTriggerMatches(id, expectedTrigger)
            if (updated > 0) {
                alarms.cancel(id)
            } else {
                val current = store.getById(id)
                if (current == null) {
                    alarms.cancel(id)
                }
            }
        }
    }

    fun tuneActiveReminderBanner() {
        if (isHostForeground && hostWindowHidden) {
            // Never auto-tune into a window the user cannot see: hand the reminder to a notification instead.
            handoffActiveReminderBannerToNotificationIfNeeded()
            return
        }
        if (!canPresentInApp) return
        val banner = ui.value.activeReminderBanner ?: return
        // M106: Never consume or auto-tune a reminder behind a blocking overlay (onboarding / profile picker).
        if (ui.value.isReminderPresentationBlocked || !hasActiveFollow(banner.reminder)) {
            dismissReminderBanner(acknowledge = false)
            return
        }
        dismissReminderBanner()
        if (!host.allowsChannelId(banner.reminder.channelId)) return
        val ch = host.enabledChannel(banner.reminder.channelId)
        if (ch != null) {
            host.tune(ch, banner.reminder.gameId.takeIf { it.isNotBlank() })
        } else {
            showToast(str(VmStringKey.ERR_REMINDER_TOAST, banner.reminder.title))
        }
    }

    // Registration may wait on a system authorization sheet. An unfollow or
    // cancellation while it is visible must also withdraw a late notification.
    internal suspend fun registerPersistedReminder(entity: ReminderEntity): Boolean? {
        var current = entity
        while (true) {
            if (alarms.deliversWithoutAppCode && !allowsDelivery(current)) {
                withdrawDelivery(current.reminderId)
                return null
            }
            val scheduled = alarms.scheduleConfirmed(current)
            val pending = store.getById(entity.reminderId)
            if (pending == null || pending.fired) {
                alarms.cancel(entity.reminderId)
                return null
            }
            if (pending == current) return if (current == entity) scheduled else null
            current = pending
        }
    }

    /** Requests an earlier process withdrew are not recorded, so every stored reminder is registered again if allowed. */
    internal fun onStoredRemindersLoaded(rows: List<ReminderEntity>) {
        if (alarms.deliversWithoutAppCode) rows.forEach { withdrawnDeliveries.add(it.reminderId) }
    }

    /**
     * Matches system-delivered reminders to what the active profile may see now. Withdrawals of known channels
     * happen before this returns; the stored rows are kept, and registered again once access returns.
     */
    internal fun reconcileDeliveryAccess() {
        // The locked start-up placeholder is not a viewer: keep what the last profile was allowed.
        if (!alarms.deliversWithoutAppCode || ui.value.isProfileSelectionRequired) return
        deliveryAccessJob?.cancel()
        ui.value.reminders.forEach {
            if (!hasActiveFollow(it) || !visibleChannel(it) || !host.allowsChannelId(it.channelId)) {
                withdrawDelivery(it.reminderId)
            }
        }
        deliveryAccessJob = scope.launch(ioDispatcher) {
            deliveryAccessMutex.withLock {
                for (reminder in ui.value.reminders) {
                    currentCoroutineContext().ensureActive()
                    val id = reminder.reminderId
                    val allowed = allowsDelivery(reminder)
                    currentCoroutineContext().ensureActive()
                    if (!allowed) {
                        withdrawDelivery(id)
                        continue
                    }
                    // A request for a past time would be delivered at once.
                    if (reminder.triggerEpochSec <= nowMs() / 1000L || !withdrawnDeliveries.remove(id)) continue
                    try {
                        registerPersistedReminder(reminder)
                    } catch (failure: Throwable) {
                        withdrawnDeliveries.add(id)
                        throw failure
                    }
                    // Access can change while the system authorization sheet is open.
                    currentCoroutineContext().ensureActive()
                    if (!allowsDelivery(reminder)) withdrawDelivery(id)
                }
            }
        }
    }

    private suspend fun allowsDelivery(reminder: ReminderEntity): Boolean {
        repeat(MAX_DELIVERY_POLICY_RETRIES) {
            currentCoroutineContext().ensureActive()
            if (reminder.fired || !hasActiveFollow(reminder) || !visibleChannel(reminder)) return false
            val st = ui.value
            if (st.isProfileSelectionRequired || !st.enabledModules.iptvLive) return false
            val profile = st.activeProfile
            val alarmParentRules = alarms.parentRules()
            val baseParent = if (alarmParentRules.enabled) alarmParentRules else st.parent
            val externalRules = ParentalGate.forExternalLauncher(
                ParentalGate.effectiveRules(baseParent, profile),
            )
            val channelPref = st.channelPrefs[reminder.channelId]
            val channel = host.enabledChannel(reminder.channelId) ?: store.channelById(reminder.channelId)
            if (channel?.visibility == "hidden") return false
            val customGroup = if (channel != null) {
                channelPref?.customGroup ?: store.customGroupFor(reminder.channelId)
            } else {
                null
            }
            if (externalRules.restricted && reminder.channelId.isNotBlank()) {
                if (channel == null) return false
                if (!ParentalGate.allowsChannel(channel, externalRules, customGroup)) return false
            }
            val channelAllowed = host.allowsChannelId(reminder.channelId) ||
                (channel != null && host.allowsStoredChannel(channel, customGroup))
            if (!channelAllowed) return false
            if (ReminderProgrammePolicy.needsRating(reminder, externalRules) &&
                !host.allowsProgramme(reminder, externalRules)
            ) {
                return false
            }
            val latest = ui.value
            val latestAlarmParent = alarms.parentRules()
            val latestBaseParent = if (latestAlarmParent.enabled) latestAlarmParent else latest.parent
            val latestExternalRules = ParentalGate.forExternalLauncher(
                ParentalGate.effectiveRules(latestBaseParent, latest.activeProfile),
            )
            if (!latest.isProfileSelectionRequired &&
                latest.enabledModules.iptvLive &&
                latest.activeProfile == profile &&
                latestExternalRules == externalRules &&
                latest.channelPrefs[reminder.channelId] == channelPref &&
                visibleChannel(reminder)
            ) {
                return true
            }
            // Policy/profile changed mid-evaluation: retry up to MAX_DELIVERY_POLICY_RETRIES times
            // and fail closed if state continues churning.
        }
        return false
    }

    private fun withdrawDelivery(reminderId: String) {
        withdrawnDeliveries.add(reminderId)
        alarms.cancel(reminderId)
    }

    internal fun forgetFollowAlerts(ruleId: String) {
        if (ui.value.activeReminderBanner?.reminder?.followRuleId() == ruleId) {
            dismissReminderBanner(acknowledge = false)
        }
        ui.update { state -> state.copy(reminders = state.reminders.filterNot { it.followRuleId() == ruleId }) }
    }

    fun scheduleReminder(
        title: String,
        subtitle: String,
        channelId: String,
        gameId: String,
        triggerEpochSec: Long,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return
        if (channelId.isNotBlank() && !host.allowsChannelId(channelId)) return
        scope.launch(ioDispatcher) {
            val id = if (gameId.isNotBlank()) "game_$gameId" else "epg_${channelId}_$triggerEpochSec"
            val entity = ReminderEntity(
                reminderId = id,
                title = title,
                subtitle = subtitle,
                channelId = channelId,
                gameId = gameId,
                triggerEpochSec = triggerEpochSec,
                fired = false,
            )
            store.upsert(entity)
            val exactScheduled = registerPersistedReminder(entity) ?: return@launch
            withContext(mainImmediate) {
                autoDismissedMissedIds.remove(id)
                if (!exactScheduled && alarms.warnsOnInexactAlarm() && !exactAlarmReminderWarned) {
                    exactAlarmReminderWarned = true
                    showToast(alarms.inexactAlarmWarningMessage() ?: str(VmStringKey.RECORDINGS_ALARM_PERMISSION_PROMPT))
                } else {
                    showToast(str(VmStringKey.ERR_REMINDER_SET, title))
                }
            }
        }
    }

    fun cancelReminder(reminderId: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return
        if (ui.value.activeReminderBanner?.reminder?.reminderId == reminderId) {
            dismissReminderBanner(acknowledge = false)
        }
        scope.launch(ioDispatcher) {
            store.deleteById(reminderId)
            alarms.cancel(reminderId)
        }
        showToast(str(VmStringKey.ERR_REMINDER_REMOVED))
    }

    /**
     * The reminder half of MainViewModel.handleReminderDeepLink (a notification tap).
     * When [expectedTriggerEpochSec] is provided, acknowledges ONLY if the stored reminder matches
     * that exact trigger time (D06). For legacy 1-arg calls (`expectedTriggerEpochSec == null`),
     * refuses to acknowledge or cancel an unfired reminder scheduled more than 15 s in the future
     * so tapping a stale notification never cancels a postponed game reminder.
     */
    fun acknowledgeFromDeepLink(
        reminderId: String,
        expectedTriggerEpochSec: Long? = null,
    ) {
        if (reminderId.isBlank()) return
        scope.launch(ioDispatcher) {
            val current = store.getById(reminderId)
            if (expectedTriggerEpochSec != null) {
                if (current == null || current.triggerEpochSec != expectedTriggerEpochSec) {
                    return@launch
                }
                val updated = store.markFiredIfTriggerMatches(reminderId, expectedTriggerEpochSec)
                if (updated > 0) {
                    alarms.cancel(reminderId)
                    withContext(mainImmediate) {
                        val active = ui.value.activeReminderBanner?.reminder
                        if (active != null &&
                            active.reminderId == reminderId &&
                            active.triggerEpochSec == expectedTriggerEpochSec
                        ) {
                            dismissReminderBanner(acknowledge = false)
                        }
                    }
                }
            } else {
                val nowSec = nowMs() / 1000L
                if (current != null && !current.fired && current.triggerEpochSec > nowSec + 15L) {
                    return@launch
                }
                if (current != null && !current.fired) {
                    val updated = store.markFiredIfTriggerMatches(reminderId, current.triggerEpochSec)
                    if (updated > 0) {
                        alarms.cancel(reminderId)
                    }
                }
                withContext(mainImmediate) {
                    val active = ui.value.activeReminderBanner?.reminder
                    if (active != null &&
                        active.reminderId == reminderId &&
                        active.triggerEpochSec <= nowSec + 15L
                    ) {
                        dismissReminderBanner(acknowledge = false)
                    }
                }
            }
        }
    }

    /**
     * Non-coroutine release (the scope is already cancelled by the time ViewModel.onCleared runs,
     * which also cancels the ticker and countdown jobs).
     */
    override fun onCleared() {
        super.onCleared()
        autoDismissedMissedIds.clear()
        alarms.registerForegroundEntityHandler(null)
        alarms.registerForegroundHandler(null)
        alarms.activeBannerReminderId = null
    }

    private companion object {
        const val MAX_DELIVERY_POLICY_RETRIES = 3
    }
}
