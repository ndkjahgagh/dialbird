package com.dialbird.app.vm.dvr

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.math.abs

/** Auto-DVR rule management and EPG rule evaluation. */
internal class AutoDvrDelegate(
    private val ctx: DvrSharedContext,
) {
    private var autoDvrEvalJob: Job? = null
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun cancelEvaluation() {
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = null
    }

    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String?,
        prePad: Int,
        postPad: Int,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        val cleanQuery = matchQuery.trim().take(120)
        if (cleanQuery.isEmpty()) return
        val normalizedType = AutoDvrRuleTypes.normalize(ruleType)
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType == AutoDvrRuleTypes.CHANNEL_SHOW && cleanChannelId == null) return
        if (ctx.ui.value.autoDvrRules.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
            return
        }
        val cleanLabel = label.trim().take(80).ifBlank { cleanQuery.take(80) }
        val rule = AutoDvrRuleEntity(
            id = "autodvr_${PlatformCrypto.generateUuid().take(8)}",
            label = cleanLabel,
            ruleType = normalizedType,
            matchQuery = cleanQuery,
            channelId = cleanChannelId,
            prePaddingMinutes = DvrPaddingPolicy.clampPre(prePad),
            postPaddingMinutes = DvrPaddingPolicy.clampPost(postPad),
            enabled = true,
            createdAtEpochMs = ctx.nowMs(),
        )
        ctx.launchDvr(ctx.ioDispatcher) {
            val inserted = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.runInWriteTransaction {
                    val existing = ctx.db.autoDvrRuleDao().getAll()
                    if (existing.none { it.id == rule.id } && existing.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                        false
                    } else {
                        ctx.db.autoDvrRuleDao().upsert(rule)
                        true
                    }
                }
            }
            if (!inserted) {
                ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launchDvr
            }
            evaluateAutoDvrRules()
        }
    }

    fun updateAutoDvrRule(
        id: String,
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String?,
        prePad: Int,
        postPad: Int,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        val cleanId = id.trim()
        val cleanQuery = matchQuery.trim().take(120)
        if (cleanId.isEmpty() || cleanQuery.isEmpty()) return
        val normalizedType = AutoDvrRuleTypes.normalize(ruleType)
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType == AutoDvrRuleTypes.CHANNEL_SHOW && cleanChannelId == null) return
        val cleanLabel = label.trim().take(80).ifBlank { cleanQuery.take(80) }
        val clampedPre = DvrPaddingPolicy.clampPre(prePad)
        val clampedPost = DvrPaddingPolicy.clampPost(postPad)
        ctx.launchDvr(ctx.ioDispatcher) {
            val updated = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.autoDvrRuleDao().updateRule(
                    id = cleanId,
                    label = cleanLabel,
                    ruleType = normalizedType,
                    matchQuery = cleanQuery,
                    channelId = cleanChannelId,
                    prePaddingMinutes = clampedPre,
                    postPaddingMinutes = clampedPost,
                )
            }
            if (updated > 0) {
                evaluateAutoDvrRules()
            }
        }
    }

    fun addMyTeamsAutoDvrRules() {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
            val enabledTeams = ctx.db.myTeamDao().getEnabled()
            if (enabledTeams.isEmpty()) {
                ctx.showToast(ctx.str(VmStringKey.DVR_MY_TEAMS_NONE_ENABLED))
                return@launchDvr
            }
            val reachedCap = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.runInWriteTransaction {
                    val existingRules = ctx.db.autoDvrRuleDao().getAll()
                    val remainingCapacity = (ConfigBackupCodec.MAX_AUTO_DVR_RULES - existingRules.size).coerceAtLeast(0)
                    if (remainingCapacity == 0) return@runInWriteTransaction true
                    val existingRuleIds = existingRules.mapTo(HashSet()) { it.id }
                    val existingTeamQueries = existingRules
                        .filter { AutoDvrRuleTypes.normalize(it.ruleType) == AutoDvrRuleTypes.TEAM }
                        .map { it.matchQuery.trim().lowercase() }
                        .toHashSet()
                    val nowMs = ctx.nowMs()
                    val toInsert = enabledTeams.mapNotNull { team ->
                        val display = team.displayName.trim()
                        val short = team.shortName.trim()
                        val keyLow = team.teamKey.trim().lowercase()
                        if (display.isEmpty()) return@mapNotNull null
                        val alreadyExists = display.lowercase() in existingTeamQueries ||
                            (short.isNotEmpty() && short.lowercase() in existingTeamQueries) ||
                            keyLow in existingTeamQueries
                        if (alreadyExists || !existingRuleIds.add("autodvr_team_${team.teamKey}")) return@mapNotNull null
                        existingTeamQueries.add(display.lowercase())
                        AutoDvrRuleEntity(
                            id = "autodvr_team_${team.teamKey}",
                            label = display.take(80),
                            ruleType = AutoDvrRuleTypes.TEAM,
                            matchQuery = display,
                            channelId = null,
                            prePaddingMinutes = 2,
                            postPaddingMinutes = 30,
                            enabled = true,
                            createdAtEpochMs = nowMs,
                        )
                    }.take(remainingCapacity)
                    if (toInsert.isNotEmpty()) {
                        ctx.db.autoDvrRuleDao().upsertAll(toInsert)
                    }
                    false
                }
            }
            if (reachedCap) {
                ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launchDvr
            }
            evaluateAutoDvrRules()
        }
    }

    fun toggleAutoDvrRule(id: String, enabled: Boolean) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        if (id.isBlank()) return
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
            ctx.db.autoDvrRuleDao().setEnabled(id, enabled)
            if (enabled) {
                evaluateAutoDvrRules()
            }
        }
    }

    fun deleteAutoDvrRule(id: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        if (id.isBlank()) return
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
            ctx.db.autoDvrRuleDao().deleteById(id)
        }
    }

    fun evaluateAutoDvrRules() {
        autoDvrEvalJob?.cancel()
        if (!ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value)) {
            autoDvrEvalJob = null
            return
        }
        autoDvrEvalJob = ctx.launchDvr(ctx.ioDispatcher, silent = true) {
            if (!ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value)) return@launchDvr
            val rules = ctx.db.autoDvrRuleDao().getEnabled()
            if (rules.isEmpty()) return@launchDvr
            val state = ctx.ui.value
            if (!ControllerAccessPolicy.allowsDvrMutation(state)) return@launchDvr
            val nowSec = ctx.nowMs() / 1000L
            val channels = state.allEnabledChannels.ifEmpty { ctx.db.channelDao().getAllEnabledChannels() }
            if (channels.isEmpty()) return@launchDvr

            val allSourcesById = state.sources.associateBy { it.id }
            val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = state.channelPrefs
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = (chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0) +
                (channels.maxOfOrNull { abs(it.tvgShiftMinutes) } ?: 0)
            val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
            val windowEndSec = nowSec + 7L * 86_400L

            val teamAliases = HashMap<String, List<String>>()
            for (team in ctx.db.myTeamDao().getAll()) {
                val aliases = runCatching { prefJson.decodeFromString<List<String>>(team.aliasesJson) }
                    .getOrDefault(emptyList())
                val allNames = (listOf(team.displayName, team.shortName) + aliases)
                    .map { it.trim() }
                    .filter { it.length >= 2 }
                    .distinct()
                if (allNames.isNotEmpty()) {
                    teamAliases[team.displayName.trim().lowercase()] = allNames
                    if (team.shortName.isNotBlank()) {
                        teamAliases[team.shortName.trim().lowercase()] = allNames
                    }
                    teamAliases[team.teamKey.trim().lowercase()] = allNames
                }
            }
            val (shiftedPrograms, winningSourceByChannelId) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                db = ctx.db,
                rules = rules,
                channels = channels,
                channelPrefs = chPrefs,
                allSourcesById = allSourcesById,
                enabledSourcesById = sourcesById,
                teamAliasesByQuery = teamAliases,
                windowStartSec = nowSec - padSec,
                windowEndSec = windowEndSec + padSec,
            )

            try {
                ctx.db.recordingDao().pruneExpiredDismissed(nowSec * 1000L - 86_400_000L)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
            val existingRecordings = ctx.db.recordingDao().getAllIncludingDismissed()
            val matchedGames = buildList {
                addAll(state.games)
                addAll(state.providerEvents)
                for (team in state.myTeams) {
                    team.liveGame?.let(::add)
                    team.nextGame?.let(::add)
                    addAll(team.upcoming14d)
                }
            }.distinctBy { it.gameId }

            AutoDvrRuleEvaluator.evaluateAndSchedule(
                rules = rules,
                upcomingPrograms = shiftedPrograms,
                channels = channels,
                existingRecordings = existingRecordings,
                nowSec = nowSec,
                maxPerRule = 5,
                matchedGames = matchedGames,
                channelPrefs = chPrefs,
                parentAllows = { ch ->
                    val latest = ctx.ui.value
                    ControllerAccessPolicy.allowsDvrMutation(latest) && ctx.channelAllowedForState(ch, latest)
                },
                parentAllowsProgram = { _, prog ->
                    com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(
                        prog.contentRating,
                        ctx.ui.value.effectiveParentRules,
                    )
                },
                teamAliasesByQuery = teamAliases,
                winningSourceByChannelId = winningSourceByChannelId,
                scheduleWithTrimsFn = ctx.platform::scheduleAutoDvrRecording,
            )
        }
    }
}
