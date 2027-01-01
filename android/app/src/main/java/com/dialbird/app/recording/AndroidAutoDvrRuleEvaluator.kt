package com.dialbird.app.recording

import android.content.Context
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.GameEventItem

suspend fun AutoDvrRuleEvaluator.evaluateAndSchedule(
    context: Context,
    rules: List<AutoDvrRuleEntity>,
    upcomingPrograms: List<EpgProgramEntity>,
    channels: List<ChannelEntity>,
    existingRecordings: List<Recording>,
    nowSec: Long = System.currentTimeMillis() / 1000L,
    maxPerRule: Int = 5,
    matchedGames: List<GameEventItem> = emptyList(),
    channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    parentAllows: (ChannelEntity) -> Boolean = { true },
    teamAliasesByQuery: Map<String, List<String>> = emptyMap(),
    winningSourceByChannelId: Map<String, String> = emptyMap(),
    startMode: RecordingStartMode = RecordingStartMode.FOREGROUND,
    parentAllowsProgram: (ChannelEntity, EpgProgramEntity) -> Boolean = { _, _ -> true },
    scheduleFn: (suspend (Recording, Int, Int) -> Unit)? = null,
    trimFn: (suspend (ScheduledWindowTrim) -> Unit)? = null,
    scheduleWithTrimsFn: suspend (Recording, Int, Int, List<ScheduledWindowTrim>) -> Unit = { item, pre, post, trims ->
        if (scheduleFn != null) {
            scheduleFn(item, pre, post)
            if (trimFn != null) {
                for (trim in trims) {
                    try {
                        trimFn(trim)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            RecordingScheduler.schedule(
                context = context,
                item = item,
                prePaddingMinutes = pre,
                postPaddingMinutes = post,
                trims = trims,
                startMode = startMode,
            )
        }
    },
    effectiveGuideIds: Map<String, String> = emptyMap(),
    guideDb: com.dialbird.app.data.db.DialbirdDatabase? = null,
    persistedRules: Set<AutoDvrRuleEntity> = emptySet(),
    retimeFn: (suspend (AutoDvrReconcileDecision.Retime) -> Unit)? = { decision ->
        when (
            val outcome = RecordingScheduler.retimeScheduledRecording(
                context = context,
                recordingId = decision.recordingId,
                newStartMs = decision.newStartMs,
                newEndMs = decision.newEndMs,
                newTitle = decision.newTitle,
                programUid = decision.programUid,
                startMode = startMode,
            )
        ) {
            is RecordingScheduler.RetimeOutcome.Retimed,
            is RecordingScheduler.RetimeOutcome.StartedNow,
            is RecordingScheduler.RetimeOutcome.Skipped,
            -> Unit
            is RecordingScheduler.RetimeOutcome.AlarmFailed -> {
                throw IllegalStateException("Failed to retime scheduled recording ${decision.recordingId}: ${outcome.reason}")
            }
        }
    },
): AutoDvrEvaluationResult = evaluateAndSchedule(
    guideDb = guideDb,
    persistedRules = persistedRules,
    rules = rules,
    upcomingPrograms = upcomingPrograms,
    channels = channels,
    existingRecordings = existingRecordings,
    nowSec = nowSec,
    maxPerRule = maxPerRule,
    matchedGames = matchedGames,
    channelPrefs = channelPrefs,
    parentAllows = parentAllows,
    teamAliasesByQuery = teamAliasesByQuery,
    winningSourceByChannelId = winningSourceByChannelId,
    scheduleFn = scheduleFn,
    trimFn = trimFn,
    scheduleWithTrimsFn = scheduleWithTrimsFn,
    parentAllowsProgram = parentAllowsProgram,
    effectiveGuideIds = effectiveGuideIds,
    retimeFn = retimeFn,
)
