package com.dialbird.app.vm

import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.IptvVodUiState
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
import com.dialbird.app.data.config.SyncParentalRelaxation
import com.dialbird.app.data.config.SyncParentalRelaxationKind
import com.dialbird.app.data.config.UserSyncTombstoneState
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmElapsedRealtimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

// A display label may have lost the only country tag, or gained one from a custom name.
// Restore just the provider title so the caller's group, feed and restriction flags still apply.
internal fun ChannelEntity.withProviderTitle(raw: ChannelEntity): ChannelEntity =
    if (title == raw.title || channelId != raw.channelId || sourceId != raw.sourceId || streamRef != raw.streamRef) this
    else copy(title = raw.title)

/** Host callbacks needed by [ProfileController] when the active profile changes or mutates. */
interface ProfileHost {
    suspend fun onBeforeProfileSwitchCommitted(previous: UserProfileEntity, next: UserProfileEntity) = Unit
    suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity)
    fun onProfilePersonalizationRemoved() {}
    fun onProfileMutated(profileId: String, deleted: Boolean) {}
    suspend fun onPurgeProfileDownloads(profileId: String) = Unit
}

/**
 * Household user profiles and dedicated Kids Mode controller.
 *
 * Manages profile CRUD, startup profile picker visibility (shown automatically only when
 * more than one profile exists, and mandatory when the restored profile is PIN-protected),
 * PBKDF2-HMAC-SHA256 profile PIN verification, persistent failed-attempt lockout backoff,
 * the parental / admin PIN gate required to leave Kids Mode or unlock Settings while in
 * Kids Mode, and the PIN needed to change protected profiles.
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
    private val bootCount: () -> Int = { -1 },
    private val strings: Strings = KeyTokenStrings,
    /** PBKDF2 hash of a new PIN; injectable so tests can observe when the 210k-iteration hash runs. */
    private val pinHasher: (String) -> String = { pin -> hashPin(pin) },
) : DomainController(parent) {
    private val db: DialbirdDatabase get() = dbProvider()
    private val mutex = Mutex()
    private val pinVerifyMutex = Mutex()
    private val pinLockoutLock = SynchronizedObject()
    private val kidsLockGen = VmAtomicLong(0L)
    private var startupPickerEvaluated = false
    private val syncTombstoneJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val activeProfile: UserProfileEntity get() = ui.value.activeProfile
    val profiles: List<UserProfileEntity> get() = ui.value.profiles
    val showProfilePicker: Boolean get() = ui.value.showProfilePicker
    val isKidsModeRestricted: Boolean get() = ui.value.isKidsModeRestricted

    private data class PinVerifyOutcome(
        val ok: Boolean,
        val lockoutMessage: String? = null,
        /** True when success should clear the shared profile-PIN lockout counter (a profile hash was involved). */
        val resetsProfileLockout: Boolean = false,
        /** True only when the admin or parent PIN itself matched. */
        val resetsAdminLockout: Boolean = false,
    )

    /**
     * Failed-attempt state for one kind of profile PIN. Admin PIN failures count in both, so switching
     * to another profile with a known PIN clears [PROFILE] but never forgives guesses at the admin PIN.
     */
    private enum class PinCounter(prefix: String) {
        PROFILE("profile_pin"),
        ADMIN("admin_pin"),
        ;

        val attempts = "${prefix}_attempts"
        val retryWall = "${prefix}_retry"
        val retryElapsed = "${prefix}_retry_elapsed"
        val retryBoot = "${prefix}_retry_boot"
        val lockoutLevel = "${prefix}_lockout_level"
        val lockoutDurationMs = "${prefix}_lockout_duration_ms"
    }

    /** PIN steps the UI must collect before [switchProfile] can succeed (D-19 two-step Kids exit). */
    data class ProfileSwitchPinSteps(
        /** Step 1: parent or admin (Default profile) PIN to leave Kids Mode. */
        val kidsExitPin: Boolean,
        /** Step 2: the target profile's own PIN. */
        val targetPin: Boolean,
    ) {
        val requiresAnyPin: Boolean get() = kidsExitPin || targetPin
    }

    /** Which PIN authorizes a sensitive profile edit or delete (D-18). */
    enum class ProfileManageAuth {
        /** No PIN needed (nothing protected, or the parent PIN was already verified this session). */
        NONE,
        /** The target profile's current PIN, the admin (Default) PIN or the parent PIN. */
        TARGET_OR_ADMIN,
        /** Only the admin (Default) PIN or the parent PIN; the target's own PIN is not enough. */
        ADMIN_ONLY,
    }

    /** PIN gate a prompt answers, for its inline lockout countdown ([pinLockoutRemainingSeconds]). */
    enum class PinGate {
        /** Leaving Kids Mode / unlocking Kids settings: the admin (Default) PIN or the parent PIN. */
        KIDS_EXIT,
        /** A profile's own PIN (switch step 2, or a plain switch to a PIN-protected profile). */
        TARGET_PROFILE,
        /** Authorizing a profile edit or delete: a profile PIN or the parent PIN (D-18). */
        PROFILE_MANAGEMENT,
    }

    suspend fun initialize() {
        initializeReturningReachable()
    }

    internal suspend fun initializeReturningReachable(): Boolean {
        mutex.withLock {
            val loadedResult = try {
                withContext(ioDispatcher) {
                    ensureDefaultAndLoadProfiles()
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                if (!currentCoroutineContext().isActive) throw c
                null
            } catch (_: Exception) {
                null
            }
            if (loadedResult == null) {
                startupPickerEvaluated = true
                val restrictedFallback = UserProfileEntity(
                    id = UNAVAILABLE_PROFILE_ID,
                    name = "Restricted",
                    isKidsProfile = true,
                )
                kidsLockGen.incrementAndGet()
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
                return false
            }
            val loaded = loadedResult
            val savedId = runCatching { prefs.getString(PREF_ACTIVE_PROFILE_ID, UserProfileEntity.DEFAULT_ID) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: UserProfileEntity.DEFAULT_ID
            val resolvedActive = loaded.firstOrNull { it.id == savedId }
                ?: loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID }
                ?: loaded.first()
            runCatching { migrateLegacyLastChannelId(resolvedActive.id) }
            val firstEvaluation = !startupPickerEvaluated || ui.value.activeProfile.id == UNAVAILABLE_PROFILE_ID
            startupPickerEvaluated = true
            // D-17: a restored PIN-protected (non-Kids) profile is never re-activated without its PIN. Start on a
            // locked placeholder with a non-dismissible picker instead; Kids profiles stay (leaving them is gated).
            val requiresPinVerification = resolvedActive.pinHash.isNotBlank() &&
                !resolvedActive.isKidsProfile &&
                (firstEvaluation || ui.value.activeProfile.id == LOCKED_PROFILE_ID)
            if (requiresPinVerification) {
                val locked = lockedPlaceholderProfile()
                kidsLockGen.incrementAndGet()
                withContext(mainImmediate) {
                    ui.update { cur ->
                        cur.copy(
                            profiles = loaded,
                            activeProfile = locked,
                            showProfilePicker = true,
                            kidsSettingsUnlocked = false,
                            lastChannelId = null,
                        )
                    }
                }
                return true
            }
            runCatching { persistActiveProfileCacheMetaIfChanged(resolvedActive) }
            val shouldShowPicker = if (firstEvaluation) {
                loaded.size > 1
            } else {
                ui.value.showProfilePicker && loaded.size > 1
            }
            val restoredLastChannelId = readLastChannelId(resolvedActive.id)
            withContext(mainImmediate) {
                ui.update { cur ->
                    cur.copy(
                        profiles = loaded,
                        activeProfile = resolvedActive,
                        showProfilePicker = shouldShowPicker,
                        kidsSettingsUnlocked = if (resolvedActive.isKidsProfile) cur.kidsSettingsUnlocked else false,
                        lastChannelId = restoredLastChannelId,
                    )
                }
            }
            return true
        }
    }

    /** D-42: moves the pre-3.4.3 global `last_channel_id` onto the profile that was active when it was written. */
    private fun migrateLegacyLastChannelId(profileId: String) {
        val legacy = prefs.getString(LEGACY_PREF_LAST_CHANNEL_ID, null) ?: return
        val key = lastChannelPrefKey(profileId)
        val hasScoped = !prefs.getString(key, null).isNullOrBlank()
        prefs.edit(commit = true) {
            if (!hasScoped && legacy.isNotBlank()) putString(key, legacy)
            remove(LEGACY_PREF_LAST_CHANNEL_ID)
        }
    }

    private fun readLastChannelId(profileId: String): String? =
        if (profileId == LOCKED_PROFILE_ID) {
            null
        } else {
            runCatching { prefs.getString(lastChannelPrefKey(profileId), null) }.getOrNull()?.takeIf { it.isNotBlank() }
        }

    private fun MainUiState.forProfile(next: UserProfileEntity): MainUiState {
        if (activeProfile == next) return this
        return copy(
            activeProfile = next,
            userSyncStatus = if (userSyncStatus.pendingParentalRelaxations.isEmpty()) userSyncStatus else
                userSyncStatus.copy(pendingParentalRelaxations = emptyList(), pendingParentalReviewId = 0L, lastSyncError = null),
            // Publish no outgoing guide rows while the new profile's filters are being applied.
            allEnabledChannels = emptyList(),
            visibleChannels = emptyList(),
            catalogRevision = catalogRevision + 1L,
            buckets = emptyList(),
            selectedBucket = null,
            availableCustomGroups = emptyList(),
            channelGrouping = ChannelGrouping.EMPTY,
            channelGroupingProfileId = null,
            directorySearchQuery = "",
            guideSearchQuery = "",
            replayWindowProgramsByChannelId = emptyMap(),
            plex = plex.copy(
                homeSessionLocked = plex.homeSessionLocked || plex.isConfigured,
                sections = emptyList(), selectedSectionKey = null, hubs = emptyList(), sectionItems = emptyList(),
                detailItem = null, detailChildren = emptyList(), searchQuery = "", searchResults = emptyList(),
                smartRules = emptyList(), sectionHasMore = false, sectionNextOffset = 0,
                sessionRevision = plex.sessionRevision + 1,
            ),
            jellyfin = jellyfin.copy(
                views = emptyList(),
                selectedViewId = null,
                resumeItems = emptyList(),
                nextUpItems = emptyList(),
                latestItems = emptyList(),
                browseItems = emptyList(),
                browseNextStartIndex = 0,
                browseHasMore = false,
                searchQuery = "",
                selectedDetailItem = null,
                detailSeasons = emptyList(),
                selectedSeasonId = null,
                detailEpisodes = emptyList(),
                isLoadingHome = false,
                isLoadingItems = false,
                isLoadingDetail = false,
                homeError = null,
                sessionRevision = jellyfin.sessionRevision + 1,
            ),
            iptvVod = IptvVodUiState(),
            dispatcharrRecordings = emptyList(), recordings = emptyList(), sportsReplays = emptyList(),
            vodDownloads = emptyList(), vodWatchlist = emptyList(), followedProgrammes = emptyList(),
            upcomingFollowedMatches = emptyList(),
            activeReminderBanner = null,
            activeScoreAlert = null,
            catchupDiagnostics = CatchupDiagnosticsState(),
            unifiedContinueWatching = emptyList(), continueWatching = emptyList(), progressByKey = emptyMap(),
            favoriteChannelIds = emptySet(), favoriteOrderIds = emptyList(), recentChannelIds = emptyList(),
            epgSearchResults = emptyList(), liveNowSearchResults = emptyList(), epgByChannelId = emptyMap(), ftsSearchChannelIds = null,
            guidePreviewChannelId = null,
            lastChannelId = readLastChannelId(next.id),
        )
    }

    suspend fun reloadProfiles() {
        if (ui.value.activeProfile.id == UNAVAILABLE_PROFILE_ID) {
            initializeReturningReachable()
            return
        }
        val transition = mutex.withLock {
            val prevActive = ui.value.activeProfile
            val loaded = withContext(ioDispatcher) {
                ensureDefaultAndLoadProfiles()
            }
            if (prevActive.id == LOCKED_PROFILE_ID) {
                // D-17: still waiting for a verified profile pick; a reload must not fall back to Default.
                withContext(mainImmediate) {
                    ui.update { cur -> cur.copy(profiles = loaded, showProfilePicker = true) }
                }
                return@withLock prevActive to prevActive
            }
            val resolved = loaded.firstOrNull { it.id == prevActive.id }
                ?: loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID }
                ?: loaded.first()
            // M12: If the active profile disappeared (e.g., deleted via sync) and either we were in a Kids
            // profile or the fallback profile is PIN-protected, enter the D-17 locked placeholder + picker
            // instead of silently bypassing Kids-exit or target-profile PIN gates.
            if (resolved.id != prevActive.id && (prevActive.isKidsProfile || !resolved.pinHash.isNullOrBlank())) {
                val locked = lockedPlaceholderProfile()
                kidsLockGen.incrementAndGet()
                host.onBeforeProfileSwitchCommitted(prevActive, locked)
                withContext(mainImmediate) {
                    ui.update { cur ->
                        cur.forProfile(locked).copy(
                            profiles = loaded,
                            showProfilePicker = true,
                            kidsSettingsUnlocked = false,
                        )
                    }
                }
                return@withLock prevActive to locked
            }
            val changedPolicy = prevActive.id != resolved.id || hasPolicyOrIdentityChange(prevActive, resolved)
            if (changedPolicy) {
                kidsLockGen.incrementAndGet()
                host.onBeforeProfileSwitchCommitted(prevActive, resolved)
            }
            persistActiveProfileCacheMetaIfChanged(resolved)
            withContext(mainImmediate) {
                ui.update { cur ->
                    val base = if (changedPolicy) cur.forProfile(resolved) else cur.copy(activeProfile = resolved)
                    base.copy(
                        profiles = loaded,
                        showProfilePicker = if (loaded.size <= 1) false else cur.showProfilePicker,
                        kidsSettingsUnlocked = resolved.isKidsProfile && !changedPolicy && cur.kidsSettingsUnlocked,
                    )
                }
            }
            prevActive to resolved
        }
        if (transition.first != transition.second) {
            host.onProfileSwitched(transition.first, transition.second)
        }
    }

    /**
     * Switches the active profile.
     *
     * [pinInput] answers the Kids-exit gate (parent or admin PIN) when leaving a Kids profile, otherwise the
     * target profile's PIN. [targetPinInput] is the second step of a two-step switch (D-19): the target
     * profile's own PIN while leaving Kids Mode; when null, [pinInput] is used for both gates (legacy callers).
     */
    suspend fun switchProfile(profileId: String, pinInput: String? = null, targetPinInput: String? = null): Boolean =
        switchProfileIfActive(profileId, pinInput, targetPinInput) {}

    internal suspend fun switchProfileIfActive(
        profileId: String,
        pinInput: String?,
        targetPinInput: String?,
        checkCallerActive: () -> Unit,
    ): Boolean {
        val cleanId = profileId.trim()
        if (cleanId.isEmpty()) return false
        checkCallerActive()

        data class SwitchSnapshot(
            val current: UserProfileEntity,
            val target: UserProfileEntity,
            val leavingKids: Boolean,
            val adminPinHash: String,
            val targetPinHash: String,
        )

        val snap: SwitchSnapshot? = mutex.withLock {
            if (ui.value.activeProfile.id == UNAVAILABLE_PROFILE_ID || cleanId == UNAVAILABLE_PROFILE_ID) return false
            val loaded = withContext(ioDispatcher) {
                ensureDefaultAndLoadProfiles()
            }
            val target = loaded.firstOrNull { it.id == cleanId } ?: return@withLock null
            val current = ui.value.activeProfile
            checkCallerActive()
            if (current.id == target.id) {
                withContext(mainImmediate) {
                    ui.update { it.copy(profiles = loaded, activeProfile = target, showProfilePicker = false) }
                }
                return@withLock null
            }
            val leavingKids = isLeavingKids(current, target)
            // AND-3: leaving the locked startup placeholder also accepts the admin (Default) PIN, like the
            // Kids-exit and profile-management gates, so a forgotten profile PIN never locks the whole app.
            val adminPinHash = if (leavingKids || current.id == LOCKED_PROFILE_ID) {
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

        // Offload 210,000-iteration PBKDF2 PIN verification to defaultDispatcher outside mutex, serialized under
        // pinVerifyMutex so concurrent submissions cannot bypass the 5-attempt lockout cap.
        // D-19: each gate checks only its own PIN, and the shared profile-PIN lockout counter is cleared only
        // after every gate passed, so retrying step 2 cannot reset the lockout via a correct step-1 PIN.
        val pinAuthFailure: String? = pinVerifyMutex.withLock {
            var resetProfileLockout = false
            var resetAdminLockout = false
            if (snap.leavingKids) {
                val gateOutcome = withContext(defaultDispatcher) {
                    verifyKidsExitGate(
                        pinInput = pinInput,
                        adminPinHash = snap.adminPinHash,
                        resetOnSuccess = false,
                    )
                }
                if (!gateOutcome.ok) {
                    return@withLock gateOutcome.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_KIDS_EXIT_PIN)
                }
                resetProfileLockout = gateOutcome.resetsProfileLockout
                resetAdminLockout = gateOutcome.resetsAdminLockout
            }
            if (snap.targetPinHash.isNotBlank()) {
                // The Kids-exit gate (parent or admin PIN) already authorizes the admin (Default) profile itself.
                val coveredByKidsExitGate = snap.leavingKids &&
                    snap.target.id == UserProfileEntity.DEFAULT_ID &&
                    !snap.target.isKidsProfile
                if (!coveredByKidsExitGate) {
                    val targetInput = targetPinInput ?: pinInput
                    val pinOutcome = withContext(defaultDispatcher) {
                        if (snap.current.id == LOCKED_PROFILE_ID) {
                            // The target's own PIN, the admin (Default) PIN or the enabled parent PIN.
                            verifyManageGate(
                                pinInput = targetInput,
                                targetPinHash = snap.targetPinHash,
                                adminPinHash = snap.adminPinHash,
                                allowTargetPin = true,
                            )
                        } else {
                            verifyTargetProfilePin(
                                pinInput = targetInput,
                                targetPinHash = snap.targetPinHash,
                                isAdminPin = snap.target.id == UserProfileEntity.DEFAULT_ID && !snap.target.isKidsProfile,
                                resetOnSuccess = false,
                            )
                        }
                    }
                    if (!pinOutcome.ok) {
                        return@withLock pinOutcome.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN)
                    }
                    resetProfileLockout = true
                    resetAdminLockout = resetAdminLockout || pinOutcome.resetsAdminLockout
                }
            }
            if (resetProfileLockout) resetPinLockout(PinCounter.PROFILE)
            if (resetAdminLockout) resetPinLockout(PinCounter.ADMIN)
            null
        }
        if (pinAuthFailure != null) {
            toasts.showToast(pinAuthFailure)
            return false
        }

        val transition: Pair<UserProfileEntity, UserProfileEntity>? = mutex.withLock {
            val loaded = withContext(ioDispatcher) {
                ensureDefaultAndLoadProfiles()
            }
            val reloadedTarget = loaded.firstOrNull { it.id == cleanId } ?: return@withLock null
            val reloadedCurrent = ui.value.activeProfile
            // Honour cancellation during PIN verification. Once teardown starts the store owns the handover.
            checkCallerActive()
            if (reloadedCurrent.id == reloadedTarget.id) {
                withContext(mainImmediate) {
                    ui.update { it.copy(profiles = loaded, activeProfile = reloadedTarget, showProfilePicker = false) }
                }
                return@withLock null
            }
            val reloadedLeavingKids = isLeavingKids(reloadedCurrent, reloadedTarget)
            val reloadedAdminPinHash = if (reloadedLeavingKids || reloadedCurrent.id == LOCKED_PROFILE_ID) {
                loaded.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
                    ?.pinHash
                    .orEmpty()
            } else {
                ""
            }
            // Reject commit if PIN/Kids-gate hashes changed concurrently while off-mutex.
            if ((reloadedLeavingKids && !snap.leavingKids) ||
                (reloadedLeavingKids && reloadedAdminPinHash != snap.adminPinHash) ||
                ((reloadedCurrent.id == LOCKED_PROFILE_ID) != (snap.current.id == LOCKED_PROFILE_ID)) ||
                (reloadedCurrent.id == LOCKED_PROFILE_ID && reloadedAdminPinHash != snap.adminPinHash) ||
                reloadedTarget.pinHash != snap.targetPinHash
            ) {
                return@withLock null
            }
            kidsLockGen.incrementAndGet()
            host.onBeforeProfileSwitchCommitted(reloadedCurrent, reloadedTarget)
            persistActiveProfileCacheMetaIfChanged(reloadedTarget)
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
            withContext(defaultDispatcher) { pinHasher(it) }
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
        authPin: String? = null,
    ): UserProfileEntity? {
        val cleanId = profileId.trim()
        if (cleanId.isEmpty()) return null
        check(!ui.value.isMutationRestricted) { strings.str(VmStringKey.PROFILE_ERR_UNLOCK_MANAGE) }
        require(!(cleanId == UserProfileEntity.DEFAULT_ID && isKidsProfile == true)) {
            "Default admin profile cannot be converted to a Kids profile"
        }
        val newPin = pin?.takeIf { !clearPin && it.isNotEmpty() }
        // Cheap format check up front; the 210k-iteration hash of the new PIN runs only once authorized.
        if (newPin != null && !PIN_RE.matches(newPin.trim())) {
            throw ParentalPinFormatException("PIN must be 4 to 8 digits")
        }
        // D-18: changing/clearing a protected PIN, rebinding a protected/Kids profile's Plex Home user,
        // or turning Kids Mode off needs the target's current PIN or the admin / parent PIN (Kids-off and
        // Kids-scope widening accept only the latter).
        val widens: (UserProfileEntity) -> Boolean = { current ->
            widensKidsScope(
                existing = current,
                allowedGroupsJson = allowedGroupsJson,
                countryFilterJson = countryFilterJson,
                clearAllowedGroups = clearAllowedGroups,
                clearCountryFilter = clearCountryFilter,
                plexHomeUserUuid = plexHomeUserUuid,
                clearPlexHomeUserUuid = clearPlexHomeUserUuid,
            )
        }
        val changesPlex: (UserProfileEntity) -> Boolean = { current ->
            changesPlexHomeUser(
                existing = current,
                plexHomeUserUuid = plexHomeUserUuid,
                clearPlexHomeUserUuid = clearPlexHomeUserUuid,
            )
        }
        val authorized = authorizeProfileManagement(
            profileId = cleanId,
            changesPin = clearPin || newPin != null,
            turnsOffKids = isKidsProfile == false,
            deleting = false,
            authPin = authPin,
            widensKidsScope = widens,
            changesPlexHomeUser = changesPlex,
        ) ?: return null
        if (!authorized.ok) {
            throw IllegalStateException(authorized.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN))
        }
        val preHashedPin = newPin?.let { withContext(defaultDispatcher) { pinHasher(it) } }
        val updatedResult = mutex.withLock {
            check(!ui.value.isMutationRestricted) { strings.str(VmStringKey.PROFILE_ERR_UNLOCK_MANAGE) }
            val existing = withContext(ioDispatcher) { db.userProfileDao().getById(cleanId) }
                ?: return@withLock null
            // Reject if the protection changed while PIN verification ran off-mutex.
            check(existing.pinHash == authorized.pinHash && existing.isKidsProfile == authorized.isKids) {
                strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN)
            }
            check(authorized.allowsWidening || !widens(existing)) {
                strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN)
            }
            check(authorized.allowsPlexChange || !changesPlex(existing)) {
                strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN)
            }
            val nextPinHash = when {
                clearPin -> ""
                preHashedPin != null -> preHashedPin
                else -> existing.pinHash
            }
            val nextIsKids = if (existing.id == UserProfileEntity.DEFAULT_ID) {
                false
            } else {
                isKidsProfile ?: existing.isKidsProfile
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
            val policyOrIdentityChanged = wasActive && hasPolicyOrIdentityChange(prevActive, next)
            if (wasActive && (!next.isKidsProfile || (!prevActive.isKidsProfile && next.isKidsProfile) || policyOrIdentityChanged)) {
                kidsLockGen.incrementAndGet()
            }
            if (policyOrIdentityChanged) {
                host.onBeforeProfileSwitchCommitted(prevActive, next)
            }
            if (wasActive) {
                runCatching { persistActiveProfileCacheMetaIfChanged(next) }
            }
            withContext(mainImmediate) {
                ui.update { cur ->
                    val base = when {
                        policyOrIdentityChanged -> cur.forProfile(next)
                        wasActive -> cur.copy(activeProfile = next)
                        else -> cur
                    }
                    base.copy(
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
            Triple(next, policyOrIdentityChanged, prevActive)
        } ?: return null

        val (next, policyOrIdentityChanged, prevActive) = updatedResult
        host.onProfileMutated(next.id, deleted = false)
        if (policyOrIdentityChanged && prevActive != next) {
            host.onProfileSwitched(prevActive, next)
        }
        return next
    }

    /** Deletes a profile; a PIN-protected profile needs its own PIN or the admin / parent PIN in [authPin] (D-18). */
    suspend fun deleteProfile(profileId: String, authPin: String? = null): Boolean {
        if (ui.value.isMutationRestricted) return false
        val cleanId = profileId.trim()
        if (cleanId.isEmpty() || cleanId == UserProfileEntity.DEFAULT_ID) return false
        if (ui.value.activeProfile.id == cleanId) return false
        val authorized = authorizeProfileManagement(
            profileId = cleanId,
            changesPin = false,
            turnsOffKids = false,
            deleting = true,
            authPin = authPin,
        ) ?: return false
        if (!authorized.ok) {
            toasts.showToast(authorized.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN))
            return false
        }
        val loaded = mutex.withLock {
            if (ui.value.isMutationRestricted) return@withLock null
            val existing = withContext(ioDispatcher) { db.userProfileDao().getById(cleanId) }
                ?: return@withLock null
            if (existing.id == UserProfileEntity.DEFAULT_ID || ui.value.activeProfile.id == cleanId) {
                return@withLock null
            }
            if (existing.pinHash != authorized.pinHash) return@withLock null
            // A storage failure must leave the profile and remaining downloads retryable.
            try {
                host.onPurgeProfileDownloads(cleanId)
            } catch (_: OfflineMediaRemovalFailed) {
                toasts.showToast(strings.str(VmStringKey.VOD_DOWNLOAD_FAILED))
                return@withLock null
            }
            withContext(ioDispatcher) {
                db.runInWriteTransaction {
                    db.userProfileDao().deleteById(cleanId)
                    db.favoriteDao().deleteAll(cleanId)
                    db.recentChannelDao().clearAll(cleanId)
                    db.playbackProgressDao().deleteForProfile(cleanId)
                    db.vodDownloadDao().deleteForProfile(cleanId)
                    db.plexOfflineProgressOutboxDao().deleteForProfile(cleanId)
                    db.plexDownloadRuleDao().deleteForProfile(cleanId)
                    db.localMediaDao().deleteProgressForProfile(cleanId)
                }
                // M01: record deletion tombstone before releasing mutex so concurrent sync exports never miss it.
                host.onProfileMutated(cleanId, deleted = true)
                // S06: clear lingering child tombstones for the deleted non-default profile so expired
                // profile tombstones cannot leave orphaned child sync records.
                clearDeletedProfileChildTombstones(cleanId)
                ensureDefaultAndLoadProfiles()
            }
        } ?: return false
        withContext(ioDispatcher) {
            runCatching {
                prefs.edit(commit = true) {
                    remove(lastChannelPrefKey(cleanId))
                    remove("live_handoff_$cleanId")
                    remove(DvrController.localTrashPrefKey(cleanId))
                    remove("vod_watchlist_$cleanId")
                    remove("followed_programmes_$cleanId")
                }
            }
            runCatching {
                UxPreferencesStore.removeProfilePersonalization(prefs, cleanId)
                host.onProfilePersonalizationRemoved()
            }
        }
        withContext(mainImmediate) {
            ui.update { cur ->
                cur.copy(
                    profiles = loaded,
                    showProfilePicker = if (loaded.size <= 1) false else cur.showProfilePicker,
                )
            }
        }
        return true
    }

    /**
     * S06: Strips profile-scoped child tombstones (favorites, watchProgress, channelPrefs, groupPrefs,
     * vodWatchlist, followedProgrammes) for a deleted non-default profile while preserving
     * `profileTombstones` so the profile deletion itself continues propagating across devices.
     */
    private fun clearDeletedProfileChildTombstones(profileId: String) {
        if (profileId.isBlank() || profileId == UserProfileEntity.DEFAULT_ID) return
        runCatching {
            val raw = prefs.getString(PREF_SYNC_TOMBSTONES, null) ?: return
            if (raw.isBlank()) return
            val state = syncTombstoneJson.decodeFromString<UserSyncTombstoneState>(raw)
            val nullPrefix = "$profileId\u0000"
            val pipePrefix = "$profileId|"
            fun Map<String, Long>.stripProfileScoped(): Map<String, Long> =
                if (keys.none { it.startsWith(nullPrefix) || it.startsWith(pipePrefix) }) this
                else filterKeys { !it.startsWith(nullPrefix) && !it.startsWith(pipePrefix) }

            val cleaned = state.copy(
                favoriteTombstones = state.favoriteTombstones.stripProfileScoped(),
                favoriteUpdatedAt = state.favoriteUpdatedAt.stripProfileScoped(),
                favoriteDeletionPublishedAt = state.favoriteDeletionPublishedAt.stripProfileScoped(),
                progressTombstones = state.progressTombstones.stripProfileScoped(),
                progressDeletionPublishedAt = state.progressDeletionPublishedAt.stripProfileScoped(),
                channelPrefTombstones = state.channelPrefTombstones.stripProfileScoped(),
                channelPrefUpdatedAt = state.channelPrefUpdatedAt.stripProfileScoped(),
                channelPrefDeletionPublishedAt = state.channelPrefDeletionPublishedAt.stripProfileScoped(),
                groupPrefTombstones = state.groupPrefTombstones.stripProfileScoped(),
                groupPrefUpdatedAt = state.groupPrefUpdatedAt.stripProfileScoped(),
                groupPrefDeletionPublishedAt = state.groupPrefDeletionPublishedAt.stripProfileScoped(),
                watchlistDeletionPublishedAt = state.watchlistDeletionPublishedAt.stripProfileScoped(),
                followedDeletionPublishedAt = state.followedDeletionPublishedAt.stripProfileScoped(),
            )
            if (cleaned != state) {
                prefs.edit(commit = true) {
                    putString(PREF_SYNC_TOMBSTONES, syncTombstoneJson.encodeToString(cleaned))
                }
            }
        }
    }

    fun openProfilePicker() {
        ui.update { it.copy(showProfilePicker = true) }
    }

    fun dismissProfilePicker() {
        // D-17: the startup picker for a PIN-protected restored profile cannot be dismissed.
        ui.update { if (it.isProfileSelectionRequired) it.copy(showProfilePicker = true) else it.copy(showProfilePicker = false) }
    }

    /**
     * D-19 step 1: checks the Kids-exit (parent or admin) PIN without switching profiles. A wrong PIN counts
     * toward the lockout like any other attempt; a correct one does not clear the shared profile-PIN lockout
     * (only a completed switch does), so step 2 cannot be retried past a lockout via step 1.
     */
    suspend fun verifyKidsExitPin(pinInput: String?): Boolean {
        val cur = ui.value
        // The locked cold-start placeholder is not a real Kids profile: there is no Kids-exit gate to pass.
        if (cur.activeProfile.id == UNAVAILABLE_PROFILE_ID || cur.activeProfile.id == LOCKED_PROFILE_ID || !cur.activeProfile.isKidsProfile) return false
        val outcome = pinVerifyMutex.withLock {
            withContext(defaultDispatcher) {
                verifyKidsExitGate(
                    pinInput = pinInput,
                    adminPinHash = adminPinHashOf(cur.profiles),
                    resetOnSuccess = false,
                )
            }
        }
        if (!outcome.ok) {
            toasts.showToast(outcome.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_KIDS_EXIT_PIN))
        }
        return outcome.ok
    }

    /**
     * Seconds until a PIN can be tried again at [gate], or null when at least one accepted PIN can be tried now
     * (for example the parent PIN while only the profile-PIN counter is locked out). Drives inline countdowns.
     */
    suspend fun pinLockoutRemainingSeconds(gate: PinGate): Int? = withContext(ioDispatcher) {
        // AND-3: from the locked startup placeholder the parent PIN also opens the target profile.
        val parentalEnabled = (gate != PinGate.TARGET_PROFILE || ui.value.activeProfile.id == LOCKED_PROFILE_ID) &&
            parental.rules().enabled
        val profilePinAccepted = when (gate) {
            PinGate.KIDS_EXIT -> adminPinHashOf(ui.value.profiles).isNotBlank()
            PinGate.TARGET_PROFILE, PinGate.PROFILE_MANAGEMENT -> true
        }
        val profileLock = when {
            !profilePinAccepted -> null
            gate == PinGate.KIDS_EXIT -> adminPinLockoutSeconds()
            else -> checkPinLockoutSeconds(PinCounter.PROFILE)
        }
        val parentalLock = if (parentalEnabled) parental.lockoutRemainingSeconds() else null
        combinedLockoutSeconds(
            profilePinAccepted = profilePinAccepted,
            profileLockSeconds = profileLock,
            parentPinAccepted = parentalEnabled,
            parentLockSeconds = parentalLock,
        )
    }

    private fun adminPinHashOf(profiles: List<UserProfileEntity>): String =
        profiles.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
            ?.pinHash
            .orEmpty()

    internal val profileSessionGeneration: Long get() = kidsLockGen.get()

    /** A single adult may authorize their own change. Kids and multi-profile edits require a parent or admin. */
    internal suspend fun syncApprovalError(pin: String?, changes: List<SyncParentalRelaxation>): String? =
        pinVerifyMutex.withLock {
            val profiles = withContext(ioDispatcher) { db.userProfileDao().getAll() }
            withContext(defaultDispatcher) {
                val state = ui.value
                val denied = strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
                if (changes.isEmpty() || state.isProfileSelectionRequired || state.isKidsModeRestricted ||
                    parental.integrityFailed()
                ) return@withContext denied
                val parentEnabled = parental.rules().enabled
                val admin = adminPinHashOf(profiles)
                val target = syncPinOwner(profiles, changes)?.pinHash.orEmpty()
                if (!parentEnabled && admin.isBlank() && target.isBlank()) return@withContext denied

                // A locked parent must never fall through to the admin comparator or vice versa.
                val wait = maxOf(
                    if (parentEnabled) parental.lockoutRemainingSeconds() ?: 0 else 0,
                    when {
                        admin.isNotBlank() -> adminPinLockoutSeconds() ?: 0
                        target.isNotBlank() -> checkPinLockoutSeconds(PinCounter.PROFILE) ?: 0
                        else -> 0
                    },
                )
                if (wait > 0) return@withContext formatTryAgainSeconds(wait)
                if (pin.isNullOrBlank()) {
                    // Unlocking Kids settings without a configured PIN is not proof of parent access.
                    return@withContext if (parentEnabled && state.parent.enabled && state.parent.unlocked) null else denied
                }
                val outcome = verifyManageGate(pin, target, admin, allowTargetPin = target.isNotBlank())
                if (outcome.ok) null else outcome.lockoutMessage ?: strings.str(VmStringKey.PROFILE_ERR_INCORRECT_PIN)
            }
        }

    suspend fun unlockKidsSettings(pinInput: String?): Boolean {
        val cur = ui.value
        // The locked cold-start placeholder (D-17) never unlocks Kids settings: a profile must be picked first.
        if (cur.activeProfile.id == UNAVAILABLE_PROFILE_ID || cur.activeProfile.id == LOCKED_PROFILE_ID) return false
        if (!cur.activeProfile.isKidsProfile) {
            ui.update { it.copy(kidsSettingsUnlocked = true) }
            return true
        }
        val lockGen = kidsLockGen.get()
        val expectedProfileId = cur.activeProfile.id
        val adminPinHash = cur.profiles
            .firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
            ?.pinHash
            .orEmpty()
        val outcome = pinVerifyMutex.withLock {
            withContext(defaultDispatcher) {
                verifyKidsExitGate(
                    pinInput = pinInput,
                    adminPinHash = adminPinHash,
                )
            }
        }
        if (outcome.ok) {
            var applied = false
            withContext(mainImmediate) {
                ui.update { state ->
                    if (kidsLockGen.get() == lockGen &&
                        state.activeProfile.id == expectedProfileId &&
                        state.activeProfile.isKidsProfile
                    ) {
                        applied = true
                        state.copy(kidsSettingsUnlocked = true)
                    } else {
                        state
                    }
                }
            }
            return applied
        } else {
            toasts.showToast(outcome.lockoutMessage ?: strings.str(VmStringKey.PARENTAL_INCORRECT_PIN))
            return false
        }
    }

    fun lockKidsSettings() {
        kidsLockGen.incrementAndGet()
        ui.update { it.copy(kidsSettingsUnlocked = false) }
    }

    private fun isProfileRestrictedForStartupCache(profile: UserProfileEntity): Boolean =
        profile.isKidsProfile ||
            !profile.allowedGroupsJson.isNullOrBlank() ||
            !profile.countryFilterJson.isNullOrBlank()

    private fun activeProfileCacheMetaMatches(profile: UserProfileEntity): Boolean {
        val restricted = isProfileRestrictedForStartupCache(profile)
        val requiresPin = profile.pinHash.isNotBlank() && !profile.isKidsProfile
        return prefs.contains(PREF_ACTIVE_PROFILE_ID) &&
            prefs.getString(PREF_ACTIVE_PROFILE_ID, null) == profile.id &&
            prefs.contains(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED) &&
            prefs.getBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, !restricted) == restricted &&
            prefs.contains(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID) &&
            prefs.getString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, null) == profile.id &&
            prefs.contains(PREF_ACTIVE_PROFILE_REQUIRES_PIN) &&
            prefs.getBoolean(PREF_ACTIVE_PROFILE_REQUIRES_PIN, !requiresPin) == requiresPin
    }

    private fun persistActiveProfileCacheMetaIfChanged(profile: UserProfileEntity) {
        if (!activeProfileCacheMetaMatches(profile)) {
            prefs.edit(commit = true) { putActiveProfileCacheMeta(profile) }
        }
    }

    private fun PreferencesEditor.putActiveProfileCacheMeta(profile: UserProfileEntity) {
        putString(PREF_ACTIVE_PROFILE_ID, profile.id)
        putBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, isProfileRestrictedForStartupCache(profile))
        putString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, profile.id)
        putBoolean(PREF_ACTIVE_PROFILE_REQUIRES_PIN, profile.pinHash.isNotBlank() && !profile.isKidsProfile)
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

    /** The admin PIN is closed while either counter is locked out. */
    private fun adminPinLockoutSeconds(): Int? = listOfNotNull(
        checkPinLockoutSeconds(PinCounter.PROFILE),
        checkPinLockoutSeconds(PinCounter.ADMIN),
    ).maxOrNull()

    private fun recordAdminPinFailure(): Int? = listOfNotNull(
        recordPinFailure(PinCounter.PROFILE),
        recordPinFailure(PinCounter.ADMIN),
    ).maxOrNull()

    private fun resetAllPinLockouts() = PinCounter.entries.forEach { resetPinLockout(it) }

    private fun checkPinLockoutSeconds(counter: PinCounter): Int? = synchronized(pinLockoutLock) {
        val now = nowMs()
        val uptime = elapsedMs()
        val boot = bootCount()
        val retryEnd = prefs.getLong(counter.retryElapsed, 0L)
        val storedRetryBoot = prefs.getInt(counter.retryBoot, -2)
        val activeLockoutMs = prefs.getLong(counter.lockoutDurationMs, LOCKOUT_DURATIONS_MS[0])
            .coerceIn(LOCKOUT_DURATIONS_MS[0], MAX_LOCKOUT_MS)
        val retryWall = prefs.getLong(counter.retryWall, 0L)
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
                    putLong(counter.retryElapsed, boundedEnd)
                    putInt(counter.retryBoot, boot)
                }
            }
            ((eval.waitMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            if (eval.shouldClearExpired) {
                prefs.edit(commit = true) {
                    putLong(counter.retryElapsed, 0L)
                    putLong(counter.retryWall, 0L)
                    putInt(counter.retryBoot, boot)
                }
            }
            null
        }
    }

    private fun recordPinFailure(counter: PinCounter): Int? = synchronized(pinLockoutLock) {
        val now = nowMs()
        val uptime = elapsedMs()
        val boot = bootCount()
        val count = prefs.getInt(counter.attempts, 0) + 1
        if (count >= MAX_FAILED_PIN_ATTEMPTS) {
            val nextLevel = (prefs.getInt(counter.lockoutLevel, 0) + 1).coerceAtMost(LOCKOUT_DURATIONS_MS.size)
            val durationMs = LOCKOUT_DURATIONS_MS[nextLevel - 1]
            prefs.edit(commit = true) {
                putInt(counter.attempts, 0)
                putInt(counter.lockoutLevel, nextLevel)
                putLong(counter.lockoutDurationMs, durationMs)
                putLong(counter.retryWall, now + durationMs)
                putLong(counter.retryElapsed, uptime + durationMs)
                putInt(counter.retryBoot, boot)
            }
            ((durationMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            prefs.edit(commit = true) {
                putInt(counter.attempts, count)
                putLong(counter.retryWall, 0L)
                putLong(counter.retryElapsed, 0L)
                putInt(counter.retryBoot, boot)
            }
            null
        }
    }

    private fun resetPinLockout(counter: PinCounter) = synchronized(pinLockoutLock) {
        val boot = bootCount()
        prefs.edit(commit = true) {
            putInt(counter.attempts, 0)
            putInt(counter.lockoutLevel, 0)
            putLong(counter.lockoutDurationMs, 0L)
            putLong(counter.retryWall, 0L)
            putLong(counter.retryElapsed, 0L)
            putInt(counter.retryBoot, boot)
        }
    }

    private fun formatTryAgainSeconds(seconds: Int): String =
        strings.quantity(VmPluralKey.PARENTAL_TRY_AGAIN_SECONDS, seconds, seconds)

    private fun verifyKidsExitGate(
        pinInput: String?,
        adminPinHash: String,
        resetOnSuccess: Boolean = true,
    ): PinVerifyOutcome {
        val parentalEnabled = parental.rules().enabled
        val hasAdmin = adminPinHash.isNotBlank()
        if (!parentalEnabled && !hasAdmin) return PinVerifyOutcome(ok = true)
        val profileLockSecs = if (hasAdmin) adminPinLockoutSeconds() else null
        val raw = pinInput?.trim().orEmpty()
        if (raw.isEmpty()) {
            return PinVerifyOutcome(ok = false, lockoutMessage = profileLockSecs?.let(::formatTryAgainSeconds))
        }
        // D-19: try the admin (Default) PIN first, so a correct admin PIN never counts as a parental failure.
        if (hasAdmin && profileLockSecs == null && verifyPinHash(raw, adminPinHash)) {
            if (resetOnSuccess) resetAllPinLockouts()
            return PinVerifyOutcome(ok = true, resetsProfileLockout = true, resetsAdminLockout = true)
        }
        var parentalLockoutMsg: String? = null
        if (parentalEnabled) {
            val matchedParental = try {
                parental.verify(raw)
            } catch (e: ParentalLockoutException) {
                parentalLockoutMsg = e.message
                false
            }
            if (matchedParental) {
                if (hasAdmin && resetOnSuccess) resetAllPinLockouts()
                return PinVerifyOutcome(
                    ok = true,
                    resetsProfileLockout = hasAdmin,
                    resetsAdminLockout = hasAdmin,
                )
            }
        }
        if (hasAdmin) {
            if (profileLockSecs != null) {
                return PinVerifyOutcome(ok = false, lockoutMessage = formatTryAgainSeconds(profileLockSecs))
            }
            val lockoutSecs = recordAdminPinFailure()
            return PinVerifyOutcome(
                ok = false,
                lockoutMessage = lockoutSecs?.let(::formatTryAgainSeconds) ?: parentalLockoutMsg,
            )
        }
        return PinVerifyOutcome(ok = false, lockoutMessage = parentalLockoutMsg)
    }

    private fun verifyTargetProfilePin(
        pinInput: String?,
        targetPinHash: String,
        isAdminPin: Boolean,
        resetOnSuccess: Boolean = true,
    ): PinVerifyOutcome {
        if (targetPinHash.isBlank()) return PinVerifyOutcome(ok = true)
        val lockSecs = if (isAdminPin) adminPinLockoutSeconds() else checkPinLockoutSeconds(PinCounter.PROFILE)
        lockSecs?.let { secs ->
            return PinVerifyOutcome(ok = false, lockoutMessage = formatTryAgainSeconds(secs))
        }
        val raw = pinInput?.trim().orEmpty()
        if (raw.isEmpty()) return PinVerifyOutcome(ok = false)
        return if (verifyPinHash(raw, targetPinHash)) {
            if (resetOnSuccess) {
                if (isAdminPin) resetAllPinLockouts() else resetPinLockout(PinCounter.PROFILE)
            }
            PinVerifyOutcome(ok = true, resetsProfileLockout = true, resetsAdminLockout = isAdminPin)
        } else {
            val lockoutSecs = if (isAdminPin) recordAdminPinFailure() else recordPinFailure(PinCounter.PROFILE)
            PinVerifyOutcome(ok = false, lockoutMessage = lockoutSecs?.let(::formatTryAgainSeconds))
        }
    }

    private data class ManageAuthOutcome(
        val ok: Boolean,
        val pinHash: String,
        val isKids: Boolean,
        val lockoutMessage: String? = null,
        /** Whether this authorization also covers widening a Kids profile's allowed groups / country filter. */
        val allowsWidening: Boolean = true,
        /** Whether this authorization also covers modifying or clearing a profile's Plex Home user binding. */
        val allowsPlexChange: Boolean = true,
    )

    /** D-18: returns null when the profile no longer exists. */
    private suspend fun authorizeProfileManagement(
        profileId: String,
        changesPin: Boolean,
        turnsOffKids: Boolean,
        deleting: Boolean,
        authPin: String?,
        widensKidsScope: (UserProfileEntity) -> Boolean = { false },
        changesPlexHomeUser: (UserProfileEntity) -> Boolean = { false },
    ): ManageAuthOutcome? {
        val (existing, adminPinHash) = withContext(ioDispatcher) {
            val target = db.userProfileDao().getById(profileId)
            val admin = db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)
                ?.takeIf { !it.isKidsProfile }
                ?.pinHash
                .orEmpty()
            target to admin
        }
        if (existing == null) return null
        val adminPinSet = adminPinHash.isNotBlank()
        val parentalEnabled = parental.rules().enabled
        val parentPinVerified = ui.value.isParentPinVerified
        val widens = widensKidsScope(existing)
        val changesPlex = changesPlexHomeUser(existing)
        val requirement = manageAuthRequirement(
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = widens,
            changesPlexHomeUser = changesPlex,
            deleting = deleting,
            adminPinSet = adminPinSet,
            parentalEnabled = parentalEnabled,
            parentPinVerified = parentPinVerified,
        )
        // Re-checked under the mutex: a concurrent edit must not turn an authorized narrowing into a widening.
        val allowsWidening = widens || requirement == ProfileManageAuth.ADMIN_ONLY ||
            manageAuthRequirement(
                existing = existing,
                changesPin = changesPin,
                turnsOffKids = turnsOffKids,
                widensKidsScope = true,
                changesPlexHomeUser = changesPlex,
                deleting = deleting,
                adminPinSet = adminPinSet,
                parentalEnabled = parentalEnabled,
                parentPinVerified = parentPinVerified,
            ) == requirement
        val allowsPlexChange = changesPlex || requirement == ProfileManageAuth.ADMIN_ONLY ||
            manageAuthRequirement(
                existing = existing,
                changesPin = changesPin,
                turnsOffKids = turnsOffKids,
                widensKidsScope = widens || existing.isKidsProfile,
                changesPlexHomeUser = true,
                deleting = deleting,
                adminPinSet = adminPinSet,
                parentalEnabled = parentalEnabled,
                parentPinVerified = parentPinVerified,
            ) == requirement
        if (requirement == ProfileManageAuth.NONE) {
            return ManageAuthOutcome(
                ok = true,
                pinHash = existing.pinHash,
                isKids = existing.isKidsProfile,
                allowsWidening = allowsWidening,
                allowsPlexChange = allowsPlexChange,
            )
        }
        val outcome = pinVerifyMutex.withLock {
            withContext(defaultDispatcher) {
                verifyManageGate(
                    pinInput = authPin,
                    targetPinHash = existing.pinHash,
                    adminPinHash = adminPinHash,
                    allowTargetPin = requirement == ProfileManageAuth.TARGET_OR_ADMIN,
                )
            }
        }
        return ManageAuthOutcome(
            ok = outcome.ok,
            pinHash = existing.pinHash,
            isKids = existing.isKidsProfile,
            lockoutMessage = outcome.lockoutMessage,
            allowsWidening = allowsWidening,
            allowsPlexChange = allowsPlexChange,
        )
    }

    private fun verifyManageGate(
        pinInput: String?,
        targetPinHash: String,
        adminPinHash: String,
        allowTargetPin: Boolean,
    ): PinVerifyOutcome {
        val acceptsAdmin = adminPinHash.isNotBlank()
        val acceptsTarget = allowTargetPin && targetPinHash.isNotBlank() && targetPinHash != adminPinHash
        val acceptsProfilePin = acceptsAdmin || acceptsTarget
        val adminLockSecs = if (acceptsAdmin) adminPinLockoutSeconds() else null
        // The target's own PIN stays usable while only guesses at the admin PIN are locked out.
        val profileLockSecs = if (acceptsTarget) checkPinLockoutSeconds(PinCounter.PROFILE) else adminLockSecs
        val raw = pinInput?.trim().orEmpty()
        if (raw.isEmpty()) {
            return PinVerifyOutcome(ok = false, lockoutMessage = profileLockSecs?.let(::formatTryAgainSeconds))
        }
        if (acceptsTarget && profileLockSecs == null && verifyPinHash(raw, targetPinHash)) {
            resetPinLockout(PinCounter.PROFILE)
            return PinVerifyOutcome(ok = true, resetsProfileLockout = true)
        }
        val testsAdmin = acceptsAdmin && adminLockSecs == null
        if (testsAdmin && verifyPinHash(raw, adminPinHash)) {
            resetAllPinLockouts()
            return PinVerifyOutcome(ok = true, resetsProfileLockout = true, resetsAdminLockout = true)
        }
        var parentalLockoutMsg: String? = null
        if (parental.rules().enabled) {
            val matchedParental = try {
                parental.verify(raw)
            } catch (e: ParentalLockoutException) {
                parentalLockoutMsg = e.message
                false
            }
            if (matchedParental) {
                if (acceptsProfilePin) resetAllPinLockouts()
                return PinVerifyOutcome(
                    ok = true,
                    resetsProfileLockout = acceptsProfilePin,
                    resetsAdminLockout = acceptsProfilePin,
                )
            }
        }
        if (acceptsProfilePin) {
            if (profileLockSecs != null) {
                return PinVerifyOutcome(ok = false, lockoutMessage = formatTryAgainSeconds(profileLockSecs))
            }
            val profileFailureLock = recordPinFailure(PinCounter.PROFILE)
            // A guess that was never compared with the admin PIN must not touch its active lockout.
            val adminFailureLock = if (testsAdmin) recordPinFailure(PinCounter.ADMIN) else null
            val lockoutSecs = if (acceptsTarget) {
                profileFailureLock
            } else {
                listOfNotNull(profileFailureLock, adminFailureLock).maxOrNull()
            }
            return PinVerifyOutcome(
                ok = false,
                lockoutMessage = lockoutSecs?.let(::formatTryAgainSeconds) ?: parentalLockoutMsg,
            )
        }
        return PinVerifyOutcome(ok = false, lockoutMessage = parentalLockoutMsg)
    }

    companion object {
        fun syncPinOwner(
            profiles: List<UserProfileEntity>,
            changes: List<SyncParentalRelaxation>,
        ): UserProfileEntity? {
            val id = changes.firstOrNull()?.profileId ?: return null
            if (changes.any { it.profileId != id || (it.kind != SyncParentalRelaxationKind.CHANGE_PROFILE_PIN &&
                    it.kind != SyncParentalRelaxationKind.DELETE_PROTECTED_PROFILE) }
            ) return null
            return profiles.singleOrNull { it.id == id && !it.isKidsProfile && it.pinHash.isNotBlank() }
        }

        const val PREF_ACTIVE_PROFILE_ID = "active_profile_id"
        const val PREF_ACTIVE_PROFILE_REQUIRES_PIN = "startup_cache_profile_requires_pin"
        private const val PREF_SYNC_TOMBSTONES = "user_sync_tombstones_v1"

        /** D-17: id of the synthetic placeholder active while a PIN-protected restored profile awaits its PIN. */
        internal const val UNAVAILABLE_PROFILE_ID = "__profiles_unavailable__"
        const val LOCKED_PROFILE_ID = "__profile_locked__"

        /** Pre-3.4.3 global last-tuned channel key (migrated per profile on first start). */
        const val LEGACY_PREF_LAST_CHANNEL_ID = "last_channel_id"
        private const val PREF_LAST_CHANNEL_ID_PREFIX = "last_channel_id_"

        /** D-42: last tuned live channel is stored per profile. */
        fun lastChannelPrefKey(profileId: String): String =
            PREF_LAST_CHANNEL_ID_PREFIX + profileId.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }

        /**
         * Restrictive placeholder (Kids rules apply, no data) used until the user picks a profile and enters
         * its PIN. Never persisted and never listed among [MainUiState.profiles].
         */
        fun lockedPlaceholderProfile(): UserProfileEntity = UserProfileEntity(
            id = LOCKED_PROFILE_ID,
            name = "",
            isKidsProfile = true,
        )

        /** Leaving the locked placeholder is not "leaving Kids Mode": only the target profile's own PIN applies. */
        fun isLeavingKids(current: UserProfileEntity, target: UserProfileEntity): Boolean =
            current.isKidsProfile && current.id != LOCKED_PROFILE_ID && !target.isKidsProfile

        /**
         * Lockout of a gate that accepts a profile PIN and/or the parent PIN: null while any accepted PIN can be
         * tried now, otherwise the seconds until the first of them reopens.
         */
        fun combinedLockoutSeconds(
            profilePinAccepted: Boolean,
            profileLockSeconds: Int?,
            parentPinAccepted: Boolean,
            parentLockSeconds: Int?,
        ): Int? {
            if (!profilePinAccepted && !parentPinAccepted) return null
            if (profilePinAccepted && profileLockSeconds == null) return null
            if (parentPinAccepted && parentLockSeconds == null) return null
            return listOfNotNull(
                profileLockSeconds.takeIf { profilePinAccepted },
                parentLockSeconds.takeIf { parentPinAccepted },
            ).minOrNull()
        }

        /** D-19: which PIN steps switching from the active profile to [target] needs. */
        fun profileSwitchPinSteps(state: MainUiState, target: UserProfileEntity): ProfileSwitchPinSteps {
            if (target.id == state.activeProfile.id) return ProfileSwitchPinSteps(kidsExitPin = false, targetPin = false)
            val leavingKids = isLeavingKids(state.activeProfile, target)
            val adminPinSet = state.profiles.any {
                it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
            }
            val kidsExit = leavingKids && (state.parent.enabled || adminPinSet)
            val coveredByKidsExit = kidsExit && target.id == UserProfileEntity.DEFAULT_ID && !target.isKidsProfile
            return ProfileSwitchPinSteps(
                kidsExitPin = kidsExit,
                targetPin = target.pinHash.isNotBlank() && !coveredByKidsExit,
            )
        }

        /** D-18: PIN needed to edit [existing] (PIN change/clear, Kids Mode off) or to delete it. */
        fun manageAuthRequirement(
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            deleting: Boolean,
            adminPinSet: Boolean,
            parentalEnabled: Boolean,
            parentPinVerified: Boolean,
        ): ProfileManageAuth = manageAuthRequirement(
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = false,
            deleting = deleting,
            adminPinSet = adminPinSet,
            parentalEnabled = parentalEnabled,
            parentPinVerified = parentPinVerified,
        )

        /**
         * D-18: PIN needed to edit [existing] (PIN change/clear, Kids Mode off, widening a Kids profile's allowed
         * groups or country filter, see [widensKidsScope]) or to delete it. Turning Kids Mode off and widening a
         * Kids profile need the admin (Default) or parent PIN; the Kids profile's own PIN is not enough.
         */
        fun manageAuthRequirement(
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            widensKidsScope: Boolean,
            deleting: Boolean,
            adminPinSet: Boolean,
            parentalEnabled: Boolean,
            parentPinVerified: Boolean,
        ): ProfileManageAuth = manageAuthRequirement(
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = widensKidsScope,
            changesPlexHomeUser = false,
            deleting = deleting,
            adminPinSet = adminPinSet,
            parentalEnabled = parentalEnabled,
            parentPinVerified = parentPinVerified,
        )

        /**
         * D-18: PIN needed to edit [existing] (including rebinding or clearing `plexHomeUserUuid` on Kids or
         * PIN-protected profiles) or to delete it.
         */
        fun manageAuthRequirement(
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            widensKidsScope: Boolean,
            changesPlexHomeUser: Boolean,
            deleting: Boolean,
            adminPinSet: Boolean,
            parentalEnabled: Boolean,
            parentPinVerified: Boolean,
        ): ProfileManageAuth {
            // A Kids-settings unlock only proves the parent when a parent/admin PIN actually exists.
            if (parentPinVerified && (adminPinSet || parentalEnabled)) return ProfileManageAuth.NONE
            // M09 / VM-H-06: Deleting, turning off Kids, widening scope, or changing Plex Home binding on a Kids
            // profile requires ADMIN_ONLY when an admin or parent PIN exists.
            if ((turnsOffKids || widensKidsScope || changesPlexHomeUser || deleting) &&
                existing.isKidsProfile && (adminPinSet || parentalEnabled)
            ) {
                return ProfileManageAuth.ADMIN_ONLY
            }
            if ((changesPin || changesPlexHomeUser || deleting) && existing.pinHash.isNotBlank()) {
                return ProfileManageAuth.TARGET_OR_ADMIN
            }
            return ProfileManageAuth.NONE
        }

        /** UI convenience for [manageAuthRequirement] using the current [state]. */
        fun manageAuthRequirement(
            state: MainUiState,
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            deleting: Boolean,
        ): ProfileManageAuth = manageAuthRequirement(
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            deleting = deleting,
            adminPinSet = state.profiles.any {
                it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
            },
            parentalEnabled = state.parent.enabled,
            parentPinVerified = state.isParentPinVerified,
        )

        /** UI convenience for [manageAuthRequirement] (with Kids-scope widening) using the current [state]. */
        fun manageAuthRequirement(
            state: MainUiState,
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            widensKidsScope: Boolean,
            deleting: Boolean,
        ): ProfileManageAuth = manageAuthRequirement(
            state = state,
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = widensKidsScope,
            changesPlexHomeUser = false,
            deleting = deleting,
        )

        /** UI convenience for [manageAuthRequirement] (with Kids-scope widening and Plex binding) using [state]. */
        fun manageAuthRequirement(
            state: MainUiState,
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            widensKidsScope: Boolean,
            changesPlexHomeUser: Boolean,
            deleting: Boolean,
        ): ProfileManageAuth = manageAuthRequirement(
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = widensKidsScope,
            changesPlexHomeUser = changesPlexHomeUser,
            deleting = deleting,
            adminPinSet = state.profiles.any {
                it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
            },
            parentalEnabled = state.parent.enabled,
            parentPinVerified = state.isParentPinVerified,
        )

        /** Swift-friendly: whether the edit/delete described needs an authorizing PIN (see [manageAuthRequirement]). */
        fun manageAuthPinRequired(
            state: MainUiState,
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            deleting: Boolean,
        ): Boolean = manageAuthRequirement(state, existing, changesPin, turnsOffKids, deleting) != ProfileManageAuth.NONE

        /** Swift-friendly [manageAuthPinRequired] that also covers widening a Kids profile ([widensKidsScope]). */
        fun manageAuthPinRequired(
            state: MainUiState,
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            widensKidsScope: Boolean,
            deleting: Boolean,
        ): Boolean = manageAuthRequirement(
            state = state,
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = widensKidsScope,
            changesPlexHomeUser = false,
            deleting = deleting,
        ) != ProfileManageAuth.NONE

        /** Swift-friendly [manageAuthPinRequired] covering Kids widening and Plex Home user changes. */
        fun manageAuthPinRequired(
            state: MainUiState,
            existing: UserProfileEntity,
            changesPin: Boolean,
            turnsOffKids: Boolean,
            widensKidsScope: Boolean,
            changesPlexHomeUser: Boolean,
            deleting: Boolean,
        ): Boolean = manageAuthRequirement(
            state = state,
            existing = existing,
            changesPin = changesPin,
            turnsOffKids = turnsOffKids,
            widensKidsScope = widensKidsScope,
            changesPlexHomeUser = changesPlexHomeUser,
            deleting = deleting,
        ) != ProfileManageAuth.NONE

        fun changesPlexHomeUser(
            existing: UserProfileEntity,
            plexHomeUserUuid: String?,
            clearPlexHomeUserUuid: Boolean,
        ): Boolean {
            val nextUuid = when {
                clearPlexHomeUserUuid -> null
                plexHomeUserUuid != null -> plexHomeUserUuid.trim().takeIf { it.isNotEmpty() }
                else -> existing.plexHomeUserUuid
            }?.trim()?.takeIf { it.isNotEmpty() }
            val currentUuid = existing.plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() }
            return !nextUuid.equals(currentUuid, ignoreCase = true)
        }

        /**
         * AND-6: whether an edit of the Kids profile [existing] (same arguments as [updateProfile]) lets it see
         * more: allowed groups cleared or gaining a group, or an active country filter cleared or changed.
         * Narrowing (adding a first allow-list or removing groups) stays free. Non-Kids profiles never widen.
         */
        fun widensKidsScope(
            existing: UserProfileEntity,
            allowedGroupsJson: String?,
            countryFilterJson: String?,
            clearAllowedGroups: Boolean,
            clearCountryFilter: Boolean,
        ): Boolean = widensKidsScope(
            existing = existing,
            allowedGroupsJson = allowedGroupsJson,
            countryFilterJson = countryFilterJson,
            clearAllowedGroups = clearAllowedGroups,
            clearCountryFilter = clearCountryFilter,
            plexHomeUserUuid = null,
            clearPlexHomeUserUuid = false,
        )

        /**
         * AND-6 / VM-H-06: whether an edit of the Kids profile [existing] widens its allowed groups, changes an
         * active country filter, or modifies/clears its Plex Home user binding. Non-Kids profiles never widen.
         */
        fun widensKidsScope(
            existing: UserProfileEntity,
            allowedGroupsJson: String?,
            countryFilterJson: String?,
            clearAllowedGroups: Boolean,
            clearCountryFilter: Boolean,
            plexHomeUserUuid: String?,
            clearPlexHomeUserUuid: Boolean,
        ): Boolean {
            if (!existing.isKidsProfile) return false
            val currentGroups = parseAllowedGroups(existing.allowedGroupsJson)
            val nextGroupsJson = when {
                clearAllowedGroups -> null
                allowedGroupsJson != null -> allowedGroupsJson.trim().takeIf { it.isNotEmpty() }
                else -> existing.allowedGroupsJson
            }
            val nextGroups = parseAllowedGroups(nextGroupsJson)
            val groupsWiden = currentGroups.isNotEmpty() &&
                (nextGroups.isEmpty() || !currentGroups.containsAll(nextGroups))
            val currentCountry = parseCountryFilter(existing.countryFilterJson)
            val nextCountry = parseCountryFilter(
                mergeCountryFilterJson(existing.countryFilterJson, countryFilterJson, clearCountryFilter),
            )
            val countryWidens = currentCountry != null && nextCountry != currentCountry
            val plexChanges = changesPlexHomeUser(existing, plexHomeUserUuid, clearPlexHomeUserUuid)
            return groupsWiden || countryWidens || plexChanges
        }
        private const val MAX_FAILED_PIN_ATTEMPTS = 5
        private val LOCKOUT_DURATIONS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)
        private val MAX_LOCKOUT_MS = LOCKOUT_DURATIONS_MS.last()

        private fun hasPolicyOrIdentityChange(previous: UserProfileEntity, next: UserProfileEntity): Boolean =
            previous.isKidsProfile != next.isKidsProfile ||
                previous.allowedGroupsJson != next.allowedGroupsJson ||
                previous.countryFilterJson != next.countryFilterJson ||
                previous.plexHomeUserUuid != next.plexHomeUserUuid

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
            if (allowed.isNotEmpty()) {
                val clean = categoryName.trim()
                if (clean.isEmpty()) return false
                if (allowed.none { it.equals(clean, ignoreCase = true) }) return false
            }
            if (profile.isKidsProfile) {
                return ParentalGate.allowsVodCategory(
                    categoryName = categoryName,
                    rules = ParentalGate.effectiveRules(ParentRules(), profile),
                )
            }
            return true
        }

        /**
         * Precompiled per-batch channel filter for [profile] to avoid repeated lock acquisitions,
         * linear `allowedGroups` scans, and `ParentRules` allocations across large channel catalogs.
         */
        class ChannelFilterPredicate internal constructor(
            private val allowedGroupsLower: Set<String>,
            private val kidsRules: ParentRules?,
            private val countryFilter: CountryFilterConfig?,
        ) {
            val isUnrestricted: Boolean
                get() = allowedGroupsLower.isEmpty() && kidsRules == null && countryFilter == null

            fun allows(
                channel: ChannelEntity,
                customGroup: String? = null,
                sourceType: String? = null,
            ): Boolean {
                if (allowedGroupsLower.isNotEmpty()) {
                    val cleanCustomGroup = customGroup?.trim()?.takeIf { it.isNotEmpty() }
                    val effectiveBucket = cleanCustomGroup ?: channel.bucket.trim()
                    val rawGroup = if (cleanCustomGroup != null) "" else channel.rawGroup.trim()
                    val groupMatched = (effectiveBucket.isNotEmpty() && effectiveBucket.lowercase() in allowedGroupsLower) ||
                        (rawGroup.isNotEmpty() && rawGroup.lowercase() in allowedGroupsLower)
                    if (!groupMatched) return false
                }
                if (kidsRules != null && !ParentalGate.allowsChannel(channel, kidsRules, customGroup)) {
                    return false
                }
                if (countryFilter != null && !CountryChannelFilter.matches(channel, countryFilter, sourceType)) {
                    return false
                }
                return true
            }
        }

        fun compileChannelFilter(profile: UserProfileEntity): ChannelFilterPredicate {
            val allowedLower = parseAllowedGroups(profile.allowedGroupsJson)
                .mapTo(HashSet()) { it.lowercase() }
            val kidsRules = if (profile.isKidsProfile) {
                ParentalGate.effectiveRules(ParentRules(), profile)
            } else {
                null
            }
            val countryFilter = parseCountryFilter(profile.countryFilterJson)?.takeIf { it.isActive }
            return ChannelFilterPredicate(
                allowedGroupsLower = allowedLower,
                kidsRules = kidsRules,
                countryFilter = countryFilter,
            )
        }

        fun allowsChannel(
            channel: ChannelEntity,
            profile: UserProfileEntity,
            customGroup: String? = null,
            sourceType: String? = null,
        ): Boolean {
            val allowed = parseAllowedGroups(profile.allowedGroupsJson)
            if (allowed.isNotEmpty()) {
                val cleanCustomGroup = customGroup?.trim()?.takeIf { it.isNotEmpty() }
                val effectiveBucket = cleanCustomGroup ?: channel.bucket.trim()
                val rawGroup = if (cleanCustomGroup != null) "" else channel.rawGroup.trim()
                val groupMatched = allowed.any { g ->
                    (effectiveBucket.isNotEmpty() && g.equals(effectiveBucket, ignoreCase = true)) ||
                        (rawGroup.isNotEmpty() && g.equals(rawGroup, ignoreCase = true))
                }
                if (!groupMatched) return false
            }
            if (profile.isKidsProfile) {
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
