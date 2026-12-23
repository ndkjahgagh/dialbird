package com.dialbird.app.recording

import androidx.core.net.toUri
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.SharedPrefsCastPrefs
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.dialbird.app.CustomSeedApplier
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.cast.CastLease
import com.dialbird.app.cast.connectPersistedCastSession
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.i18n.AppLocaleContext
import kotlinx.coroutines.*
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class RecordingService : Service() {
    private class Task {
        var endMs = Long.MAX_VALUE
        @Volatile var stopped = false
        @Volatile var networkStopped = false
        @Volatile var interruption = ""
        @Volatile var capture: LiveCapture? = null
        @Volatile var linkJob: Job? = null
        @Volatile var backupJob: Job? = null
        val finalizationDone = CompletableDeferred<Unit>()
        fun stopNetwork() {
            networkStopped = true
            linkJob?.cancel()
            backupJob?.cancel()
            capture?.stop()
        }
        var deadline: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasks = mutableMapOf<String, Task>()
    private var lastStartId: Int = -1
    private var maxTimedOutStartId: Int = -1
    private var timeoutStopJob: Job? = null
    private val isTimeoutShutdown = AtomicBoolean(false)
    private val stopFinalized = AtomicBoolean(false)
    @Volatile
    private var cachedParentalRestricted: Boolean = true

    private fun stopForegroundAndSelfOnce(targetStartId: Int) {
        tryFinalizeStopOnce(
            stopFinalized = stopFinalized,
            onStopForeground = { runCatching { stopForeground(STOP_FOREGROUND_REMOVE) } },
            onStopSelf = { runCatching { stopSelfResult(targetStartId) } },
        )
    }

    private suspend fun externalPolicy() = withContext(Dispatchers.IO) {
        val id = getSharedPreferences("dialbird_prefs", MODE_PRIVATE)
            .getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
        ExternalProfilePolicy.load(DialbirdDatabase.getInstance(this@RecordingService), id, ParentalControls(this@RecordingService))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureNotificationChannel()
        scope.launch(Dispatchers.IO) {
            StreamUrlResolver.hydrateStrictHttpsPref(this@RecordingService)
            cachedParentalRestricted = runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)
        }
    }

    internal fun requestStopTask(recordingId: String) {
        scope.launch {
            val task = tasks[recordingId] ?: return@launch
            task.stopped = true
            task.stopNetwork()
        }
    }

    private fun locStr(@androidx.annotation.StringRes id: Int, vararg args: Any): String {
        val wrapped = AppLocaleContext.wrap(this)
        return if (args.isEmpty()) wrapped.getString(id) else wrapped.getString(id, *args)
    }

    private fun ensureNotificationChannel() {
        val localized = AppLocaleContext.wrap(this)
        localized.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, localized.getString(R.string.notif_recording_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(): Notification {
        ensureNotificationChannel()
        val localized = AppLocaleContext.wrap(this)
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java)
                .setAction(OPEN_LIBRARY)
                .putExtra(
                    com.dialbird.app.reminder.ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN,
                    com.dialbird.app.reminder.ReminderAlarmReceiver.internalIntentToken(this),
                )
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(localized, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_dialbird)
            .setContentTitle(localized.getString(R.string.notif_recording_title, localized.getString(R.string.app_name)))
            .setContentText(localized.getString(R.string.notif_recording_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (tasks.size == 1 && !cachedParentalRestricted) {
            val id = tasks.keys.first()
            val stop = PendingIntent.getService(
                this,
                0,
                RecordingScheduler.service(this, RecordingScheduler.STOP, id)
                    .putExtra(EXTRA_NOTIFICATION_STOP, true)
                    .setData("dialbird-recording:$id".toUri()),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, localized.getString(R.string.player_stop_recording), stop)
        }
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val id = intent?.getStringExtra("id")
        if (intent?.action == RecordingScheduler.STOP) {
            val task = tasks[id]
            if (task != null) {
                scope.launch {
                    if (intent.getBooleanExtra(EXTRA_NOTIFICATION_STOP, false) &&
                        runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)) return@launch
                    if (tasks[id] === task) {
                        task.stopped = true
                        task.stopNetwork()
                    }
                }
            }
            if (tasks.isEmpty()) stopSelfResult(lastStartId)
            return START_NOT_STICKY
        }
        if (id.isNullOrBlank() || intent?.action != RecordingScheduler.START) {
            if (tasks.isEmpty()) stopSelfResult(lastStartId)
            return START_NOT_STICKY
        }
        RecordingScheduler.traceStart(this, id, "service")
        val hasBridge = intent?.getBooleanExtra(RecordingScheduler.EXTRA_START_BRIDGE, false) == true &&
            flags and START_FLAG_REDELIVERY == 0
        val fromBootRecovery = intent?.getBooleanExtra(RecordingScheduler.EXTRA_BOOT_RECOVERY, false) == true
        // Android 12-15 requires every startForegroundService() delivery to promote via startForeground()
        // within 5 seconds, even if another overlapping recording task is already active.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION, notification())
            }
        } catch (_: RuntimeException) {
            if (hasBridge) RecordingScheduler.releaseStartBridgeWakeLock()
            // A scheduled/boot alarm can create this service even when FGS promotion is denied.
            if (!tasks.containsKey(id)) {
                val app = applicationContext
                scope.launch {
                    try {
                        if (fromBootRecovery) {
                            RecordingScheduler.markAfterBootAndWaitForForeground(app, id)
                        } else {
                            RecordingScheduler.finishUnavailable(
                                app,
                                id,
                                RecordingScheduler.androidLimitMessage(app),
                                RecordingDetailCodes.ANDROID_LIMIT,
                            )
                        }
                    } finally {
                        if (tasks.isEmpty()) stopSelfResult(startId)
                    }
                }
            } else if (tasks.isEmpty()) {
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        stopFinalized.set(false)
        isTimeoutShutdown.set(false)
        val adjacentStart = if (flags and START_FLAG_REDELIVERY == 0) {
            intent?.getLongExtra(EXTRA_ADJACENT_START, -1L)?.takeIf { it >= 0L }
        } else null // Redelivery can resume the ACTIVE row after an interrupted handoff.
        beginTask(id, hasBridge, adjacentStart)
        return START_REDELIVER_INTENT
    }

    // Both alarm deliveries and local handoffs serialize on the main thread.
    private fun beginTask(id: String, hasBridge: Boolean, adjacentStart: Long?) {
        if (tasks.containsKey(id)) {
            if (hasBridge) RecordingScheduler.releaseStartBridgeWakeLock()
            return
        }
        val task = Task()
        tasks[id] = task
        running.add(id)
        scope.launch { runRecording(id, task, hasBridge, adjacentStart) }
    }

    // The next RTC wakeup can be late. While this service is still foreground, hand
    // off at the boundary after releasing the provider lease, before slow storage
    // finalization. Keep the alarm armed as a fallback. Never wait for future work.
    private suspend fun startAdjacent(dao: RecordingDao, boundary: Long) {
        if (!scope.isActive || isTimeoutShutdown.get() || System.currentTimeMillis() < boundary) return
        val adjacent = withTimeoutOrNull(1_000L) {
            runSuspendCatching { dao.scheduledAt(boundary) }.getOrNull()
        } ?: return
        if (!scope.isActive || isTimeoutShutdown.get() || !RecordingScheduler.isDvrModuleEnabled(this)) return
        for (item in adjacent) {
            if (item.endMs <= System.currentTimeMillis() || RecordingScheduler.isAfterBoot(item) || isRunning(item.id)) continue
            RecordingScheduler.traceStart(this, item.id, "handoff", boundary)
            // A separate start ID lets Android redeliver this booking after process
            // death. A rejected handoff must leave the alarm and row untouched.
            val next = RecordingScheduler.service(this, RecordingScheduler.START, item.id)
                .putExtra(EXTRA_ADJACENT_START, boundary)
            runCatching { startService(next) }.onFailure {
                RecordingScheduler.traceStart(this, item.id, "handoff_denied", boundary)
            }
        }
    }

    private suspend fun runRecording(id: String, task: Task, hasBridge: Boolean, adjacentStart: Long?) =
        RecordingRun(id, task).execute(hasBridge, adjacentStart)

    private class Admission(
        val item: Recording,
        val store: CredentialStore,
        val sources: List<com.dialbird.app.data.db.PlaylistSourceEntity>,
        val provider: RecordingProvider,
    )

    private class RequestPlan(
        val primary: com.dialbird.app.data.config.ResolvedPlaybackRequest,
        val backup: () -> com.dialbird.app.data.config.ResolvedPlaybackRequest?,
    )

    /** Each capture owns its resources until terminal persistence and wake-lock release. */
    private inner class RecordingRun(private val id: String, private val task: Task) {
        private val db = DialbirdDatabase.getInstance(this@RecordingService)
        private val dao = db.recordingDao()
        private var record: Recording? = null
        private var claimed = false
        private var disabled = false
        private var detail = ""
        private var detailCode: String? = null
        private var incomplete = false
        private var storageFallback = false
        private var fallbackMessage = ""
        private val activeSafUri = AtomicReference<String?>(null)
        private val activeSmbPath = AtomicReference<String?>(null)
        private val activeSmbTargetId = AtomicReference<String?>(null)
        private val clearedSmbPathOnFallback = AtomicReference<String?>(null)
        private val clearedSafUriOnFallback = AtomicReference<String?>(null)
        private val activeIndexPublishJob = AtomicReference<Job?>(null)
        private val fallbackCleanupJob = AtomicReference<Job?>(null)
        private val fellBackToInternal = AtomicBoolean(false)
        private val externalBytesAtFallback = AtomicLong(0L)
        private val latestAdMarkersJson = AtomicReference<String?>(null)
        private val failoverCountRef = AtomicInteger(0)
        private val activeQuotaRef = AtomicReference<ProviderQuota?>(null)
        private var smbConfigSnapshot = com.dialbird.app.data.config.SmbDvrConfig()
        private var smbTargetIdSnapshot: String? = null
        private var wake: PowerManager.WakeLock? = null
        private var startedLate = false
        private var resumedAfterRestart = false
        private var preservePriorAdMarkers = false

        suspend fun execute(hasBridge: Boolean, adjacentStart: Long?) {
            try {
                val admission = admit(hasBridge, adjacentStart) ?: return
                val plan = planRequests(admission)
                capture(admission.item, admission.store, plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!task.stopped && (record?.endMs ?: 0L) > System.currentTimeMillis()) {
                    val (msg, code) = recordingFailure(this@RecordingService, e)
                    detail = msg
                    detailCode = detailCode ?: code
                    incomplete = true
                }
            } finally {
                finishRecording()
            }
        }

        private suspend fun admit(hasBridge: Boolean, adjacentStart: Long?): Admission? {
            // M167: Acquire provisional wakelock immediately at the top of runRecording and hand off
            // from RecordingScheduler's bridging wakelock before any IO or DB work runs.
            wake = runCatching {
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:Recording")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire(60_000L)
                    }
            }.getOrNull()
            if (hasBridge) RecordingScheduler.releaseStartBridgeWakeLock()
            withContext(Dispatchers.IO) {
                val prefStore = AndroidSharedPreferencesStore(getSharedPreferences("dialbird_prefs", MODE_PRIVATE))
                StreamUrlResolver.hydrateStrictHttpsPref(prefStore)
                PublicDohResolver.hydrateFromPrefs(prefStore)
                cachedParentalRestricted = runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)
            }
            val item = dao.find(id) ?: return null
            RecordingScheduler.traceStart(this@RecordingService, id, "service_read", item.startMs)
            if (adjacentStart != null && (item.status != Recording.SCHEDULED || item.startMs != adjacentStart ||
                    RecordingScheduler.isAfterBoot(item) || System.currentTimeMillis() !in item.startMs until item.endMs)) return null
            // Remote household NAS index rows belong to the peer TV that is recording them — never capture locally.
            if (item.sourceId == Recording.NAS_SHARED_SOURCE_ID) return null
            // Only this instance can own an id in tasks. ACTIVE here means Android redelivered
            // the original intent after the recording process died.
            if (item.status != Recording.ACTIVE &&
                dao.transitionWithCode(id, Recording.SCHEDULED, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE) == 0) return null
            record = item
            activeSafUri.set(item.safDocumentUri)
            activeSmbPath.set(item.smbRelativePath)
            activeSmbTargetId.set(item.smbTargetId)
            task.endMs = item.endMs
            resumedAfterRestart = item.status == Recording.ACTIVE || RecordingScheduler.isAfterBoot(item)
            preservePriorAdMarkers = resumedAfterRestart && !item.adMarkersJson.isNullOrBlank()
            if (preservePriorAdMarkers) {
                latestAdMarkersJson.set(item.adMarkersJson)
            }
            if (resumedAfterRestart) {
                detail = locStr(R.string.recordings_detail_interrupted_resumed)
                incomplete = true
            }
            if (item.status == Recording.ACTIVE && RecordingScheduler.isAfterBoot(item)) {
                dao.transitionWithCode(id, Recording.ACTIVE, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE)
            }
            val actualStart = System.currentTimeMillis()
            startedLate = actualStart - item.startMs > 60_000
            val remaining = item.endMs - actualStart
            if (remaining <= 0) {
                RecordingScheduler.traceStart(this@RecordingService, id, "expired_claim", item.startMs)
                detailCode = RecordingDetailCodes.MISSED_WINDOW
                throw CaptureError(locStr(R.string.recordings_detail_missed_window), RecordingDetailCodes.MISSED_WINDOW)
            }
            val fullWakeTimeoutMs = computeWakeLockTimeoutMs(remaining)
            if (wake != null) {
                runCatching { wake?.acquire(fullWakeTimeoutMs) }
            } else {
                wake = runCatching {
                    getSystemService(PowerManager::class.java)
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:Recording")
                        ?.apply {
                            setReferenceCounted(false)
                            acquire(fullWakeTimeoutMs)
                        }
                }.getOrNull()
            }
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
            task.deadline = scope.launch { delay(remaining); task.stopNetwork() }
            withContext(Dispatchers.IO) {
                CustomSeedApplier.recoverPendingIfNeeded(applicationContext)
            }
            val sources = db.playlistSourceDao().getEnabled()
            if (sources.none { it.id == item.sourceId }) {
                disabled = true
                detailCode = RecordingDetailCodes.SOURCE_DISABLED
                throw CaptureError(locStr(R.string.recordings_detail_source_disabled_removed), RecordingDetailCodes.SOURCE_DISABLED)
            }
            val channel = withContext(Dispatchers.IO) {
                val channels = db.channelDao()
                var policy: ExternalProfilePolicy? = null
                resolveRecordingChannel(
                    booking = item,
                    sources = sources,
                    direct = channels.getById(item.channelId),
                    replacements = { offset ->
                        if (item.feedKey.isBlank()) channels.getBySource(item.sourceId)
                        else channels.getRecordingFeedCandidates(item.feedKey, item.sourceId, RECORDING_FEED_PAGE_SIZE, offset)
                    },
                    allowed = { candidate ->
                        val current = policy ?: externalPolicy().also { policy = it }
                        current.allowsChannel(candidate)
                    },
                )
            } ?: run {
                detailCode = RecordingDetailCodes.STREAM_ERROR
                throw CaptureError(locStr(R.string.recordings_detail_channel_removed), RecordingDetailCodes.STREAM_ERROR)
            }
            val store = withContext(Dispatchers.IO) {
                val cs = CredentialStore.getInstance(this@RecordingService)
                runCatching {
                    syncSecretRedactionRegistry(cs)
                }
                cs
            }
            val provider = withContext(Dispatchers.IO) { RecordingProvider(channel, sources, store::getSecrets) }
            val quota = provider.quota
            activeQuotaRef.set(quota)
            reclaimUnattendedCast(quota, sources, provider)
            claimed = StreamCapacity.device.record(task, quota)
            // Exact alarms may deliver the next programme slightly before the boundary while
            // the previous writer is still closing its response. Never open a second connection
            // until the previous writer has actually returned its lease.
            val closeDeadline = android.os.SystemClock.elapsedRealtime() + 8000L
            while (!claimed && !task.stopped && System.currentTimeMillis() < item.endMs &&
                android.os.SystemClock.elapsedRealtime() < closeDeadline &&
                tasks.values.any { it !== task && it.endMs <= System.currentTimeMillis() + 5_000L }) {
                delay(100)
                claimed = StreamCapacity.device.record(task, quota)
            }
            if (!claimed && !task.stopped) {
                detailCode = RecordingDetailCodes.STREAM_ERROR
                throw CaptureError(locStr(R.string.recordings_detail_another_recording_conn), RecordingDetailCodes.STREAM_ERROR)
            }
            if (!claimed) return null
            if (!com.dialbird.app.player.ViewerTransport.awaitHandoff(quota.account)) {
                detailCode = RecordingDetailCodes.STREAM_ERROR
                throw CaptureError(locStr(R.string.err_prev_stream_closing), RecordingDetailCodes.STREAM_ERROR)
            }
            if (task.stopped || System.currentTimeMillis() >= item.endMs) return null
            return Admission(item, store, sources, provider)
        }

        /** A cast that outlived the process still uses a provider connection that no lease accounts for. */
        private suspend fun reclaimUnattendedCast(
            quota: ProviderQuota,
            sources: List<com.dialbird.app.data.db.PlaylistSourceEntity>,
            provider: RecordingProvider,
        ) = CastLease.device.reclaim(
            prefs = SharedPrefsCastPrefs(getSharedPreferences("dialbird_prefs", MODE_PRIVATE)),
            recording = quota,
            quotaFor = { sourceId -> ProviderQuota.forSource(sourceId, sources, provider.groups) },
            connect = { sessionId, ref -> connectPersistedCastSession(this@RecordingService, sessionId, ref) },
        )

        private suspend fun planRequests(admission: Admission): RequestPlan {
            val provider = admission.provider
            val uaPref = withContext(Dispatchers.IO) {
                getSharedPreferences("dialbird_prefs", MODE_PRIVATE).getString("default_user_agent", null)
                    ?: StreamUrlResolver.DEFAULT_USER_AGENT
            }
            val req = coroutineScope {
                val link = async(Dispatchers.IO) {
                    com.dialbird.app.data.ingest.SyncRequests.run {
                        provider.playbackRequest(uaPref).materialize()
                    }
                }
                task.linkJob = link
                if (task.stopped || task.networkStopped) link.cancel()
                try { link.await() } finally { task.linkJob = null }
            }
            return RequestPlan(req, planFailovers(admission, uaPref, req.url))
        }

        private suspend fun planFailovers(
            admission: Admission,
            uaPref: String,
            primaryUrl: String,
        ): () -> com.dialbird.app.data.config.ResolvedPlaybackRequest? {
            val sources = admission.sources
            val provider = admission.provider
            val channel = provider.channel
            val quota = provider.quota
            // Build ordered finite failover cursor: primary Xtream mirrors first, then explicit/canonical peers + all their mirrors.
            val failoverQueue = ArrayDeque<LiveCapture.Companion.DvrFailoverTarget>()
            val seenFailoverUrls = HashSet<String>().apply { add(primaryUrl) }
            withContext(Dispatchers.IO) {
                val policy = externalPolicy()
                val enabledById = sources.associateBy { it.id }
                val seenBackupIds = HashSet<String>().apply { add(channel.channelId) }
                val peers = ArrayList<Pair<com.dialbird.app.data.db.ChannelEntity, com.dialbird.app.data.db.PlaylistSourceEntity>>()
                val explicitId = db.channelPrefDao().getById(channel.channelId)?.backupChannelId?.trim()
                if (!explicitId.isNullOrEmpty() && seenBackupIds.add(explicitId)) {
                    val explicitCh = db.channelDao().getById(explicitId)
                    val explicitSrc = explicitCh?.let { enabledById[it.sourceId] }
                    if (explicitCh != null && explicitSrc != null &&
                        policy.allowsChannel(explicitCh)
                    ) {
                        peers.add(explicitCh to explicitSrc)
                    }
                }
                if (channel.canonicalKey.isNotBlank()) {
                    val canonicalPeers = db.channelDao().recordingBackupCandidates(
                        feed = channel.canonicalKey,
                        excludeSourceId = channel.sourceId,
                        limit = 16,
                    ).filter { it.channelId !in seenBackupIds && policy.allowsChannel(it) }
                        .take(2)
                    for (peer in canonicalPeers) {
                        val peerSrc = enabledById[peer.sourceId] ?: continue
                        if (seenBackupIds.add(peer.channelId)) {
                            peers.add(peer to peerSrc)
                        }
                    }
                }
                failoverQueue.addAll(
                    LiveCapture.buildOrderedDvrFailoverTargets(
                        primaryChannel = channel,
                        primarySource = provider.source,
                        primarySecrets = provider.secrets,
                        peers = peers,
                        secretsForSource = provider::secretsFor,
                        primaryDnsIndex = 0,
                    ),
                )
            }
            val backupRequestProvider: () -> com.dialbird.app.data.config.ResolvedPlaybackRequest? = {
                var resolvedBackup: com.dialbird.app.data.config.ResolvedPlaybackRequest? = null
                fun isFailoverActive(): Boolean = !task.stopped && !task.networkStopped && scope.isActive
                fun rollbackQuota(targetQuota: ProviderQuota): Boolean = rollbackRecordingQuotaBounded(
                    timeoutMs = FAILOVER_MAIN_TRANSFER_TIMEOUT_MS,
                    transferOnMain = { StreamCapacity.device.transferRecording(task, targetQuota) },
                )
                while (resolvedBackup == null && isFailoverActive()) {
                    val nextTarget = synchronized(failoverQueue) {
                        if (failoverQueue.isEmpty()) null else failoverQueue.removeFirst()
                    } ?: break
                    val bCh = nextTarget.channel
                    val bSrc = nextTarget.source ?: continue
                    if (!nextTarget.isSamePrimarySource) {
                        val allowed = runBoundedFailoverStep(
                            parentScope = scope,
                            dispatcher = Dispatchers.IO,
                            timeoutMs = FAILOVER_POLICY_TIMEOUT_MS,
                            isCancelled = { !isFailoverActive() },
                            onJobCreated = { task.backupJob = it },
                            onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                        ) {
                            externalPolicy().allowsChannel(bCh)
                        } ?: false
                        if (!allowed) continue
                    }
                    val currentQuota = activeQuotaRef.get() ?: quota
                    var quotaTransferred = false
                    try {
                        if (!nextTarget.isSamePrimarySource) {
                            val bQuota = ProviderQuota.forSource(bSrc.id, sources, provider.groups)
                            if (bQuota.account != currentQuota.account) {
                                runBoundedFailoverStep(
                                    parentScope = scope,
                                    dispatcher = Dispatchers.Main.immediate,
                                    timeoutMs = FAILOVER_CAST_RECLAIM_TIMEOUT_MS,
                                    isCancelled = { !isFailoverActive() },
                                    onJobCreated = { task.backupJob = it },
                                    onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                                ) {
                                    reclaimUnattendedCast(bQuota, sources, provider)
                                }
                                val transferred = runBoundedFailoverStep(
                                    parentScope = scope,
                                    dispatcher = Dispatchers.Main.immediate,
                                    timeoutMs = FAILOVER_MAIN_TRANSFER_TIMEOUT_MS,
                                    isCancelled = { !isFailoverActive() },
                                    onJobCreated = { task.backupJob = it },
                                    onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                                ) {
                                    StreamCapacity.device.transferRecording(task, bQuota)
                                } ?: false
                                if (!transferred) continue
                                quotaTransferred = true
                                activeQuotaRef.set(bQuota)
                                if (!isFailoverActive()) {
                                    if (rollbackQuota(currentQuota)) {
                                        activeQuotaRef.set(currentQuota)
                                    }
                                    quotaTransferred = false
                                    break
                                }
                                val handedOff = runBoundedFailoverStep(
                                    parentScope = scope,
                                    dispatcher = Dispatchers.IO,
                                    timeoutMs = FAILOVER_HANDOFF_TIMEOUT_MS,
                                    isCancelled = { !isFailoverActive() },
                                    onJobCreated = { task.backupJob = it },
                                    onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                                ) {
                                    com.dialbird.app.player.ViewerTransport.awaitHandoff(bQuota.account)
                                } ?: false
                                if (!handedOff) {
                                    if (rollbackQuota(currentQuota)) {
                                        activeQuotaRef.set(currentQuota)
                                    }
                                    quotaTransferred = false
                                    continue
                                }
                                com.dialbird.app.player.ViewerTransport.captureClosed(currentQuota.account)
                            }
                        }
                        if (!isFailoverActive()) {
                            if (quotaTransferred) {
                                if (rollbackQuota(currentQuota)) {
                                    activeQuotaRef.set(currentQuota)
                                }
                                quotaTransferred = false
                            }
                            break
                        }
                        val candidate = runBoundedFailoverStep(
                            parentScope = scope,
                            dispatcher = Dispatchers.IO,
                            timeoutMs = FAILOVER_RESOLVE_TIMEOUT_MS,
                            isCancelled = { !isFailoverActive() },
                            onJobCreated = { task.backupJob = it },
                            onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                        ) {
                            com.dialbird.app.data.ingest.SyncRequests.run {
                                StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                                    bCh,
                                    bSrc,
                                    provider.secretsFor(bSrc.id),
                                    uaPref,
                                    nextTarget.dnsIndex,
                                ).materialize()
                            }
                        }
                        val isUniqueCandidate = candidate != null && synchronized(seenFailoverUrls) {
                            seenFailoverUrls.add(candidate.url)
                        }
                        if (isUniqueCandidate && isFailoverActive()) {
                            resolvedBackup = candidate
                            quotaTransferred = false
                        } else if (quotaTransferred) {
                            if (rollbackQuota(currentQuota)) {
                                activeQuotaRef.set(currentQuota)
                            }
                            quotaTransferred = false
                        }
                    } catch (e: CancellationException) {
                        if (quotaTransferred) {
                            try {
                                if (rollbackQuota(currentQuota)) {
                                    activeQuotaRef.set(currentQuota)
                                }
                            } catch (_: Throwable) {
                                // Best-effort rollback before propagating cancellation.
                            }
                        }
                        throw e
                    }
                }
                resolvedBackup
            }
            return backupRequestProvider
        }

        private suspend fun capture(item: Recording, store: CredentialStore, plan: RequestPlan) {
            val currentPartIndex = if (resumedAfterRestart) {
                val priorExternal = if (!activeSmbPath.get().isNullOrBlank() || !activeSafUri.get().isNullOrBlank()) 1 else 0
                val priorLocal = withContext(Dispatchers.IO) {
                    item.mediaParts(this@RecordingService).size
                }
                priorExternal + priorLocal
            } else {
                0
            }
            val directory = withContext(Dispatchers.IO) { item.newCaptureDirectory(this@RecordingService) }
            val (smbConfig, smbHostAllowed) = withContext(Dispatchers.IO) {
                val cfg = store.getSmbDvrConfig()
                cfg to (cfg.isConfigured && SmbRecordingStorage.isAllowedLanSmbHost(cfg.host))
            }
            smbConfigSnapshot = smbConfig
            smbTargetIdSnapshot = SmbRecordingStorage.computeTargetId(smbConfig)
            val configuredSafTree = RecordingStorage.readSafTreeUri(this@RecordingService)
            // M04: when resuming a capture that already wrote local internal parts, stay local so
            // chronological part order is never reversed by prepending a later external NAS/SAF part.
            val hasPriorInternalMedia = resumedAfterRestart && withContext(Dispatchers.IO) {
                item.mediaParts(this@RecordingService).isNotEmpty()
            }
            val canTrySmb = !hasPriorInternalMedia &&
                smbHostAllowed &&
                activeSmbPath.get().isNullOrBlank() &&
                activeSafUri.get().isNullOrBlank()
            val canTrySaf = !hasPriorInternalMedia &&
                configuredSafTree != null &&
                activeSafUri.get().isNullOrBlank() &&
                activeSmbPath.get().isNullOrBlank()
            // Storage target cascade: SMB/NAS (LAN-valid & reachable) -> SAF External Folder -> Internal noBackupFilesDir
            val externalOutputFactory: (() -> OutputStream?)? = if (canTrySmb || canTrySaf) {
                {
                    if (task.stopped || task.networkStopped) {
                        null
                    } else {
                        var opened: OutputStream? = null
                        val fileName = RecordingStorage.buildSafFileName(item)
                        if (canTrySmb) {
                            val smbHandle = runCatching {
                                SmbRecordingStorage.openRecordingOutputStream(smbConfig, fileName)
                            }.getOrNull()
                            if (smbHandle != null) {
                                val smbPersisted = try {
                                    persistExternalDestinationSync {
                                        dao.updateSmbRelativePath(id, smbHandle.relativePath, smbTargetIdSnapshot)
                                    }
                                } catch (e: CancellationException) {
                                    runCatching { smbHandle.close() }
                                    runCatching { SmbRecordingStorage.deleteRecording(smbConfig, smbHandle.relativePath) }
                                    throw e
                                }
                                if (smbPersisted) {
                                    activeSmbPath.set(smbHandle.relativePath)
                                    activeSmbTargetId.set(smbTargetIdSnapshot)
                                    // Publish active recording to shared NAS manifest asynchronously off the capture open path
                                    val activeEntry = item.copy(
                                        status = Recording.ACTIVE,
                                        smbRelativePath = smbHandle.relativePath,
                                        smbTargetId = smbTargetIdSnapshot,
                                    )
                                    activeIndexPublishJob.set(
                                        scope.launch(Dispatchers.IO) {
                                            runCatching { SmbSharedDvrIndex.publishRecording(smbConfig, activeEntry) }
                                        }
                                    )
                                    opened = smbHandle.outputStream
                                } else {
                                    // Fail closed: never stream media to NAS if Room cannot persist its destination path.
                                    runCatching { smbHandle.close() }
                                    runCatching { SmbRecordingStorage.deleteRecording(smbConfig, smbHandle.relativePath) }
                                    storageFallback = true
                                    fallbackMessage = locStr(R.string.recordings_capture_external_fallback)
                                }
                            }
                        }
                        if (opened == null && configuredSafTree != null && !task.stopped && !task.networkStopped) {
                            val docUri = RecordingStorage.createSafTsDocument(
                                this@RecordingService,
                                configuredSafTree,
                                fileName,
                            )
                            if (docUri != null) {
                                val safStream = RecordingStorage.openSafOutputStream(this@RecordingService, docUri, "w")
                                if (safStream == null) {
                                    RecordingStorage.deleteSafDocument(this@RecordingService, docUri.toString())
                                } else {
                                    val safPersisted = try {
                                        persistExternalDestinationSync {
                                            dao.updateSafDocumentUri(id, docUri.toString())
                                        }
                                    } catch (e: CancellationException) {
                                        runCatching { safStream.close() }
                                        runCatching { RecordingStorage.deleteSafDocument(this@RecordingService, docUri.toString()) }
                                        throw e
                                    }
                                    if (safPersisted) {
                                        if (canTrySmb) {
                                            storageFallback = true
                                            fallbackMessage = locStr(R.string.recordings_capture_external_fallback)
                                        }
                                        activeSafUri.set(docUri.toString())
                                        opened = safStream
                                    } else {
                                        // Fail closed: clean up SAF document and trigger local fallback.
                                        runCatching { safStream.close() }
                                        runCatching { RecordingStorage.deleteSafDocument(this@RecordingService, docUri.toString()) }
                                        storageFallback = true
                                        fallbackMessage = locStr(R.string.recordings_capture_external_fallback)
                                    }
                                }
                            }
                        }
                        opened
                    }
                }
            } else null

            // If Run 1 captured to SMB and process restart forced Run 2 onto local storage, withdraw any
            // stale ACTIVE shared NAS manifest entry immediately so peer TVs don't stay stuck chasing Run 1.
            val priorSmbPath = activeSmbPath.get()
            if (resumedAfterRestart && !priorSmbPath.isNullOrBlank() && externalOutputFactory == null &&
                smbHostAllowed && smbTargetIdSnapshot != null && activeSmbTargetId.get() == smbTargetIdSnapshot
            ) {
                val priorSubdir = SmbRecordingStorage.sanitizeRelativeFilePath(priorSmbPath)?.substringBeforeLast('\\', "")
                scope.launch(Dispatchers.IO) {
                    runCatching { SmbSharedDvrIndex.removeRecording(smbConfig, id, subdirOverride = priorSubdir) }
                }
            }

            // M152: Decouple Room metadata updates (ad markers & backup failovers) from the live
            // capture thread via a CONFLATED channel so EPG/catalog FTS commits never stall capture.
            val metadataUpdates = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val metadataWriterJob = scope.launch(Dispatchers.IO) {
                for (signal in metadataUpdates) {
                    runSuspendCatching {
                        val markersToKeep = latestAdMarkersJson.get() ?: item.adMarkersJson
                        dao.updateCaptureMetadata(id, markersToKeep, failoverCountRef.get())
                    }
                }
            }

            val capture = LiveCapture(
                dir = directory,
                request = plan.primary,
                endMs = item.endMs,
                outputStreamFactory = externalOutputFactory,
                onStorageFallback = { reason ->
                    storageFallback = true
                    fallbackMessage = reason
                    if (fellBackToInternal.compareAndSet(false, true)) {
                        val extBytes = activeBytes[id] ?: 0L
                        externalBytesAtFallback.set(extBytes)
                        if (extBytes < RecordingStorage.MIN_VALID_TS_BYTES) {
                            val staleSmb = activeSmbPath.getAndSet(null)
                            activeSmbTargetId.set(null)
                            val staleSaf = activeSafUri.getAndSet(null)
                            if (!staleSmb.isNullOrBlank()) clearedSmbPathOnFallback.set(staleSmb)
                            if (!staleSaf.isNullOrBlank()) clearedSafUriOnFallback.set(staleSaf)
                            if (!staleSmb.isNullOrBlank() || !staleSaf.isNullOrBlank()) {
                                fallbackCleanupJob.set(
                                    scope.launch(Dispatchers.IO) {
                                        if (!staleSmb.isNullOrBlank()) {
                                            activeIndexPublishJob.getAndSet(null)?.let { job ->
                                                job.cancel()
                                                withTimeoutOrNull(5_000L) { runSuspendCatching { job.join() } }
                                            }
                                            runSuspendCatching { dao.updateSmbRelativePath(id, null, null) }
                                            runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, staleSmb) }
                                            val staleSub = SmbRecordingStorage.sanitizeRelativeFilePath(staleSmb)?.substringBeforeLast('\\', "")
                                            runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = staleSub) }
                                        }
                                        if (!staleSaf.isNullOrBlank()) {
                                            runSuspendCatching { dao.updateSafDocumentUri(id, null) }
                                            runCatching { RecordingStorage.deleteSafDocument(this@RecordingService, staleSaf) }
                                        }
                                    }
                                )
                            }
                        }
                    }
                },
                onBytesWritten = { bytes ->
                    val previousBytes = activeBytes.put(id, bytes)
                    if (bytes > 0L && (previousBytes ?: 0L) == 0L) {
                        RecordingScheduler.traceStart(this@RecordingService, id, "first-write")
                    }
                },
                context = this@RecordingService,
                backupRequestProvider = plan.backup,
                onBackupFailover = { count ->
                    failoverCountRef.set(count)
                    metadataUpdates.trySend(Unit)
                },
                onAdMarkersUpdated = { markers ->
                    val priorMarkers = if (preservePriorAdMarkers) {
                        CommercialSkipMarkers.decode(item.adMarkersJson)
                    } else {
                        emptyList()
                    }
                    // M05: anchor markers from this capture session to its partIndex & relative media timeline
                    // rather than shifting by wall-clock elapsed downtime.
                    val anchoredNew = markers.map { m -> m.copy(partIndex = currentPartIndex) }
                    val merged = if (priorMarkers.isEmpty()) {
                        anchoredNew
                    } else {
                        val combined = ArrayList<AdBreakMarker>(priorMarkers.size + anchoredNew.size)
                        combined.addAll(priorMarkers.filter { it.partIndex != currentPartIndex })
                        combined.addAll(anchoredNew)
                        combined
                    }
                    val encoded = CommercialSkipMarkers.encode(merged)
                    latestAdMarkersJson.set(encoded)
                    metadataUpdates.trySend(Unit)
                },
                stopThresholdBytes = RecordingDiskSpacePolicy.DEFAULT_STOP_THRESHOLD_BYTES,
                onDiskSpaceWarning = {
                    runCatching {
                        val mgr = getSystemService(NotificationManager::class.java)
                        if (mgr != null && mgr.areNotificationsEnabled()) {
                            mgr.createNotificationChannel(
                                NotificationChannel(
                                    RecordingScheduler.RESUME_CHANNEL,
                                    locStr(R.string.notif_interrupted_recordings_channel),
                                    NotificationManager.IMPORTANCE_DEFAULT,
                                ),
                            )
                            val titleText = if (cachedParentalRestricted) {
                                locStr(R.string.app_name)
                            } else {
                                item.title.ifBlank { item.channelTitle }
                            }
                            mgr.notify(
                                "low_storage_${item.id}",
                                RecordingScheduler.RESUME_HINT + 2,
                                NotificationCompat.Builder(this@RecordingService, RecordingScheduler.RESUME_CHANNEL)
                                    .setSmallIcon(R.drawable.ic_stat_dialbird)
                                    .setContentTitle(titleText)
                                    .setContentText(locStr(R.string.recordings_capture_low_storage))
                                    .setAutoCancel(true)
                                    .build(),
                            )
                        }
                    }
                },
            )
            task.capture = capture
            try {
                if (!task.stopped && System.currentTimeMillis() < item.endMs) {
                    if (startedLate && detail.isEmpty()) {
                        detail = locStr(R.string.recordings_detail_started_late)
                        incomplete = true
                    }
                    val captureDetail = withContext(Dispatchers.IO) { capture.run() }
                    if (captureDetail.isNotBlank()) {
                        detail = captureDetail
                        incomplete = true
                    }
                }
            } finally {
                metadataUpdates.close()
                withContext(NonCancellable) {
                    withTimeoutOrNull(2_000L) { runSuspendCatching { metadataWriterJob.join() } }
                    runSuspendCatching {
                        val finalMarkers = latestAdMarkersJson.get() ?: item.adMarkersJson
                        dao.updateCaptureMetadata(id, finalMarkers, failoverCountRef.get())
                    }
                }
            }
        }

        private suspend fun finishRecording() {
            try {
                if (claimed) {
                    if (task.capture != null) com.dialbird.app.player.ViewerTransport.captureClosed(activeQuotaRef.get()?.account)
                    StreamCapacity.device.release(task)
                }
                task.deadline?.cancel()
                withContext(NonCancellable) {
                    val smbBudget = TimeoutBudget(
                        isTimeoutShutdown = { isTimeoutShutdown.get() },
                        totalBudgetMs = ON_TIMEOUT_SMB_TOTAL_BUDGET_MS,
                    )
                    try {
                        if (claimed && task.capture != null && !task.stopped) {
                            runSuspendCatching { startAdjacent(dao, task.endMs) }
                        }
                        activeIndexPublishJob.getAndSet(null)?.let { job ->
                            job.cancel()
                            val joinTimeout = if (isTimeoutShutdown.get()) {
                                minOf(smbBudget.remainingMs(NORMAL_SMB_JOB_JOIN_TIMEOUT_MS), ON_TIMEOUT_SMB_JOB_JOIN_CAP_MS)
                            } else {
                                NORMAL_SMB_JOB_JOIN_TIMEOUT_MS
                            }
                            if (joinTimeout > 0L) {
                                withTimeoutOrNull(joinTimeout) { runSuspendCatching { job.join() } }
                            }
                        }
                        fallbackCleanupJob.getAndSet(null)?.let { job ->
                            val joinTimeout = if (isTimeoutShutdown.get()) {
                                minOf(smbBudget.remainingMs(NORMAL_SMB_JOB_JOIN_TIMEOUT_MS), ON_TIMEOUT_SMB_JOB_JOIN_CAP_MS)
                            } else {
                                NORMAL_SMB_JOB_JOIN_TIMEOUT_MS
                            }
                            if (joinTimeout > 0L) {
                                withTimeoutOrNull(joinTimeout) { runSuspendCatching { job.join() } }
                            }
                        }
                        record?.let { item ->
                            val didFallback = fellBackToInternal.get()
                            val extBytesBeforeFallback = externalBytesAtFallback.get()
                            var finalSafUri = activeSafUri.get()
                            var finalSmbPath = activeSmbPath.get()
                            var finalSmbTargetId = activeSmbTargetId.get()
                            if (didFallback && extBytesBeforeFallback < RecordingStorage.MIN_VALID_TS_BYTES) {
                                val smbToPurge = finalSmbPath ?: clearedSmbPathOnFallback.getAndSet(null)
                                val safToPurge = finalSafUri ?: clearedSafUriOnFallback.getAndSet(null)
                                if (!smbToPurge.isNullOrBlank() || !safToPurge.isNullOrBlank()) {
                                    if (!smbToPurge.isNullOrBlank()) {
                                        val purgeSub = SmbRecordingStorage.sanitizeRelativeFilePath(smbToPurge)?.substringBeforeLast('\\', "")
                                        if (isTimeoutShutdown.get()) {
                                            val purgeBudget = minOf(smbBudget.remainingMs(0L), ON_TIMEOUT_SMB_PURGE_CAP_MS)
                                            if (purgeBudget > 0L) {
                                                runBoundedBlocking(purgeBudget) {
                                                    runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, smbToPurge) }
                                                    runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = purgeSub) }
                                                }
                                            }
                                        } else {
                                            withContext(Dispatchers.IO) {
                                                runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, smbToPurge) }
                                                runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = purgeSub) }
                                            }
                                        }
                                    }
                                    if (!safToPurge.isNullOrBlank()) {
                                        withContext(Dispatchers.IO) {
                                            runCatching { RecordingStorage.deleteSafDocument(this@RecordingService, safToPurge) }
                                        }
                                    }
                                }
                                finalSmbPath = null
                                finalSmbTargetId = null
                                finalSafUri = null
                            }
                            val resolvedSmbTargetId = if (!finalSmbPath.isNullOrBlank()) {
                                finalSmbTargetId ?: smbTargetIdSnapshot
                            } else {
                                null
                            }
                            val effectiveItem = item.copy(
                                safDocumentUri = finalSafUri,
                                smbRelativePath = finalSmbPath,
                                smbTargetId = resolvedSmbTargetId,
                            )
                            val writtenBytes = activeBytes[id] ?: 0L
                            var smbUnreachableAtFinalize = false
                            // Authoritative local HLS finalization always runs before Room persistence.
                            val hasInternalMedia = withContext(Dispatchers.IO) {
                                effectiveItem.finalizeOpenHlsPlaylists(this@RecordingService)
                                effectiveItem.mediaParts(this@RecordingService).any { it.isFile && it.length() > 0L }
                            }
                            var persistSmbPath = finalSmbPath
                            var persistSmbTargetId = resolvedSmbTargetId
                            var persistSafUri = finalSafUri
                            val outcome = run {
                                val smbCheck: SmbSizeResult? = if (!finalSmbPath.isNullOrBlank() && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                    if (isTimeoutShutdown.get()) {
                                        val statBudget = minOf(smbBudget.remainingMs(0L), ON_TIMEOUT_SMB_STAT_CAP_MS)
                                        when (val outcome = runBoundedBlocking(statBudget) {
                                            runCatching {
                                                SmbRecordingStorage.recordingSizeResult(smbConfigSnapshot, finalSmbPath)
                                            }.getOrElse { SmbSizeResult.Unreachable }
                                        }) {
                                            is BoundedOutcome.Completed -> outcome.value
                                            BoundedOutcome.TimedOut -> SmbSizeResult.Unreachable
                                        }
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            runCatching {
                                                SmbRecordingStorage.recordingSizeResult(smbConfigSnapshot, finalSmbPath)
                                            }.getOrElse { SmbSizeResult.Unreachable }
                                        }
                                    }
                                } else {
                                    null
                                }
                                smbUnreachableAtFinalize = smbCheck is SmbSizeResult.Unreachable
                                val safProbeAtFinalize: RecordingStorage.SafSizeProbe? = if (!finalSafUri.isNullOrBlank()) {
                                    withContext(Dispatchers.IO) {
                                        val parsedUri = runCatching { finalSafUri.toUri() }.getOrNull()
                                        if (parsedUri != null) {
                                            RecordingStorage.probeSafDocumentSize(this@RecordingService, parsedUri)
                                        } else {
                                            RecordingStorage.SafSizeProbe.Indeterminate
                                        }
                                    }
                                } else {
                                    null
                                }
                                val safIndeterminateWithWrittenBytes =
                                    safProbeAtFinalize is RecordingStorage.SafSizeProbe.Indeterminate &&
                                        (if (didFallback) extBytesBeforeFallback else writtenBytes) >= RecordingStorage.MIN_VALID_TS_BYTES
                                val hasMedia = withContext(Dispatchers.IO) {
                                    when (smbCheck) {
                                        is SmbSizeResult.Found -> smbCheck.bytes >= RecordingStorage.MIN_VALID_TS_BYTES ||
                                            safIndeterminateWithWrittenBytes ||
                                            effectiveItem.copy(smbRelativePath = null, smbTargetId = null).hasSavedMedia(this@RecordingService)
                                        is SmbSizeResult.Unreachable -> {
                                            val validExternalEstimate = if (didFallback) extBytesBeforeFallback else writtenBytes
                                            (item.status == Recording.ACTIVE && item.smbRelativePath == finalSmbPath &&
                                                !finalSmbPath.isNullOrBlank()) ||
                                                validExternalEstimate >= RecordingStorage.MIN_VALID_TS_BYTES ||
                                                safIndeterminateWithWrittenBytes ||
                                                effectiveItem.copy(smbRelativePath = null, smbTargetId = null).hasSavedMedia(this@RecordingService)
                                        }
                                        is SmbSizeResult.NotFound -> {
                                            persistSmbPath = null
                                            persistSmbTargetId = null
                                            safIndeterminateWithWrittenBytes ||
                                                effectiveItem.copy(smbRelativePath = null, smbTargetId = null)
                                                    .hasSavedMedia(this@RecordingService, allowSmbProbe = false)
                                        }
                                        null -> safIndeterminateWithWrittenBytes ||
                                            effectiveItem.hasSavedMedia(
                                                this@RecordingService,
                                                allowSmbProbe = !isTimeoutShutdown.get(),
                                            )
                                    }
                                }
                                val decision = recordingOutcome(
                                    playable = hasMedia,
                                    disabled = disabled,
                                    incomplete = incomplete || smbUnreachableAtFinalize,
                                    detailCode = detailCode,
                                    interrupted = task.interruption.isNotEmpty(),
                                    stopped = task.stopped,
                                    storageFallback = storageFallback,
                                    failovers = failoverCountRef.get(),
                                    safConfirmedEmpty = safProbeAtFinalize is RecordingStorage.SafSizeProbe.Empty,
                                    smbReachable = !smbUnreachableAtFinalize,
                                )
                                if (decision.deleteLocal) {
                                    withContext(Dispatchers.IO) {
                                        item.directory(this@RecordingService).deleteRecursively()
                                        // H01: never delete a SAF document whose final size probe was indeterminate.
                                        if (!finalSafUri.isNullOrBlank() && decision.deleteSaf) {
                                            val safDel = RecordingStorage.deleteSafDocumentResult(this@RecordingService, finalSafUri)
                                            if (safDel is SafDeleteResult.Deleted || safDel is SafDeleteResult.NotFound) {
                                                persistSafUri = null
                                            }
                                        }
                                    }
                                    // Never wipe smbRelativePath or delete NAS file if the NAS is merely unreachable right now.
                                    if (!finalSmbPath.isNullOrBlank() && decision.deleteSmb && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                        if (isTimeoutShutdown.get()) {
                                            val delBudget = minOf(smbBudget.remainingMs(0L), ON_TIMEOUT_SMB_PURGE_CAP_MS)
                                            if (delBudget > 0L) {
                                                runBoundedBlocking(delBudget) {
                                                    runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, finalSmbPath) }
                                                }
                                            }
                                        } else {
                                            withContext(Dispatchers.IO) {
                                                runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, finalSmbPath) }
                                            }
                                        }
                                        persistSmbPath = null
                                        persistSmbTargetId = null
                                    }
                                }
                                decision
                            }
                            val playable = outcome.playable
                            if (task.interruption.isNotEmpty()) {
                                detail = task.interruption
                                detailCode = RecordingDetailCodes.INTERRUPTED
                                incomplete = true
                            }
                            if (!playable && task.stopped) {
                                detail = locStr(R.string.recordings_detail_stopped_by_user)
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER
                            } else if (!playable && detail.isEmpty()) {
                                detail = locStr(R.string.recordings_detail_no_complete_media)
                                detailCode = detailCode ?: RecordingDetailCodes.STREAM_ERROR
                            }
                            val status = outcome.status
                            val finalFailovers = failoverCountRef.get()
                            val finalAdMarkers = latestAdMarkersJson.get() ?: item.adMarkersJson
                            val finalDetail = when {
                                detail.isNotBlank() -> detail
                                storageFallback && fallbackMessage.isNotBlank() -> fallbackMessage
                                finalFailovers > 0 -> locStr(R.string.recordings_detail_failover_recovered, finalFailovers)
                                else -> ""
                            }
                            val finalCode = outcome.detailCode
                            // Atomically persist final SMB/SAF paths, capture metadata, and status in one write transaction
                            // so Room NEVER commits COMPLETE/PARTIAL with null SMB/SAF paths.
                            // H03: require confirmed DB commit before publishing any terminal NAS manifest entry.
                            val finalStateCommitted = persistFinalRecordingState(
                                runInTransaction = { txBlock -> db.runInWriteTransaction(txBlock) },
                                persistSmbPath = { dao.updateSmbRelativePath(id, persistSmbPath, persistSmbTargetId) },
                                persistSafUri = { dao.updateSafDocumentUri(id, persistSafUri) },
                                persistCaptureMetadata = { dao.updateCaptureMetadata(id, finalAdMarkers, finalFailovers) },
                                transitionStatus = { dao.transitionWithCode(id, Recording.ACTIVE, status, finalDetail, finalCode) },
                                requireExternalPathPersisted = playable && (!persistSmbPath.isNullOrBlank() || !persistSafUri.isNullOrBlank()),
                            )
                            if (finalStateCommitted && !task.stopped && RecordingScheduler.shouldNotifyRecordingOutcome(status, finalCode)) {
                                runCatching {
                                    RecordingScheduler.notifyRecordingOutcome(
                                        context = applicationContext,
                                        item = effectiveItem,
                                        finalStatus = status,
                                        reason = finalDetail,
                                        detailCode = finalCode,
                                    )
                                }
                            }
                            if (finalStateCommitted && !finalSmbPath.isNullOrBlank() && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                // Never publish split SMB+internal recordings (fallback OR process-restart split) to peer TVs.
                                val splitWithInternalFallback = hasInternalMedia
                                val finalSubdir = SmbRecordingStorage.sanitizeRelativeFilePath(finalSmbPath)?.substringBeforeLast('\\', "")
                                if (playable && !persistSmbPath.isNullOrBlank() && !splitWithInternalFallback && !smbUnreachableAtFinalize) {
                                    val finalRecord = effectiveItem.copy(
                                        smbRelativePath = persistSmbPath,
                                        smbTargetId = persistSmbTargetId,
                                        safDocumentUri = persistSafUri,
                                        status = status,
                                        adMarkersJson = finalAdMarkers,
                                        failoverCount = finalFailovers,
                                    )
                                    if (isTimeoutShutdown.get()) {
                                        val manifestBudget = smbBudget.remainingMs(0L)
                                        if (manifestBudget >= ON_TIMEOUT_SMB_MIN_MANIFEST_BUDGET_MS) {
                                            runBoundedBlocking(manifestBudget) {
                                                runCatching {
                                                    SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                                }
                                            }
                                        }
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            val published = runCatching {
                                                SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                            }.getOrDefault(false)
                                            if (!published) {
                                                delay(1_000L)
                                                runCatching {
                                                    SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                                }
                                            }
                                        }
                                    }
                                } else if (!smbUnreachableAtFinalize) {
                                    if (isTimeoutShutdown.get()) {
                                        val manifestBudget = smbBudget.remainingMs(0L)
                                        if (manifestBudget >= ON_TIMEOUT_SMB_MIN_MANIFEST_BUDGET_MS) {
                                            runBoundedBlocking(manifestBudget) {
                                                runCatching {
                                                    SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = finalSubdir)
                                                }
                                            }
                                        }
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = finalSubdir) }
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        task.finalizationDone.complete(Unit)
                        activeBytes.remove(id)
                        tasks.remove(id)
                        running.remove(id)
                        if (tasks.isEmpty()) {
                            timeoutStopJob?.cancel()
                            timeoutStopJob = null
                            stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
                        } else {
                            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
                        }
                    }
                }
            } finally {
                // Outermost finally: release WakeLock ONLY after all SMB joins, HLS finalization,
                // Room DB persistence, NAS manifest publish, and teardown bookkeeping have finished.
                runCatching { if (wake?.isHeld == true) wake?.release() }
            }
        }
    }

    override fun onTimeout(startId: Int) {
        onTimeout(startId, 0)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        isTimeoutShutdown.set(true)
        maxTimedOutStartId = maxOf(maxTimedOutStartId, startId)
        val msg = locStr(R.string.recordings_detail_android_timeout)
        tasks.values.forEach {
            it.deadline?.cancel()
            it.interruption = msg
            it.stopNetwork()
        }
        val pendingFinalizations = tasks.values.map { it.finalizationDone }
        if (pendingFinalizations.isEmpty()) {
            stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
            return
        }
        timeoutStopJob?.cancel()
        timeoutStopJob = scope.launch {
            try {
                awaitFinalizationsWithinGrace(pendingFinalizations, ON_TIMEOUT_FINALIZE_GRACE_MS)
            } finally {
                timeoutStopJob = null
                stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        val msg = locStr(R.string.recordings_detail_android_interrupted)
        tasks.values.forEach {
            if (it.interruption.isEmpty()) it.interruption = msg
            it.stopNetwork()
        }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val OPEN_LIBRARY = "com.dialbird.app.OPEN_RECORDINGS"
        private const val EXTRA_ADJACENT_START = "dialbird.extra.ADJACENT_START"
        private const val EXTRA_NOTIFICATION_STOP = "notification_stop"
        private const val NOTIFICATION = 2801
        private const val CHANNEL = "dialbird_recordings"
        internal const val ON_TIMEOUT_FINALIZE_GRACE_MS = 3_500L
        internal const val ON_TIMEOUT_SMB_TOTAL_BUDGET_MS = 1_800L
        internal const val ON_TIMEOUT_SMB_JOB_JOIN_CAP_MS = 350L
        internal const val ON_TIMEOUT_SMB_PURGE_CAP_MS = 350L
        internal const val ON_TIMEOUT_SMB_STAT_CAP_MS = 750L
        internal const val ON_TIMEOUT_SMB_MIN_MANIFEST_BUDGET_MS = 200L
        internal const val NORMAL_SMB_JOB_JOIN_TIMEOUT_MS = 5_000L
        internal const val WAKELOCK_SAFETY_MARGIN_MS = 120_000L
        internal const val EXTERNAL_PATH_PERSIST_MAX_ATTEMPTS = 3
        internal const val EXTERNAL_PATH_PERSIST_RETRY_DELAY_MS = 100L
        internal const val EXTERNAL_PATH_PERSIST_TIMEOUT_MS = 3_000L
        internal const val FINAL_STATE_PERSIST_MAX_ATTEMPTS = 3
        internal const val FINAL_STATE_PERSIST_RETRY_DELAY_MS = 50L
        internal const val FAILOVER_MAIN_TRANSFER_TIMEOUT_MS = 2_000L
        internal const val FAILOVER_HANDOFF_TIMEOUT_MS = 5_000L
        internal const val FAILOVER_CAST_RECLAIM_TIMEOUT_MS = 7_000L
        internal const val FAILOVER_RESOLVE_TIMEOUT_MS = 8_000L
        internal const val FAILOVER_POLICY_TIMEOUT_MS = 2_000L

        private val smbFinalizeThreadCounter = AtomicInteger(1)
        private val smbFinalizeExecutor: ExecutorService by lazy {
            ThreadPoolExecutor(
                2,
                4,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(8),
                { runnable ->
                    Thread(runnable, "dialbird-dvr-smb-fin-${smbFinalizeThreadCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
                ThreadPoolExecutor.AbortPolicy(),
            ).apply {
                allowCoreThreadTimeOut(true)
            }
        }

        internal sealed class BoundedOutcome<out T> {
            data class Completed<T>(val value: T) : BoundedOutcome<T>()
            data object TimedOut : BoundedOutcome<Nothing>()
        }

        internal class TimeoutBudget(
            private val isTimeoutShutdown: () -> Boolean,
            private val totalBudgetMs: Long = ON_TIMEOUT_SMB_TOTAL_BUDGET_MS,
            private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        ) {
            private var startedAtMs: Long = -1L

            fun remainingMs(normalTimeoutMs: Long): Long {
                if (!isTimeoutShutdown()) return normalTimeoutMs
                val now = clockMs()
                if (startedAtMs < 0L) startedAtMs = now
                val elapsed = (now - startedAtMs).coerceAtLeast(0L)
                return (totalBudgetMs - elapsed).coerceAtLeast(0L)
            }
        }

        internal fun computeWakeLockTimeoutMs(remainingDurationMs: Long): Long =
            remainingDurationMs.coerceAtLeast(0L) + WAKELOCK_SAFETY_MARGIN_MS

        internal fun tryFinalizeStopOnce(
            stopFinalized: AtomicBoolean,
            onStopForeground: () -> Unit,
            onStopSelf: () -> Unit,
        ): Boolean {
            if (!stopFinalized.compareAndSet(false, true)) return false
            onStopForeground()
            onStopSelf()
            return true
        }

        internal suspend fun <T> runBoundedBlocking(
            timeoutMs: Long,
            executor: ExecutorService = smbFinalizeExecutor,
            block: () -> T,
        ): BoundedOutcome<T> {
            if (timeoutMs <= 0L) return BoundedOutcome.TimedOut
            val future = CompletableFuture<T>()
            try {
                executor.execute {
                    try {
                        future.complete(block())
                    } catch (t: Throwable) {
                        future.completeExceptionally(t)
                    }
                }
            } catch (_: RejectedExecutionException) {
                return BoundedOutcome.TimedOut
            }
            val result = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<BoundedOutcome<T>> { cont ->
                    cont.invokeOnCancellation { future.cancel(true) }
                    future.whenComplete { value, err ->
                        if (cont.isActive) {
                            if (err == null) {
                                cont.resumeWith(Result.success(BoundedOutcome.Completed(value)))
                            } else {
                                val cause = (err as? CompletionException)?.cause ?: err
                                cont.resumeWith(Result.failure(cause))
                            }
                        }
                    }
                }
            }
            if (result == null) {
                future.cancel(true)
                return BoundedOutcome.TimedOut
            }
            return result
        }

        internal suspend fun persistPathWithRetry(
            maxAttempts: Int = EXTERNAL_PATH_PERSIST_MAX_ATTEMPTS,
            retryDelayMs: Long = EXTERNAL_PATH_PERSIST_RETRY_DELAY_MS,
            write: suspend () -> Int,
        ): Boolean {
            val attempts = maxAttempts.coerceAtLeast(1)
            for (attempt in 1..attempts) {
                val rows = try {
                    write()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0
                }
                if (rows > 0) return true
                if (attempt < attempts && retryDelayMs > 0L) {
                    delay(retryDelayMs * attempt)
                }
            }
            return false
        }

        internal fun persistExternalDestinationSync(
            timeoutMs: Long = EXTERNAL_PATH_PERSIST_TIMEOUT_MS,
            maxAttempts: Int = EXTERNAL_PATH_PERSIST_MAX_ATTEMPTS,
            retryDelayMs: Long = EXTERNAL_PATH_PERSIST_RETRY_DELAY_MS,
            write: suspend () -> Int,
        ): Boolean {
            return try {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                        persistPathWithRetry(
                            maxAttempts = maxAttempts,
                            retryDelayMs = retryDelayMs,
                            write = write,
                        )
                    } ?: false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("External destination persistence interrupted").apply { initCause(e) }
            }
        }

        internal suspend fun persistFinalRecordingState(
            maxAttempts: Int = FINAL_STATE_PERSIST_MAX_ATTEMPTS,
            retryDelayMs: Long = FINAL_STATE_PERSIST_RETRY_DELAY_MS,
            runInTransaction: suspend (suspend () -> Unit) -> Unit,
            persistSmbPath: suspend () -> Int,
            persistSafUri: suspend () -> Int,
            persistCaptureMetadata: suspend () -> Int,
            transitionStatus: suspend () -> Int,
            requireExternalPathPersisted: Boolean,
        ): Boolean {
            val attempts = maxAttempts.coerceAtLeast(1)
            for (attempt in 1..attempts) {
                val committed = try {
                    runInTransaction {
                        val smbRows = persistSmbPath()
                        val safRows = persistSafUri()
                        if (requireExternalPathPersisted && (smbRows <= 0 || safRows <= 0)) {
                            throw IllegalStateException("External recording destination path could not be persisted")
                        }
                        val metaRows = persistCaptureMetadata()
                        val statusRows = transitionStatus()
                        if (metaRows <= 0 || statusRows <= 0) {
                            throw IllegalStateException("Final recording status transition affected 0 rows (meta=$metaRows, status=$statusRows)")
                        }
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (committed) return true
                if (attempt < attempts && retryDelayMs > 0L) {
                    delay(retryDelayMs * attempt)
                }
            }
            return false
        }

        internal fun <T> runBoundedFailoverStep(
            parentScope: CoroutineScope,
            dispatcher: CoroutineDispatcher,
            timeoutMs: Long,
            isCancelled: () -> Boolean,
            onJobCreated: (Job) -> Unit = {},
            onJobCleared: (Job) -> Unit = {},
            block: suspend () -> T,
        ): T? {
            if (isCancelled() || !parentScope.isActive) {
                throw CancellationException("Recording failover cancelled")
            }
            val job = parentScope.async(dispatcher) {
                block()
            }
            onJobCreated(job)
            if (isCancelled() || !parentScope.isActive) {
                job.cancel()
                onJobCleared(job)
                throw CancellationException("Recording failover cancelled")
            }
            return try {
                runBlocking {
                    withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                        job.await()
                    }.also { result ->
                        if (result == null && job.isActive) job.cancel()
                    }
                }
            } catch (e: CancellationException) {
                job.cancel()
                throw e
            } catch (e: InterruptedException) {
                job.cancel()
                Thread.currentThread().interrupt()
                throw CancellationException("Recording failover interrupted").apply { initCause(e) }
            } catch (_: Exception) {
                null
            } finally {
                onJobCleared(job)
            }
        }

        internal fun rollbackRecordingQuotaBounded(
            timeoutMs: Long = FAILOVER_MAIN_TRANSFER_TIMEOUT_MS,
            dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            transferOnMain: () -> Boolean,
        ): Boolean {
            return try {
                runBlocking(Dispatchers.Default) {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                            withContext(dispatcher) {
                                transferOnMain()
                            }
                        } ?: false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (_: Exception) {
                false
            }
        }

        internal suspend fun executeWithOrderedWakeLockRelease(
            acquire: () -> Unit,
            runCapture: suspend () -> Unit,
            runFinalization: suspend () -> Unit,
            release: () -> Unit,
        ) {
            acquire()
            try {
                runCapture()
            } finally {
                try {
                    withContext(NonCancellable) {
                        runFinalization()
                    }
                } finally {
                    release()
                }
            }
        }

        internal fun syncSecretRedactionRegistry(
            provider: com.dialbird.app.data.config.SourceSecretProvider,
        ) = StreamUrlResolver.refreshConfiguredSecrets(provider)

        internal suspend fun awaitFinalizationsWithinGrace(
            finalizations: List<CompletableDeferred<Unit>>,
            graceMs: Long = ON_TIMEOUT_FINALIZE_GRACE_MS,
        ): Boolean {
            if (finalizations.isEmpty()) return true
            return withTimeoutOrNull(graceMs.coerceAtLeast(1L)) {
                finalizations.awaitAll()
                true
            } ?: false
        }
        private val running = ConcurrentHashMap.newKeySet<String>()
        private val activeBytes = ConcurrentHashMap<String, Long>()
        @Volatile
        private var activeInstance: RecordingService? = null

        fun isRunning(id: String): Boolean = id in running
        fun hasRunningRecordings(): Boolean = running.isNotEmpty()
        fun activeBytesWritten(id: String): Long = activeBytes[id] ?: 0L

        /**
         * Requests the live in-process [RecordingService] to stop [recordingId] on its main [scope],
         * avoiding background `Context.startService()` calls on API 26+.
         * Returns `true` when an active service instance accepted the stop for a running recording.
         */
        fun requestStop(recordingId: String): Boolean {
            if (recordingId.isBlank()) return false
            val instance = activeInstance ?: return false
            if (!isRunning(recordingId)) return false
            instance.requestStopTask(recordingId)
            return true
        }

        private fun recordingFailure(context: android.content.Context, error: Exception): Pair<String, String> {
            val loc = AppLocaleContext.wrap(context)
            if (error is CaptureError) {
                val msg = error.message ?: loc.getString(R.string.recordings_detail_provider_could_not_supply)
                val code = error.detailCode ?: when {
                    msg.contains("storage is low", true) || msg.contains("storage is unavailable", true) ->
                        RecordingDetailCodes.NO_SPACE
                    msg.contains("protects the stream", true) || msg.contains("Encrypted HLS", true) ->
                        RecordingDetailCodes.PROTECTED_STREAM
                    msg.contains("window was missed", true) -> RecordingDetailCodes.MISSED_WINDOW
                    else -> RecordingDetailCodes.STREAM_ERROR
                }
                return msg to code
            }
            val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
            return when {
                causes.any { it.message?.contains("requires HTTPS to protect credentials", true) == true } ->
                    loc.getString(R.string.recordings_detail_https_blocked) to RecordingDetailCodes.STREAM_ERROR
                causes.any {
                    it is StorageSinkException ||
                        it is java.nio.file.FileSystemException || it is java.io.FileNotFoundException ||
                        (it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC)
                } -> loc.getString(R.string.recordings_detail_write_failed) to RecordingDetailCodes.NO_SPACE
                causes.any { it is javax.net.ssl.SSLException } ->
                    loc.getString(R.string.recordings_detail_ssl_failed) to RecordingDetailCodes.STREAM_ERROR
                else -> loc.getString(R.string.recordings_detail_stream_unrecordable) to RecordingDetailCodes.STREAM_ERROR
            }
        }
    }
}

internal data class RecordingOutcome(
    val playable: Boolean,
    val status: String,
    val detailCode: String,
    val deleteLocal: Boolean,
    val deleteSaf: Boolean,
    val deleteSmb: Boolean,
)

internal fun recordingOutcome(
    playable: Boolean,
    disabled: Boolean = false,
    incomplete: Boolean = false,
    detailCode: String? = null,
    interrupted: Boolean = false,
    stopped: Boolean = false,
    storageFallback: Boolean = false,
    failovers: Int = 0,
    safConfirmedEmpty: Boolean = false,
    smbReachable: Boolean = false,
): RecordingOutcome {
    val status = when {
        !playable && disabled -> Recording.SKIPPED
        !playable -> Recording.FAILED
        interrupted || incomplete -> Recording.PARTIAL
        else -> Recording.COMPLETE
    }
    val code = when {
        !playable && disabled -> RecordingDetailCodes.SOURCE_DISABLED
        !playable && stopped -> RecordingDetailCodes.STOPPED_BY_USER
        interrupted -> RecordingDetailCodes.INTERRUPTED
        !playable -> detailCode ?: RecordingDetailCodes.STREAM_ERROR
        status == Recording.PARTIAL -> detailCode ?: RecordingDetailCodes.PARTIAL
        stopped -> RecordingDetailCodes.STOPPED_BY_USER
        storageFallback -> RecordingDetailCodes.STORAGE_FALLBACK
        failovers > 0 -> RecordingDetailCodes.FAILOVER_RECOVERED
        else -> RecordingDetailCodes.COMPLETED
    }
    return RecordingOutcome(
        playable, status, code,
        deleteLocal = !playable,
        deleteSaf = !playable && safConfirmedEmpty,
        deleteSmb = !playable && smbReachable,
    )
}
