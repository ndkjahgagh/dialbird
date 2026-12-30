package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.AutoDvrEvaluationResult
import com.dialbird.app.recording.AutoDvrReconcileDecision
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.abs

/** What the daemon records without the GUI: enabled Auto-DVR rules plus the owner's auto-recorded followed programmes. */
internal class DaemonRecordingRules(
    val owner: UserProfileEntity?,
    val rules: List<AutoDvrRuleEntity>,
    val persistedRules: Set<AutoDvrRuleEntity>,
)

internal suspend fun loadDaemonRecordingRules(prefs: PreferencesStore, db: DialbirdDatabase): DaemonRecordingRules {
    val activeProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID)
    val profiles = db.userProfileDao().getAll()
    val owner = AutoDvrRuleEvaluator.resolveAutoDvrOwnerProfile(
        profiles, profiles.firstOrNull { it.id == activeProfileId },
    )
    val followAutoRecordRules = owner?.let {
        UxPreferencesStore.readFollowedProgrammes(prefs = prefs, profileId = it.id, includeDeleted = false)
    }.orEmpty()
        .filter { it.autoRecord && it.titleQuery.isNotBlank() }
        .map { r ->
            AutoDvrRuleEntity(
                id = "follow_${r.id}",
                label = r.titleQuery.trim().take(80),
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = r.titleQuery.trim().take(120),
                channelId = r.channelId?.trim()?.takeIf { it.isNotEmpty() },
                enabled = true,
                prePaddingMinutes = prefs.getInt("dvr_pre_padding_min", 0),
                postPaddingMinutes = prefs.getInt("dvr_post_padding_min", 15),
            )
        }
    val persisted = db.autoDvrRuleDao().getEnabled()
    return DaemonRecordingRules(owner, persisted + followAutoRecordRules, persisted.toSet())
}

/**
 * D-22: headless Auto-DVR pass for the agent daemon (Android `PeriodicSyncWorker` parity). Without it, rules only
 * ran while the GUI was open and a sync finished, so a closed app stopped scheduling new airings after the first
 * batch (at most 5 per rule within 7 days).
 *
 * Matches are scheduled through [scheduleFn] (the desktop [WindowsRecordingScheduler] in production), so
 * conflict, provider-quota, padding-trim and OS-task handling is identical to the GUI's; channel eligibility uses
 * the owner's external-request policy (parental rules, hidden channels, profile group/country filters).
 */
