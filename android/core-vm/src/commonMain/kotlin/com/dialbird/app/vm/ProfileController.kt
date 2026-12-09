package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.ParentalLockoutException
import com.dialbird.app.data.config.ParentalLockoutPolicy
import com.dialbird.app.data.config.ParentalPinFormatException
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmElapsedRealtimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Host callbacks needed by [ProfileController] when the active profile changes or mutates. */
interface ProfileHost {
    suspend fun onBeforeProfileSwitchCommitted(previous: UserProfileEntity, next: UserProfileEntity) = Unit
    suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity)
    fun onProfileMutated(profileId: String, deleted: Boolean) {}
    suspend fun onPurgeProfileDownloads(profileId: String) = Unit
}

/**
 * Household user profiles and dedicated Kids Mode controller.
 *
 * Manages profile CRUD, startup profile picker visibility (shown automatically only when
 * more than one profile exists), PBKDF2-HMAC-SHA256 profile PIN verification, persistent
 * failed-attempt lockout backoff, and the parental / admin PIN gate required to leave
 * Kids Mode or unlock Settings while in Kids Mode.
 */
class ProfileController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val prefs: PreferencesStore,
    private val parental: ParentalControls,
    private val dbProvider: () -> DialbirdDatabase,
    private val host: ProfileHost,
    private val toasts: ToastController,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val elapsedMs: () -> Long = { vmElapsedRealtimeMs() },
    private val bootCount: () -> Int = { DEFAULT_BOOT_SESSION_TOKEN },
    private val strings: Strings = KeyTokenStrings,
) : DomainController(parent) {
    private val db: DialbirdDatabase get() = dbProvider()
    private val mutex = Mutex()
    private val pinLockoutLock = SynchronizedObject()
    private var startupPickerEvaluated = false

    val activeProfile: UserProfileEntity get() = ui.value.activeProfile
    val profiles: List<UserProfileEntity> get() = ui.value.profiles
    val showProfilePicker: Boolean get() = ui.value.showProfilePicker
    val isKidsModeRestricted: Boolean get() = ui.value.isKidsModeRestricted

    private data class PinVerifyOutcome(
        val ok: Boolean,
        val matchedAdmin: Boolean = false,
        val lockoutMessage: String? = null,
    )

    suspend fun initialize() {
        mutex.withLock {
            val loadedResult = try {
                withContext(ioDispatcher) {
                    ensureDefaultAndLoadProfiles()
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
            if (loadedResult == null) {
                startupPickerEvaluated = true
                val restrictedFallback = UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Restricted",
                    isKidsProfile = true,
                )
                withContext(mainImmediate) {
                    ui.update { cur ->
                        cur.copy(
                            profiles = listOf(restrictedFallback),
                            activeProfile = restrictedFallback,
                            showProfilePicker = false,
                            kidsSettingsUnlocked = false,
                        )
                    }
                }
                return
            }
            val loaded = loadedResult
            val savedId = runCatching { prefs.getString(PREF_ACTIVE_PROFILE_ID, UserProfileEntity.DEFAULT_ID) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: UserProfileEntity.DEFAULT_ID
            val resolvedActive = loaded.firstOrNull { it.id == savedId }
                ?: loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID }
                ?: loaded.first()
            runCatching { prefs.edit(commit = true) { putActiveProfileCacheMeta(resolvedActive) } }
            val shouldShowPicker = if (!startupPickerEvaluated) {
                startupPickerEvaluated = true
                loaded.size > 1
            } else {
                ui.value.showProfilePicker && loaded.size > 1
            }
            withContext(mainImmediate) {
                ui.update { cur ->
                    cur.copy(
                        profiles = loaded,
                        activeProfile = resolvedActive,
                        showProfilePicker = shouldShowPicker,
                        kidsSettingsUnlocked = if (resolvedActive.isKidsProfile) cur.kidsSettingsUnlocked else false,
                    )
                }
            }
        }
    }

    private fun MainUiState.forProfile(next: UserProfileEntity): MainUiState {
        if (activeProfile == next) return this
        return copy(
            activeProfile = next,
            plex = plex.copy(
                sections = emptyList(), selectedSectionKey = null, hubs = emptyList(), sectionItems = emptyList(),
                detailItem = null, detailChildren = emptyList(), searchQuery = "", searchResults = emptyList(),
                smartRules = emptyList(), sectionHasMore = false, sectionNextOffset = 0,
                sessionRevision = plex.sessionRevision + 1,
            ),
            dispatcharrRecordings = emptyList(), recordings = emptyList(), sportsReplays = emptyList(),
            vodDownloads = emptyList(), vodWatchlist = emptyList(), followedProgrammes = emptyList(),
            unifiedContinueWatching = emptyList(), continueWatching = emptyList(), progressByKey = emptyMap(),
            favoriteChannelIds = emptySet(), favoriteOrderIds = emptyList(), recentChannelIds = emptyList(),
            epgSearchResults = emptyList(), epgByChannelId = emptyMap(), ftsSearchChannelIds = null,
            guidePreviewChannelId = null,
        )
    }

    suspend fun reloadProfiles() {
        val transition = mutex.withLock {
            val prevActive = ui.value.activeProfile
            val loaded = withContext(ioDispatcher) {
                ensureDefaultAndLoadProfiles()
            }
            val resolved = loaded.firstOrNull { it.id == prevActive.id }
                ?: loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID }
                ?: loaded.first()
            if (prevActive.id != resolved.id) {
                host.onBeforeProfileSwitchCommitted(prevActive, resolved)
            }
            prefs.edit(commit = true) { putActiveProfileCacheMeta(resolved) }
            withContext(mainImmediate) {
                ui.update { cur ->
                    cur.forProfile(resolved).copy(
                        profiles = loaded,
                        showProfilePicker = if (loaded.size <= 1) false else cur.showProfilePicker,
                        kidsSettingsUnlocked = if (resolved.isKidsProfile) cur.kidsSettingsUnlocked else false,
                    )
                }
            }
            prevActive to resolved
        }
        if (transition.first != transition.second) {
            host.onProfileSwitched(transition.first, transition.second)
        }
    }

    suspend fun switchProfile(profileId: String, pinInput: String? = null): Boolean {
        val cleanId = profileId.trim()
        if (cleanId.isEmpty()) return false

        data class SwitchSnapshot(
            val current: UserProfileEntity,
            val target: UserProfileEntity,
            val leavingKids: Boolean,
            val adminPinHash: String,
            val targetPinHash: String,
        )

        val snap: SwitchSnapshot? = mutex.withLock {
            val loaded = withContext(ioDispatcher) {
                ensureDefaultAndLoadProfiles()
            }
            val target = loaded.firstOrNull { it.id == cleanId } ?: return@withLock null
            val current = ui.value.activeProfile
            if (current.id == target.id) {
                withContext(mainImmediate) {
                    ui.update { it.copy(profiles = loaded, activeProfile = target, showProfilePicker = false) }
                }
                return@withLock null
            }
            val leavingKids = current.isKidsProfile && !target.isKidsProfile
            val adminPinHash = if (leavingKids) {
                loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
                    ?.pinHash
                    .orEmpty()
            } else {
                ""
            }
            SwitchSnapshot(
                current = current,
                target = target,
                leavingKids = leavingKids,
                adminPinHash = adminPinHash,
                targetPinHash = target.pinHash,
            )
        }
        if (snap == null) {
            return ui.value.activeProfile.id == cleanId
        }

        // Offload 210,000-iteration PBKDF2 PIN verification to defaultDispatcher outside mutex.
        var matchedAdminForKidsExit = false
        if (snap.leavingKids) {
            val gateOutcome = withContext(defaultDispatcher) {
                verifyKidsExitGate(
                    pinInput = pinInput,
                    adminPinHash = snap.adminPinHash,
                )
            }
            if (!gateOutcome.ok) {
                toasts.showToast(gateOutcome.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_KIDS_EXIT_PIN))
                return false
            }
            matchedAdminForKidsExit = gateOutcome.matchedAdmin
        }
        if (snap.targetPinHash.isNotBlank()) {
            val alreadyVerifiedAdmin = matchedAdminForKidsExit &&
                snap.target.id == UserProfileEntity.DEFAULT_ID &&
                !snap.target.isKidsProfile &&
                snap.targetPinHash == snap.adminPinHash
            if (!alreadyVerifiedAdmin) {
                val pinOutcome = withContext(defaultDispatcher) {
                    verifyTargetProfilePin(pinInput, snap.targetPinHash)
                }
                if (!pinOutcome.ok) {
                    toasts.showToast(pinOutcome.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN))
                    return false
                }
            }
        }

        val transition: Pair<UserProfileEntity, UserProfileEntity>? = mutex.withLock {
            val loaded = withContext(ioDispatcher) {
                ensureDefaultAndLoadProfiles()
            }
            val reloadedTarget = loaded.firstOrNull { it.id == cleanId } ?: return@withLock null
            val reloadedCurrent = ui.value.activeProfile
            if (reloadedCurrent.id == reloadedTarget.id) {
                withContext(mainImmediate) {
                    ui.update { it.copy(profiles = loaded, activeProfile = reloadedTarget, showProfilePicker = false) }
                }
                return@withLock null
            }
            val reloadedLeavingKids = reloadedCurrent.isKidsProfile && !reloadedTarget.isKidsProfile
            val reloadedAdminPinHash = if (reloadedLeavingKids) {
                loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
                    ?.pinHash
                    .orEmpty()
            } else {
                ""
            }
            // Reject commit if PIN/Kids-gate hashes changed concurrently while off-mutex.
            if ((reloadedLeavingKids && !snap.leavingKids) ||
                (reloadedLeavingKids && reloadedAdminPinHash != snap.adminPinHash) ||
                reloadedTarget.pinHash != snap.targetPinHash
            ) {
                return@withLock null
            }
            host.onBeforeProfileSwitchCommitted(reloadedCurrent, reloadedTarget)
            prefs.edit(commit = true) { putActiveProfileCacheMeta(reloadedTarget) }
            withContext(mainImmediate) {
                ui.update { cur ->
                    cur.forProfile(reloadedTarget).copy(
                        profiles = loaded,
                        showProfilePicker = false,
                        kidsSettingsUnlocked = false,
                    )
                }
            }
            reloadedCurrent to reloadedTarget
        }

        if (transition != null) {
            host.onProfileSwitched(transition.first, transition.second)
            return true
        }
        return ui.value.activeProfile.id == cleanId
    }

    suspend fun createProfile(
        name: String,
        avatarColor: String = "#38BDF8",
        isKidsProfile: Boolean = false,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
        plexHomeUserUuid: String? = null,
    ): UserProfileEntity {
        check(!ui.value.isMutationRestricted) { strings.str(VmStringKey.PROFILE_ERR_UNLOCK_MANAGE) }
        val cleanName = name.trim().take(40).ifBlank { "Profile" }
        val cleanColor = normalizeAvatarColor(avatarColor)
        val cleanPinHash = pin?.takeIf { it.isNotEmpty() }?.let {
            withContext(defaultDispatcher) { hashPin(it) }
        }.orEmpty()
        val id = "prof_${PlatformCrypto.generateUuid().replace("-", "").take(12)}"
        val entity = UserProfileEntity(
            id = id,
            name = cleanName,
            avatarColor = cleanColor,
            isKidsProfile = isKidsProfile,
            pinHash = cleanPinHash,
            allowedGroupsJson = allowedGroupsJson?.trim()?.takeIf { it.isNotEmpty() },
            countryFilterJson = countryFilterJson?.trim()?.takeIf { it.isNotEmpty() },
            createdAtEpochMs = nowMs(),
            plexHomeUserUuid = plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() },
        )
        val loaded = mutex.withLock {
            check(!ui.value.isMutationRestricted) { strings.str(VmStringKey.PROFILE_ERR_UNLOCK_MANAGE) }
            withContext(ioDispatcher) {
                db.userProfileDao().upsert(entity)
                ensureDefaultAndLoadProfiles()
            }
        }
        withContext(mainImmediate) {
            ui.update { it.copy(profiles = loaded) }
        }
        host.onProfileMutated(entity.id, deleted = false)
        return entity
    }

    suspend fun updateProfile(
        profileId: String,
        name: String? = null,
        avatarColor: String? = null,
        isKidsProfile: Boolean? = null,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
        clearPin: Boolean = false,
        clearAllowedGroups: Boolean = false,
        clearCountryFilter: Boolean = false,
        plexHomeUserUuid: String? = null,
        clearPlexHomeUserUuid: Boolean = false,
    ): UserProfileEntity? {
        val cleanId = profileId.trim()
        if (cleanId.isEmpty()) return null
        check(!ui.value.isMutationRestricted) { strings.str(VmStringKey.PROFILE_ERR_UNLOCK_MANAGE) }
        require(!(cleanId == UserProfileEntity.DEFAULT_ID && isKidsProfile == true)) {
            "Default admin profile cannot be converted to a Kids profile"
        }
        val preHashedPin = if (!clearPin && !pin.isNullOrEmpty()) {
            withContext(defaultDispatcher) { hashPin(pin) }
        } else {
            null
        }
        val updatedResult = mutex.withLock {
            check(!ui.value.isMutationRestricted) { strings.str(VmStringKey.PROFILE_ERR_UNLOCK_MANAGE) }
            val existing = withContext(ioDispatcher) { db.userProfileDao().getById(cleanId) }
                ?: return@withLock null
            val nextPinHash = when {
                clearPin -> ""
                preHashedPin != null -> preHashedPin
                else -> existing.pinHash
            }
            val nextAllowedGroups = when {
                clearAllowedGroups -> null
                allowedGroupsJson != null -> allowedGroupsJson.trim().takeIf { it.isNotEmpty() }
                else -> existing.allowedGroupsJson
            }
            val nextCountryFilter = mergeCountryFilterJson(
                existingJson = existing.countryFilterJson,
                incomingJson = countryFilterJson,
                clearCountryFilter = clearCountryFilter,
            )
            val nextPlexHomeUserUuid = when {
                clearPlexHomeUserUuid -> null
                plexHomeUserUuid != null -> plexHomeUserUuid.trim().takeIf { it.isNotEmpty() }
                else -> existing.plexHomeUserUuid
            }
            val nextIsKids = if (existing.id == UserProfileEntity.DEFAULT_ID) {
                false
            } else {
                isKidsProfile ?: existing.isKidsProfile
            }
            val next = existing.copy(
                name = name?.trim()?.take(40)?.ifBlank { existing.name } ?: existing.name,
                avatarColor = avatarColor?.let(::normalizeAvatarColor) ?: existing.avatarColor,
                isKidsProfile = nextIsKids,
                pinHash = nextPinHash,
                allowedGroupsJson = nextAllowedGroups,
                countryFilterJson = nextCountryFilter,
                plexHomeUserUuid = nextPlexHomeUserUuid,
            )
            val loaded = withContext(ioDispatcher) {
                db.userProfileDao().upsert(next)
                ensureDefaultAndLoadProfiles()
            }
            val wasActive = ui.value.activeProfile.id == next.id
            val prevActive = ui.value.activeProfile
            if (wasActive) {
                runCatching { prefs.edit(commit = true) { putActiveProfileCacheMeta(next) } }
            }
            withContext(mainImmediate) {
                ui.update { cur ->
                    cur.forProfile(if (wasActive) next else cur.activeProfile).copy(
                        profiles = loaded,
                        kidsSettingsUnlocked = when {
                            !wasActive -> cur.kidsSettingsUnlocked
                            !next.isKidsProfile -> false
                            !prevActive.isKidsProfile && next.isKidsProfile -> false
                            else -> cur.kidsSettingsUnlocked
                        },
                    )
                }
            }
            Triple(next, wasActive, prevActive)
        } ?: return null

        val (next, wasActive, prevActive) = updatedResult
        host.onProfileMutated(next.id, deleted = false)
        if (wasActive && prevActive != next) {
            host.onProfileSwitched(prevActive, next)
        }
        return next
    }

    suspend fun deleteProfile(profileId: String): Boolean {
        if (ui.value.isMutationRestricted) return false
        val cleanId = profileId.trim()
        if (cleanId.isEmpty() || cleanId == UserProfileEntity.DEFAULT_ID) return false
        if (ui.value.activeProfile.id == cleanId) return false
        val loaded = mutex.withLock {
            if (ui.value.isMutationRestricted) return@withLock null
            val existing = withContext(ioDispatcher) { db.userProfileDao().getById(cleanId) }
                ?: return@withLock null
            if (existing.id == UserProfileEntity.DEFAULT_ID || ui.value.activeProfile.id == cleanId) {
                return@withLock null
            }
            host.onPurgeProfileDownloads(cleanId)
            withContext(ioDispatcher) {
                db.runInWriteTransaction {
                    db.userProfileDao().deleteById(cleanId)
                    db.favoriteDao().deleteAll(cleanId)
                    db.recentChannelDao().clearAll(cleanId)
                    db.playbackProgressDao().deleteForProfile(cleanId)
                    db.vodDownloadDao().deleteForProfile(cleanId)
                    db.plexOfflineProgressOutboxDao().deleteForProfile(cleanId)
                    db.plexDownloadRuleDao().deleteForProfile(cleanId)
                }
                ensureDefaultAndLoadProfiles()
            }
        } ?: return false
        withContext(mainImmediate) {
            ui.update { cur ->
                cur.copy(
                    profiles = loaded,
                    showProfilePicker = if (loaded.size <= 1) false else cur.showProfilePicker,
                )
            }
        }
        host.onProfileMutated(cleanId, deleted = true)
        return true
    }

    fun openProfilePicker() {
        ui.update { it.copy(showProfilePicker = true) }
    }

    fun dismissProfilePicker() {
        ui.update { it.copy(showProfilePicker = false) }
    }

    suspend fun unlockKidsSettings(pinInput: String?): Boolean {
        val cur = ui.value
        if (!cur.activeProfile.isKidsProfile) {
            ui.update { it.copy(kidsSettingsUnlocked = true) }
            return true
        }
        val adminPinHash = cur.profiles
            .firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
            ?.pinHash
            .orEmpty()
        val outcome = withContext(defaultDispatcher) {
            verifyKidsExitGate(
                pinInput = pinInput,
                adminPinHash = adminPinHash,
            )
        }
        if (outcome.ok) {
            withContext(mainImmediate) {
                ui.update { it.copy(kidsSettingsUnlocked = true) }
            }
        } else {
            toasts.showToast(outcome.lockoutMessage ?: strings.str(VmStringKey.PARENTAL_INCORRECT_PIN))
        }
        return outcome.ok
    }

    fun lockKidsSettings() {
        ui.update { it.copy(kidsSettingsUnlocked = false) }
    }

    private fun PreferencesEditor.putActiveProfileCacheMeta(profile: UserProfileEntity) {
        putString(PREF_ACTIVE_PROFILE_ID, profile.id)
        val restricted = profile.isKidsProfile ||
            !profile.allowedGroupsJson.isNullOrBlank() ||
            !profile.countryFilterJson.isNullOrBlank()
        putBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, restricted)
        putString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, profile.id)
    }

    private suspend fun ensureDefaultAndLoadProfiles(): List<UserProfileEntity> {
        var list = db.userProfileDao().getAll()
        if (list.none { it.id == UserProfileEntity.DEFAULT_ID }) {
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Default",
                    avatarColor = "#38BDF8",
                    isKidsProfile = false,
                    createdAtEpochMs = 0L,
                ),
            )
            list = db.userProfileDao().getAll()
        }
        return list
    }

    private fun checkProfilePinLockoutSeconds(): Int? = synchronized(pinLockoutLock) {
        val now = nowMs()
        val uptime = elapsedMs()
        val boot = bootCount()
        val retryEnd = prefs.getLong(PREF_PIN_RETRY_ELAPSED, 0L)
        val storedRetryBoot = prefs.getInt(PREF_PIN_RETRY_BOOT, -2)
        val activeLockoutMs = prefs.getLong(PREF_PIN_LOCKOUT_DURATION_MS, LOCKOUT_DURATIONS_MS[0])
            .coerceIn(LOCKOUT_DURATIONS_MS[0], MAX_LOCKOUT_MS)
        val retryWall = prefs.getLong(PREF_PIN_RETRY_WALL, 0L)
        val eval = ParentalLockoutPolicy.evaluateLockout(
            nowMs = now,
            uptimeMs = uptime,
            boot = boot,
            retryEndElapsedMs = retryEnd,
            storedRetryBoot = storedRetryBoot,
            retryWallMs = retryWall,
            activeLockoutMs = activeLockoutMs,
        )
        if (eval.waitMs > 0L) {
            if (eval.shouldUpdateElapsedAnchor) {
                val boundedEnd = (uptime.coerceAtLeast(0L) + eval.waitMs).coerceAtLeast(1L)
                prefs.edit(commit = true) {
                    putLong(PREF_PIN_RETRY_ELAPSED, boundedEnd)
                    putInt(PREF_PIN_RETRY_BOOT, boot)
                }
            }
            ((eval.waitMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            if (eval.shouldClearExpired) {
                prefs.edit(commit = true) {
                    putLong(PREF_PIN_RETRY_ELAPSED, 0L)
                    putLong(PREF_PIN_RETRY_WALL, 0L)
                    putInt(PREF_PIN_RETRY_BOOT, boot)
                }
            }
            null
        }
    }

    private fun recordProfilePinFailure(): Int? = synchronized(pinLockoutLock) {
        val now = nowMs()
        val uptime = elapsedMs()
        val boot = bootCount()
        val count = prefs.getInt(PREF_PIN_ATTEMPTS, 0) + 1
        if (count >= MAX_FAILED_PIN_ATTEMPTS) {
            val nextLevel = (prefs.getInt(PREF_PIN_LOCKOUT_LEVEL, 0) + 1).coerceAtMost(LOCKOUT_DURATIONS_MS.size)
            val durationMs = LOCKOUT_DURATIONS_MS[nextLevel - 1]
            prefs.edit(commit = true) {
                putInt(PREF_PIN_ATTEMPTS, 0)
                putInt(PREF_PIN_LOCKOUT_LEVEL, nextLevel)
                putLong(PREF_PIN_LOCKOUT_DURATION_MS, durationMs)
                putLong(PREF_PIN_RETRY_WALL, now + durationMs)
                putLong(PREF_PIN_RETRY_ELAPSED, uptime + durationMs)
                putInt(PREF_PIN_RETRY_BOOT, boot)
            }
            ((durationMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            prefs.edit(commit = true) {
                putInt(PREF_PIN_ATTEMPTS, count)
                putLong(PREF_PIN_RETRY_WALL, 0L)
                putLong(PREF_PIN_RETRY_ELAPSED, 0L)
                putInt(PREF_PIN_RETRY_BOOT, boot)
            }
            null
        }
    }

    private fun resetProfilePinLockout() = synchronized(pinLockoutLock) {
        val boot = bootCount()
        prefs.edit(commit = true) {
            putInt(PREF_PIN_ATTEMPTS, 0)
            putInt(PREF_PIN_LOCKOUT_LEVEL, 0)
            putLong(PREF_PIN_LOCKOUT_DURATION_MS, 0L)
            putLong(PREF_PIN_RETRY_WALL, 0L)
            putLong(PREF_PIN_RETRY_ELAPSED, 0L)
            putInt(PREF_PIN_RETRY_BOOT, boot)
        }
    }

    private fun formatTryAgainSeconds(seconds: Int): String =
        strings.quantity(VmPluralKey.PARENTAL_TRY_AGAIN_SECONDS, seconds, seconds)

    private fun verifyKidsExitGate(
        pinInput: String?,
        adminPinHash: String,
    ): PinVerifyOutcome {
        val parentalEnabled = parental.rules().enabled
        val hasAnyPin = parentalEnabled || adminPinHash.isNotBlank()
        if (!hasAnyPin) return PinVerifyOutcome(ok = true)
        if (adminPinHash.isNotBlank()) {
            checkProfilePinLockoutSeconds()?.let { secs ->
                return PinVerifyOutcome(ok = false, lockoutMessage = formatTryAgainSeconds(secs))
            }
        }
        val raw = pinInput?.trim().orEmpty()
        if (raw.isEmpty()) return PinVerifyOutcome(ok = false)
        var parentalLockoutMsg: String? = null
        if (parentalEnabled) {
            val matchedParental = try {
                parental.verify(raw)
            } catch (e: ParentalLockoutException) {
                parentalLockoutMsg = e.message
                false
            }
            if (matchedParental) {
                if (adminPinHash.isNotBlank()) resetProfilePinLockout()
                return PinVerifyOutcome(ok = true, matchedAdmin = false)
            }
        }
        if (adminPinHash.isNotBlank()) {
            if (verifyPinHash(raw, adminPinHash)) {
                resetProfilePinLockout()
                return PinVerifyOutcome(ok = true, matchedAdmin = true)
            }
            val lockoutSecs = recordProfilePinFailure()
            return PinVerifyOutcome(
                ok = false,
                lockoutMessage = lockoutSecs?.let(::formatTryAgainSeconds) ?: parentalLockoutMsg,
            )
        }
        return PinVerifyOutcome(ok = false, lockoutMessage = parentalLockoutMsg)
    }

    private fun verifyTargetProfilePin(pinInput: String?, targetPinHash: String): PinVerifyOutcome {
        if (targetPinHash.isBlank()) return PinVerifyOutcome(ok = true)
        checkProfilePinLockoutSeconds()?.let { secs ->
            return PinVerifyOutcome(ok = false, lockoutMessage = formatTryAgainSeconds(secs))
        }
        val raw = pinInput?.trim().orEmpty()
        if (raw.isEmpty()) return PinVerifyOutcome(ok = false)
        return if (verifyPinHash(raw, targetPinHash)) {
            resetProfilePinLockout()
            PinVerifyOutcome(ok = true)
        } else {
            val lockoutSecs = recordProfilePinFailure()
            PinVerifyOutcome(ok = false, lockoutMessage = lockoutSecs?.let(::formatTryAgainSeconds))
        }
    }

    companion object {
        const val PREF_ACTIVE_PROFILE_ID = "active_profile_id"
        private const val PREF_PIN_ATTEMPTS = "profile_pin_attempts"
        private const val PREF_PIN_RETRY_WALL = "profile_pin_retry"
        private const val PREF_PIN_RETRY_ELAPSED = "profile_pin_retry_elapsed"
        private const val PREF_PIN_RETRY_BOOT = "profile_pin_retry_boot"
        private const val PREF_PIN_LOCKOUT_LEVEL = "profile_pin_lockout_level"
        private const val PREF_PIN_LOCKOUT_DURATION_MS = "profile_pin_lockout_duration_ms"
        private const val MAX_FAILED_PIN_ATTEMPTS = 5
        private val LOCKOUT_DURATIONS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)
        private val MAX_LOCKOUT_MS = LOCKOUT_DURATIONS_MS.last()
        private val DEFAULT_BOOT_SESSION_TOKEN: Int = generateBootSessionToken()

        private fun generateBootSessionToken(): Int {
            val bytes = PlatformCrypto.randomBytes(4)
            val raw = ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
            return raw and 0x7FFF_FFFF
        }

        private const val PBKDF2_ITERATIONS = 210_000
        private const val HASH_PREFIX = "pbkdf2_sha256"
        private const val MAX_PARSED_FILTER_CACHE_ENTRIES = 64
        private val BLOCK_ALL_COUNTRIES_SENTINEL = setOf("__NONE__")
        private val PIN_RE = Regex("[0-9]{4,8}")
        private val COLOR_RE = Regex("^#[0-9A-Fa-f]{6}$")
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        private val parsedFilterCacheLock = SynchronizedObject()
        private val parsedAllowedGroupsCache = LinkedHashMap<String, Set<String>>(16)
        private val parsedCountryFilterCache = LinkedHashMap<String, CountryFilterConfig?>(16)

        private fun normalizeAvatarColor(raw: String): String {
            val clean = raw.trim()
            return if (COLOR_RE.matches(clean)) clean.uppercase() else "#38BDF8"
        }

        @OptIn(ExperimentalEncodingApi::class)
        fun hashPin(pin: String): String {
            val clean = pin.trim()
            if (!PIN_RE.matches(clean)) {
                throw ParentalPinFormatException("PIN must be 4 to 8 digits")
            }
            val salt = PlatformCrypto.randomBytes(16)
            val hash = PlatformCrypto.pbkdf2HmacSha256(clean.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
            return "$HASH_PREFIX:$PBKDF2_ITERATIONS:${Base64.Default.encode(salt)}:${Base64.Default.encode(hash)}"
        }

        @OptIn(ExperimentalEncodingApi::class)
        fun verifyPinHash(pin: String, encodedHash: String): Boolean {
            val clean = pin.trim()
            if (!PIN_RE.matches(clean)) return false
            val parts = encodedHash.trim().split(':')
            if (parts.size != 4 || parts[0] != HASH_PREFIX) return false
            val iterations = parts[1].toIntOrNull()?.takeIf { it in 10_000..1_000_000 } ?: return false
            val salt = runCatching { Base64.Default.decode(parts[2]) }.getOrNull() ?: return false
            val expected = runCatching { Base64.Default.decode(parts[3]) }.getOrNull() ?: return false
            if (salt.isEmpty() || expected.isEmpty()) return false
            val derived = PlatformCrypto.pbkdf2HmacSha256(clean.toCharArray(), salt, iterations, expected.size * 8)
            return PlatformCrypto.constantTimeEquals(expected, derived)
        }

        fun parseAllowedGroups(rawJson: String?): Set<String> {
            val clean = rawJson?.trim().orEmpty()
            if (clean.isEmpty()) return emptySet()
            synchronized(parsedFilterCacheLock) {
                parsedAllowedGroupsCache[clean]?.let { return it }
            }
            val arr = runCatching { json.parseToJsonElement(clean) as? JsonArray }.getOrNull()
            val parsed = if (arr != null) {
                arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    .toSet()
            } else {
                clean.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
            synchronized(parsedFilterCacheLock) {
                if (parsedAllowedGroupsCache.size >= MAX_PARSED_FILTER_CACHE_ENTRIES) {
                    val oldest = parsedAllowedGroupsCache.keys.firstOrNull()
                    if (oldest != null) parsedAllowedGroupsCache.remove(oldest)
                }
                parsedAllowedGroupsCache[clean] = parsed
            }
            return parsed
        }

        fun encodeCountryFilter(filter: CountryFilterConfig): String? {
            if (!filter.isActive) return null
            return JsonObject(mapOf(
                "mode" to JsonPrimitive(filter.mode.name),
                "includeUntagged" to JsonPrimitive(filter.includeUntagged),
                "allowedCountries" to JsonArray(filter.allowedCountries.sorted().map { JsonPrimitive(it) }),
            )).toString()
        }

        fun mergeCountryFilterJson(
            existingJson: String?,
            incomingJson: String?,
            clearCountryFilter: Boolean = false,
        ): String? {
            if (clearCountryFilter) return null
            if (incomingJson == null) return existingJson
            val cleanIncoming = incomingJson.trim()
            if (cleanIncoming.isEmpty()) return null
            val existingCfg = parseCountryFilter(existingJson)
            val elem = runCatching { json.parseToJsonElement(cleanIncoming) }.getOrNull()
            return when (elem) {
                is JsonObject -> {
                    val parsed = parseCountryFilter(cleanIncoming)
                    if (parsed == null) null else encodeCountryFilter(parsed)
                }
                is JsonArray -> {
                    val codes = CountryChannelFilter.normalizeAllowedSet(
                        elem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    )
                    if (codes.isEmpty()) {
                        null
                    } else if (existingCfg != null) {
                        encodeCountryFilter(existingCfg.copy(allowedCountries = codes))
                    } else {
                        encodeCountryFilter(
                            CountryFilterConfig(
                                allowedCountries = codes,
                                includeUntagged = false,
                                mode = CountryFilterMode.INCLUDE_ONLY,
                            ),
                        )
                    }
                }
                else -> {
                    val codes = CountryChannelFilter.normalizeAllowedSet(cleanIncoming.split(','))
                    if (codes.isEmpty()) {
                        null
                    } else if (existingCfg != null) {
                        encodeCountryFilter(existingCfg.copy(allowedCountries = codes))
                    } else {
                        encodeCountryFilter(
                            CountryFilterConfig(
                                allowedCountries = codes,
                                includeUntagged = false,
                                mode = CountryFilterMode.INCLUDE_ONLY,
                            ),
                        )
                    }
                }
            }
        }

        fun parseCountryFilter(rawJson: String?): CountryFilterConfig? {
            val clean = rawJson?.trim().orEmpty()
            if (clean.isEmpty()) return null
            synchronized(parsedFilterCacheLock) {
                if (clean in parsedCountryFilterCache) {
                    return parsedCountryFilterCache[clean]
                }
            }
            val elem = runCatching { json.parseToJsonElement(clean) }.getOrNull()
            val parsed = when (elem) {
                is JsonArray -> {
                    val codes = CountryChannelFilter.normalizeAllowedSet(
                        elem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    )
                    if (codes.isEmpty()) null else CountryFilterConfig(allowedCountries = codes, includeUntagged = false)
                }
                is JsonObject -> {
                    val rawCodes = ((elem["allowedCountries"] as? JsonArray) ?: (elem["countries"] as? JsonArray))
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        .orEmpty()
                    val codes = CountryChannelFilter.normalizeAllowedSet(rawCodes)
                    if (codes.isEmpty()) {
                        null
                    } else {
                        val includeUntagged = (elem["includeUntagged"] as? JsonPrimitive)?.booleanOrNull ?: false
                        val mode = CountryFilterMode.fromString((elem["mode"] as? JsonPrimitive)?.contentOrNull)
                        CountryFilterConfig(
                            allowedCountries = codes,
                            includeUntagged = includeUntagged,
                            mode = mode,
                        )
                    }
                }
                else -> {
                    val codes = CountryChannelFilter.normalizeAllowedSet(clean.split(','))
                    if (codes.isEmpty()) null else CountryFilterConfig(allowedCountries = codes, includeUntagged = false)
                }
            }
            synchronized(parsedFilterCacheLock) {
                if (parsedCountryFilterCache.size >= MAX_PARSED_FILTER_CACHE_ENTRIES) {
                    val oldest = parsedCountryFilterCache.keys.firstOrNull()
                    if (oldest != null) parsedCountryFilterCache.remove(oldest)
                }
                parsedCountryFilterCache[clean] = parsed
            }
            return parsed
        }

        fun allowsVodCategory(categoryName: String, profile: UserProfileEntity): Boolean {
            val allowed = parseAllowedGroups(profile.allowedGroupsJson)
            if (allowed.isEmpty()) {
                if (!profile.isKidsProfile) return true
                return ParentalGate.allowsVodCategory(
                    categoryName = categoryName,
                    rules = ParentalGate.effectiveRules(ParentRules(), profile),
                )
            }
            val clean = categoryName.trim()
            if (clean.isEmpty()) return false
            return allowed.any { it.equals(clean, ignoreCase = true) }
        }

        fun allowsChannel(
            channel: ChannelEntity,
            profile: UserProfileEntity,
            customGroup: String? = null,
            sourceType: String? = null,
        ): Boolean {
            val allowed = parseAllowedGroups(profile.allowedGroupsJson)
            if (allowed.isNotEmpty()) {
                val effectiveBucket = customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: channel.bucket.trim()
                val rawGroup = channel.rawGroup.trim()
                val groupMatched = allowed.any { g ->
                    (effectiveBucket.isNotEmpty() && g.equals(effectiveBucket, ignoreCase = true)) ||
                        (rawGroup.isNotEmpty() && g.equals(rawGroup, ignoreCase = true))
                }
                if (!groupMatched) return false
            } else if (profile.isKidsProfile) {
                val kidsRules = ParentalGate.effectiveRules(ParentRules(), profile)
                if (!ParentalGate.allowsChannel(channel, kidsRules, customGroup)) return false
            }
            val countryFilter = parseCountryFilter(profile.countryFilterJson)
            if (countryFilter != null && countryFilter.isActive) {
                if (!CountryChannelFilter.matches(channel, countryFilter, sourceType)) return false
            }
            return true
        }

        fun effectiveCountryFilter(global: CountryFilterConfig, profile: UserProfileEntity): CountryFilterConfig {
            val prof = parseCountryFilter(profile.countryFilterJson) ?: return global
            if (!prof.isActive) return global
            if (!global.isActive) return prof
            return when {
                global.mode == CountryFilterMode.INCLUDE_ONLY && prof.mode == CountryFilterMode.INCLUDE_ONLY -> {
                    val allowed = global.allowedCountries.intersect(prof.allowedCountries)
                    CountryFilterConfig(
                        allowedCountries = if (allowed.isEmpty()) BLOCK_ALL_COUNTRIES_SENTINEL else allowed,
                        includeUntagged = global.includeUntagged && prof.includeUntagged,
                        mode = CountryFilterMode.INCLUDE_ONLY,
                    )
                }
                global.mode == CountryFilterMode.EXCLUDE_SELECTED && prof.mode == CountryFilterMode.INCLUDE_ONLY -> {
                    val allowed = prof.allowedCountries - global.allowedCountries
                    CountryFilterConfig(
                        allowedCountries = if (allowed.isEmpty()) BLOCK_ALL_COUNTRIES_SENTINEL else allowed,
                        includeUntagged = prof.includeUntagged,
                        mode = CountryFilterMode.INCLUDE_ONLY,
                    )
                }
                global.mode == CountryFilterMode.INCLUDE_ONLY && prof.mode == CountryFilterMode.EXCLUDE_SELECTED -> {
                    val allowed = global.allowedCountries - prof.allowedCountries
                    CountryFilterConfig(
                        allowedCountries = if (allowed.isEmpty()) BLOCK_ALL_COUNTRIES_SENTINEL else allowed,
                        includeUntagged = global.includeUntagged,
                        mode = CountryFilterMode.INCLUDE_ONLY,
                    )
                }
                else -> {
                    CountryFilterConfig(
                        allowedCountries = global.allowedCountries.union(prof.allowedCountries),
                        includeUntagged = global.includeUntagged && prof.includeUntagged,
                        mode = CountryFilterMode.EXCLUDE_SELECTED,
                    )
                }
            }
        }
    }
}