class DaemonAutoDvrEvaluator(
    private val paths: WindowsPlatformPaths,
    private val prefs: PreferencesStore,
    private val db: DialbirdDatabase,
    private val scheduleFn: suspend (Recording, Int, Int, List<ScheduledWindowTrim>) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val parentalProvider: () -> ParentalControls = {
        ParentalControls((prefs as? WindowsPreferencesStore)?.openParentalStore(paths) ?: prefs)
    },
    private val retimeFn: (suspend (AutoDvrReconcileDecision.Retime) -> Unit)? = null,
    private val heldSourceIdsProvider: () -> Set<String> = { emptySet() },
    private val scheduler: DesktopDvrScheduler? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Runs one evaluation; null when DVR is disabled or there is nothing to evaluate. */
    suspend fun evaluateOnce(): AutoDvrEvaluationResult? {
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) return null
        val channels = db.channelDao().getAllEnabledChannels()
        if (channels.isEmpty()) return null

        val nowSec = nowMs() / 1000L
        val allSources = db.playlistSourceDao().getAll()
        val allSourcesById = allSources.associateBy { it.id }
        val enabledSourcesById = allSources.filter { it.enabled }.associateBy { it.id }
        val channelPrefs = db.channelPrefDao().getAll().associateBy { it.channelId }

        val recordingRules = loadDaemonRecordingRules(prefs, db)
        val owner = recordingRules.owner
        val policy = owner?.let { ExternalProfilePolicy.load(db, it.id, parentalProvider()) }
        val availableTvgIds = runCatching {
            db.epgProgramDao().getActiveDistinctTvgIds(nowSec - 24L * 3600L).toHashSet()
        }.getOrDefault(emptySet())
        val blockedGuideIds: Set<String> = if (policy == null || !policy.rules.restricted) {
            emptySet()
        } else {
            val allowedIds = HashSet<String>()
            val blockedIds = HashSet<String>()
            for (ch in channels) {
                val own = ch.tvgIdLower
                if (own.isBlank() || own.startsWith("dialbird-name:")) continue
                if (policy.allowsChannelSnapshot(ch, channelPrefs[ch.channelId], allSourcesById[ch.sourceId]?.sourceType)) {
                    allowedIds.add(own)
                } else {
                    blockedIds.add(own)
                }
            }
            blockedIds - allowedIds
        }
        val effectiveGuideIds = EffectiveGuideIdResolver.resolveAll(
            channels = channels,
            channelPrefs = channelPrefs,
            availableTvgIds = availableTvgIds,
            sourceTypeById = enabledSourcesById.mapValues { it.value.sourceType },
            parentRules = policy?.rules ?: com.dialbird.app.data.config.ParentRules(),
            blockedGuideIds = blockedGuideIds,
        )

        // D07: Backfill scheduled recording ratings unconditionally, even when rules are empty or parental controls are locked.
        AutoDvrRuleEvaluator.backfillScheduledRatingsInDb(
            db = db,
            channels = channels,
            nowSec = nowSec,
            channelPrefs = channelPrefs,
            sourcesById = allSourcesById,
            effectiveGuideIds = effectiveGuideIds,
        )

        if (owner == null || policy == null) return null
        val rules = recordingRules.rules
        if (rules.isEmpty()) return null

        val maxSrcOff = enabledSourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L) } ?: 0L
        val maxChOff = (channelPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L) } ?: 0L) +
            (channels.maxOfOrNull { abs(it.tvgShiftMinutes.toLong()) } ?: 0L)
        val padSec = (maxSrcOff + maxChOff).coerceAtMost(24L * 60L) * 60L
        val windowEndSec = nowSec + AutoDvrRuleEvaluator.MAX_BOOKING_LEAD_SEC

        val teamAliases = HashMap<String, List<String>>()
        for (team in db.myTeamDao().getAll()) {
            val aliases = runCatching { json.decodeFromString<List<String>>(team.aliasesJson) }.getOrDefault(emptyList())
            val allNames = (listOf(team.displayName, team.shortName) + aliases)
                .map { it.trim() }
                .filter { it.length >= 2 }
                .distinct()
            if (allNames.isEmpty()) continue
            for (key in listOf(team.displayName, team.shortName, team.teamKey)) {
                val k = key.trim().lowercase(Locale.US)
                if (k.isNotEmpty()) teamAliases[k] = allNames
            }
        }

        val (programs, winningSourceByChannelId) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
            db = db,
            rules = rules,
            channels = channels,
            channelPrefs = channelPrefs,
            allSourcesById = allSourcesById,
            enabledSourcesById = enabledSourcesById,
            teamAliasesByQuery = teamAliases,
            windowStartSec = nowSec - padSec,
            windowEndSec = windowEndSec + padSec,
            effectiveGuideIds = effectiveGuideIds,
        )
        runCatching { db.recordingDao().pruneExpiredDismissed(nowSec * 1000L - 86_400_000L) }

        val effectiveRetimeFn: suspend (AutoDvrReconcileDecision.Retime) -> Unit = retimeFn ?: { retime ->
            val updatedRows = db.recordingDao().updateScheduledWindow(
                id = retime.recordingId,
                startTimeMs = retime.newStartMs,
                endTimeMs = retime.newEndMs,
                title = retime.newTitle,
                programUid = retime.programUid,
            )
            if (updatedRows == 1 && scheduler != null) {
                val updatedRec = db.recordingDao().find(retime.recordingId)
                if (updatedRec != null && updatedRec.status == Recording.SCHEDULED) {
                    DvrSchedulePlanner.scheduleWindowTasks(
                        scheduler = scheduler,
                        recordings = listOf(updatedRec),
                        allowLoopback = false,
                        wakeToRun = true,
                        deleteBeforeSchedule = true,
                    )
                }
            }
        }

        return AutoDvrRuleEvaluator.evaluateAndSchedule(
            guideDb = db,
            persistedRules = recordingRules.persistedRules,
            rules = rules,
            upcomingPrograms = programs,
            channels = channels,
            existingRecordings = db.recordingDao().getAllIncludingDismissed(),
            nowSec = nowSec,
            maxPerRule = 5,
            channelPrefs = channelPrefs,
            parentAllows = { ch ->
                policy.allowsChannelSnapshot(ch, channelPrefs[ch.channelId], allSourcesById[ch.sourceId]?.sourceType)
            },
            parentAllowsProgram = { _, prog ->
                ParentalGate.allowsEpgProgramRating(prog.contentRating, policy.rules)
            },
            parentAllowsRating = { rating ->
                ParentalGate.allowsEpgProgramRating(rating, policy.rules)
            },
            teamAliasesByQuery = teamAliases,
            winningSourceByChannelId = winningSourceByChannelId,
            scheduleWithTrimsFn = scheduleFn,
            effectiveGuideIds = effectiveGuideIds,
            heldSourceIds = heldSourceIdsProvider(),
            retimeFn = effectiveRetimeFn,
        )
    }

    companion object {
        /** First pass shortly after the daemon starts (logon), then on this cadence. */
        const val INITIAL_DELAY_MS = 2L * 60_000L
        const val INTERVAL_MS = 6L * 60L * 60_000L

        /** Next pass after the guide refresh was deferred by an active capture ([DaemonEpgRefresher.Outcome.BUSY]). */
        const val BUSY_RETRY_MS = 30L * 60_000L
    }
}
