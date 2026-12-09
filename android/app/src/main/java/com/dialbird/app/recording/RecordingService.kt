package com.dialbird.app.recording

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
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
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.recording.LiveCapture
import kotlinx.coroutines.*
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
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
    @Volatile
    private var cachedParentalRestricted: Boolean = true

    private suspend fun externalPolicy() = withContext(Dispatchers.IO) {
        val id = getSharedPreferences("dialbird_prefs", MODE_PRIVATE)
            .getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
        ExternalProfilePolicy.load(DialbirdDatabase.getInstance(this@RecordingService), id, ParentalControls(this@RecordingService))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        scope.launch(Dispatchers.IO) {
            StreamUrlResolver.hydrateStrictHttpsPref(this@RecordingService)
            cachedParentalRestricted = runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)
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
                    .setData(android.net.Uri.parse("dialbird-recording:$id")),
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
        if (tasks.containsKey(id)) return START_REDELIVER_INTENT
        val task = Task()
        tasks[id] = task
        running.add(id)
        scope.launch { runRecording(id, task) }
        return START_REDELIVER_INTENT
    }

    private suspend fun runRecording(id: String, task: Task) {
        val db = DialbirdDatabase.getInstance(this)
        val dao = db.recordingDao()
        var record: Recording? = null
        var claimed = false
        var disabled = false
        var detail = ""
        var detailCode: String? = null
        var incomplete = false
        var storageFallback = false
        var fallbackMessage = ""
        val activeSafUri = AtomicReference<String?>(null)
        val activeSmbPath = AtomicReference<String?>(null)
        val activeSmbTargetId = AtomicReference<String?>(null)
        val clearedSmbPathOnFallback = AtomicReference<String?>(null)
        val clearedSafUriOnFallback = AtomicReference<String?>(null)
        val activeIndexPublishJob = AtomicReference<Job?>(null)
        val fallbackCleanupJob = AtomicReference<Job?>(null)
        val fellBackToInternal = java.util.concurrent.atomic.AtomicBoolean(false)
        val externalBytesAtFallback = java.util.concurrent.atomic.AtomicLong(0L)
        val latestAdMarkersJson = AtomicReference<String?>(null)
        val failoverCountRef = java.util.concurrent.atomic.AtomicInteger(0)
        val activeQuotaRef = AtomicReference<ProviderQuota?>(null)
        var smbConfigSnapshot = com.dialbird.app.data.config.SmbDvrConfig()
        var smbTargetIdSnapshot: String? = null
        var wake: PowerManager.WakeLock? = null
        try {
            withContext(Dispatchers.IO) {
                StreamUrlResolver.hydrateStrictHttpsPref(this@RecordingService)
                cachedParentalRestricted = runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)
            }
            val item = dao.find(id) ?: return
            // Remote household NAS index rows belong to the peer TV that is recording them — never capture locally.
            if (item.sourceId == Recording.NAS_SHARED_SOURCE_ID) return
            // Only this instance can own an id in tasks. ACTIVE here means Android redelivered
            // the original intent after the recording process died.
            if (item.status != Recording.ACTIVE &&
                dao.transitionWithCode(id, Recording.SCHEDULED, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE) == 0) return
            record = item
            activeSafUri.set(item.safDocumentUri)
            activeSmbPath.set(item.smbRelativePath)
            activeSmbTargetId.set(item.smbTargetId)
            task.endMs = item.endMs
            val resumedAfterRestart = item.status == Recording.ACTIVE || RecordingScheduler.isAfterBoot(item)
            val preservePriorAdMarkers = resumedAfterRestart && !item.adMarkersJson.isNullOrBlank()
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
            val startedLate = actualStart - item.startMs > 60_000
            val remaining = item.endMs - actualStart
            if (remaining <= 0) {
                detailCode = RecordingDetailCodes.MISSED_WINDOW
                throw CaptureError(locStr(R.string.recordings_detail_missed_window), RecordingDetailCodes.MISSED_WINDOW)
            }
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:Recording")
            wake.acquire(remaining + 30_000)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
            task.deadline = scope.launch { delay(remaining); task.stopNetwork() }
            withContext(Dispatchers.IO) {
                CustomSeedApplier.recoverPendingIfNeeded(applicationContext)
            }
            val sources = db.playlistSourceDao().getEnabled()
            val source = sources.firstOrNull { it.id == item.sourceId } ?: run {
                disabled = true
                detailCode = RecordingDetailCodes.SOURCE_DISABLED
                throw CaptureError(locStr(R.string.recordings_detail_source_disabled_removed), RecordingDetailCodes.SOURCE_DISABLED)
            }
            val channel = db.channelDao().getById(item.channelId) ?: run {
                detailCode = RecordingDetailCodes.STREAM_ERROR
                throw CaptureError(locStr(R.string.recordings_detail_channel_removed), RecordingDetailCodes.STREAM_ERROR)
            }
            val store = withContext(Dispatchers.IO) {
                val cs = CredentialStore.getInstance(this@RecordingService)
                runCatching {
                    syncSecretRedactionRegistry(
                        allSecrets = cs.allSecrets().values,
                        extraEpgUrls = cs.allExtraEpgUrls().values,
                        smbDvrConfig = cs.getSmbDvrConfig(),
                        jellyfinConfig = cs.getJellyfinConfig(),
                        plexConfig = cs.getPlexConfig(),
                    )
                }
                cs
            }
            val groups = withContext(Dispatchers.IO) { MultiViewBudgetPolicy.groupAccounts(sources, store::getSecrets) }
            val quota = ProviderQuota.forSource(source.id, sources, groups)
            activeQuotaRef.set(quota)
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
            if (!claimed) return
            if (!com.dialbird.app.player.ViewerTransport.awaitHandoff(quota.account)) {
                detailCode = RecordingDetailCodes.STREAM_ERROR
                throw CaptureError(locStr(R.string.err_prev_stream_closing), RecordingDetailCodes.STREAM_ERROR)
            }
            if (task.stopped || System.currentTimeMillis() >= item.endMs) return
            val uaPref = withContext(Dispatchers.IO) {
                getSharedPreferences("dialbird_prefs", MODE_PRIVATE).getString("default_user_agent", null)
                    ?: StreamUrlResolver.DEFAULT_USER_AGENT
            }
            val req = coroutineScope {
                val link = async(Dispatchers.IO) {
                    com.dialbird.app.data.ingest.SyncRequests.run {
                        StreamUrlResolver.resolveLivePlayback(channel, source, store.getSecrets(source.id), uaPref).materialize()
                    }
                }
                task.linkJob = link
                if (task.stopped || task.networkStopped) link.cancel()
                try { link.await() } finally { task.linkJob = null }
            }
            // Build ordered finite failover cursor: primary Xtream mirrors first, then explicit/canonical peers + all their mirrors.
            val failoverQueue = ArrayDeque<LiveCapture.Companion.DvrFailoverTarget>()
            val seenFailoverUrls = HashSet<String>().apply { add(req.url) }
            withContext(Dispatchers.IO) {
                val policy = externalPolicy()
                val channelPrefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
                val enabledById = sources.associateBy { it.id }
                val seenBackupIds = HashSet<String>().apply { add(channel.channelId) }
                val peers = ArrayList<Pair<com.dialbird.app.data.db.ChannelEntity, com.dialbird.app.data.db.PlaylistSourceEntity>>()
                val explicitId = channelPrefsById[channel.channelId]?.backupChannelId?.trim()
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
                    val candidateIds = db.channelDao().getDedupRowsForEnabledSources()
                        .asSequence()
                        .filter {
                            it.channelId !in seenBackupIds &&
                                it.canonicalKey == channel.canonicalKey &&
                                it.sourceId != channel.sourceId
                        }
                        .map { it.channelId }
                        .take(16)
                        .toList()
                    val candidatesById = if (candidateIds.isEmpty()) {
                        emptyMap()
                    } else {
                        db.channelDao().getByIds(candidateIds).associateBy { it.channelId }
                    }
                    val canonicalPeers = candidateIds.mapNotNull { candidatesById[it] }
                        .filter {
                            policy.allowsChannel(it)
                        }
                        .take(2)
                    for (peer in canonicalPeers) {
                        val peerSrc = enabledById[peer.sourceId] ?: continue
                        if (seenBackupIds.add(peer.channelId)) {
                            peers.add(peer to peerSrc)
                        }
                    }
                }
                val primarySecrets = store.getSecrets(source.id)
                failoverQueue.addAll(
                    LiveCapture.buildOrderedDvrFailoverTargets(
                        primaryChannel = channel,
                        primarySource = source,
                        primarySecrets = primarySecrets,
                        peers = peers,
                        secretsForSource = { sid -> store.getSecrets(sid) },
                        primaryDnsIndex = 0,
                    ),
                )
            }
            val backupRequestProvider: () -> com.dialbird.app.data.config.ResolvedPlaybackRequest? = {
                var resolvedBackup: com.dialbird.app.data.config.ResolvedPlaybackRequest? = null
                while (resolvedBackup == null && !task.stopped && !task.networkStopped) {
                    val nextTarget = synchronized(failoverQueue) {
                        if (failoverQueue.isEmpty()) null else failoverQueue.removeFirst()
                    } ?: break
                    val bCh = nextTarget.channel
                    val bSrc = nextTarget.source ?: continue
                    if (!nextTarget.isSamePrimarySource &&
                        !runBlocking(Dispatchers.IO) { externalPolicy().allowsChannel(bCh) }
                    ) {
                        continue
                    }
                    val currentQuota = activeQuotaRef.get() ?: quota
                    var transferredAccount = false
                    if (!nextTarget.isSamePrimarySource) {
                        val bQuota = ProviderQuota.forSource(bSrc.id, sources, groups)
                        if (bQuota.account != currentQuota.account) {
                            val transferJob = scope.async(Dispatchers.Main.immediate) {
                                StreamCapacity.device.transferRecording(task, bQuota)
                            }
                            task.backupJob = transferJob
                            if (task.stopped || task.networkStopped) transferJob.cancel()
                            val transferred = try {
                                runCatching { runBlocking { transferJob.await() } }.getOrDefault(false)
                            } finally {
                                if (task.backupJob === transferJob) task.backupJob = null
                            }
                            if (!transferred || task.stopped || task.networkStopped) {
                                if (transferred) {
                                    runCatching {
                                        runBlocking(Dispatchers.Main.immediate) {
                                            StreamCapacity.device.transferRecording(task, currentQuota)
                                        }
                                    }
                                }
                                continue
                            }
                            val handoffJob = scope.async(Dispatchers.Main.immediate) {
                                com.dialbird.app.player.ViewerTransport.awaitHandoff(bQuota.account)
                            }
                            task.backupJob = handoffJob
                            if (task.stopped || task.networkStopped) handoffJob.cancel()
                            val handedOff = try {
                                runCatching { runBlocking { handoffJob.await() } }.getOrDefault(false)
                            } finally {
                                if (task.backupJob === handoffJob) task.backupJob = null
                            }
                            if (!handedOff) {
                                val rolledBack = runCatching {
                                    runBlocking(Dispatchers.Main.immediate) {
                                        StreamCapacity.device.transferRecording(task, currentQuota)
                                    }
                                }.getOrDefault(false)
                                if (!rolledBack) {
                                    activeQuotaRef.set(bQuota)
                                }
                                continue
                            }
                            com.dialbird.app.player.ViewerTransport.captureClosed(currentQuota.account)
                            transferredAccount = true
                            activeQuotaRef.set(bQuota)
                        }
                    }
                    if (task.stopped || task.networkStopped) {
                        if (transferredAccount) {
                            val rolledBack = runCatching {
                                runBlocking(Dispatchers.Main.immediate) {
                                    StreamCapacity.device.transferRecording(task, currentQuota)
                                }
                            }.getOrDefault(false)
                            if (rolledBack) {
                                activeQuotaRef.set(currentQuota)
                            }
                        }
                        break
                    }
                    val resolveJob = scope.async(Dispatchers.IO) {
                        com.dialbird.app.data.ingest.SyncRequests.run {
                            StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                                bCh,
                                bSrc,
                                store.getSecrets(bSrc.id),
                                uaPref,
                                nextTarget.dnsIndex,
                            ).materialize()
                        }
                    }
                    task.backupJob = resolveJob
                    if (task.stopped || task.networkStopped) resolveJob.cancel()
                    val candidate = try {
                        runCatching { runBlocking { resolveJob.await() } }.getOrNull()
                    } finally {
                        if (task.backupJob === resolveJob) task.backupJob = null
                    }
                    val isUniqueCandidate = candidate != null && synchronized(seenFailoverUrls) {
                        seenFailoverUrls.add(candidate.url)
                    }
                    if (isUniqueCandidate && !task.stopped && !task.networkStopped) {
                        resolvedBackup = candidate
                    } else if (transferredAccount) {
                        val rolledBack = runCatching {
                            runBlocking(Dispatchers.Main.immediate) {
                                StreamCapacity.device.transferRecording(task, currentQuota)
                            }
                        }.getOrDefault(false)
                        if (rolledBack) {
                            activeQuotaRef.set(currentQuota)
                        }
                    }
                }
                resolvedBackup
            }
            val directory = withContext(Dispatchers.IO) { item.newCaptureDirectory(this@RecordingService) }
            val (smbConfig, smbHostAllowed) = withContext(Dispatchers.IO) {
                val cfg = store.getSmbDvrConfig()
                cfg to (cfg.isConfigured && SmbRecordingStorage.isAllowedLanSmbHost(cfg.host))
            }
            smbConfigSnapshot = smbConfig
            smbTargetIdSnapshot = SmbRecordingStorage.computeTargetId(smbConfig)
            val configuredSafTree = RecordingStorage.readSafTreeUri(this@RecordingService)
            val canTrySmb = smbHostAllowed &&
                activeSmbPath.get().isNullOrBlank() &&
                activeSafUri.get().isNullOrBlank()
            val canTrySaf = configuredSafTree != null &&
                activeSafUri.get().isNullOrBlank() &&
                activeSmbPath.get().isNullOrBlank()
            // Storage target cascade: SMB/NAS (LAN-valid & reachable) -> SAF External Folder -> Internal noBackupFilesDir
            val externalOutputFactory: (() -> OutputStream?)? = if (canTrySmb || canTrySaf) {
                {
                    var opened: OutputStream? = null
                    val fileName = RecordingStorage.buildSafFileName(item)
                    if (canTrySmb) {
                        val smbHandle = runCatching {
                            SmbRecordingStorage.openRecordingOutputStream(smbConfig, fileName)
                        }.getOrNull()
                        if (smbHandle != null) {
                            activeSmbPath.set(smbHandle.relativePath)
                            activeSmbTargetId.set(smbTargetIdSnapshot)
                            runCatching {
                                runBlocking {
                                    dao.updateSmbRelativePath(id, smbHandle.relativePath, smbTargetIdSnapshot)
                                }
                            }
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
                        }
                    }
                    if (opened == null && configuredSafTree != null) {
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
                                if (canTrySmb) {
                                    storageFallback = true
                                    fallbackMessage = locStr(R.string.recordings_capture_external_fallback)
                                }
                                activeSafUri.set(docUri.toString())
                                runCatching { runBlocking { dao.updateSafDocumentUri(id, docUri.toString()) } }
                                opened = safStream
                            }
                        }
                    }
                    opened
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

            val capture = LiveCapture(
                dir = directory,
                request = req,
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
                    activeBytes[id] = bytes
                },
                context = this@RecordingService,
                backupRequestProvider = backupRequestProvider,
                onBackupFailover = { count ->
                    failoverCountRef.set(count)
                    runCatching {
                        runBlocking {
                            val markersToKeep = latestAdMarkersJson.get() ?: item.adMarkersJson
                            dao.updateCaptureMetadata(id, markersToKeep, count)
                        }
                    }
                },
                onAdMarkersUpdated = { markers ->
                    val priorMarkers = if (preservePriorAdMarkers) {
                        CommercialSkipMarkers.decode(item.adMarkersJson)
                    } else {
                        emptyList()
                    }
                    val merged = if (priorMarkers.isEmpty()) {
                        markers
                    } else {
                        val priorOffsetMs = (actualStart - item.startMs).coerceAtLeast(0L)
                        val shiftedNew = markers.map { m ->
                            m.copy(startMs = m.startMs + priorOffsetMs, endMs = m.endMs + priorOffsetMs)
                        }
                        val combined = ArrayList<AdBreakMarker>(priorMarkers.size + shiftedNew.size)
                        combined.addAll(priorMarkers)
                        for (nm in shiftedNew) {
                            if (combined.none { kotlin.math.abs(it.startMs - nm.startMs) < 5_000L }) {
                                combined.add(nm)
                            }
                        }
                        combined.sortedBy { it.startMs }
                    }
                    val encoded = CommercialSkipMarkers.encode(merged)
                    latestAdMarkersJson.set(encoded)
                    runCatching {
                        runBlocking {
                            dao.updateCaptureMetadata(id, encoded, failoverCountRef.get())
                        }
                    }
                },
            )
            task.capture = capture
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
            if (claimed) {
                if (task.capture != null) com.dialbird.app.player.ViewerTransport.captureClosed(activeQuotaRef.get()?.account)
                StreamCapacity.device.release(task)
            }
            task.deadline?.cancel()
            withContext(NonCancellable) {
                runCatching { if (wake?.isHeld == true) wake.release() }
                try {
                    activeIndexPublishJob.getAndSet(null)?.let { job ->
                        job.cancel()
                        withTimeoutOrNull(5_000L) { runSuspendCatching { job.join() } }
                    }
                    fallbackCleanupJob.getAndSet(null)?.let { job ->
                        withTimeoutOrNull(5_000L) { runSuspendCatching { job.join() } }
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
                                withContext(Dispatchers.IO) {
                                    if (!smbToPurge.isNullOrBlank()) {
                                        val purgeSub = SmbRecordingStorage.sanitizeRelativeFilePath(smbToPurge)?.substringBeforeLast('\\', "")
                                        runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, smbToPurge) }
                                        runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = purgeSub) }
                                        runSuspendCatching { dao.updateSmbRelativePath(id, null, null) }
                                    }
                                    if (!safToPurge.isNullOrBlank()) {
                                        runCatching { RecordingStorage.deleteSafDocument(this@RecordingService, safToPurge) }
                                        runSuspendCatching { dao.updateSafDocumentUri(id, null) }
                                    }
                                }
                            }
                            finalSmbPath = null
                            finalSmbTargetId = null
                            finalSafUri = null
                        }
                        val effectiveItem = item.copy(
                            safDocumentUri = finalSafUri,
                            smbRelativePath = finalSmbPath,
                            smbTargetId = if (finalSmbPath != null) (finalSmbTargetId ?: smbTargetIdSnapshot) else null,
                        )
                        val writtenBytes = activeBytes[id] ?: 0L
                        var smbUnreachableAtFinalize = false
                        val hasInternalMedia = withContext(Dispatchers.IO) {
                            effectiveItem.finalizeOpenHlsPlaylists(this@RecordingService)
                            effectiveItem.mediaParts(this@RecordingService).any { it.isFile && it.length() > 0L }
                        }
                        val playable = withContext(Dispatchers.IO) {
                            val smbCheck = if (!finalSmbPath.isNullOrBlank() && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                SmbRecordingStorage.recordingSizeResult(smbConfigSnapshot, finalSmbPath)
                            } else {
                                null
                            }
                            smbUnreachableAtFinalize = smbCheck is SmbSizeResult.Unreachable
                            val hasMedia = when (smbCheck) {
                                is SmbSizeResult.Found -> smbCheck.bytes >= RecordingStorage.MIN_VALID_TS_BYTES ||
                                    effectiveItem.copy(smbRelativePath = null, smbTargetId = null).hasSavedMedia(this@RecordingService)
                                is SmbSizeResult.Unreachable -> {
                                    val validExternalEstimate = if (didFallback) extBytesBeforeFallback else writtenBytes
                                    validExternalEstimate >= RecordingStorage.MIN_VALID_TS_BYTES ||
                                        effectiveItem.copy(smbRelativePath = null, smbTargetId = null).hasSavedMedia(this@RecordingService)
                                }
                                is SmbSizeResult.NotFound, null -> effectiveItem.hasSavedMedia(this@RecordingService)
                            }
                            if (!hasMedia) {
                                item.directory(this@RecordingService).deleteRecursively()
                                if (!finalSafUri.isNullOrBlank()) {
                                    val safDel = RecordingStorage.deleteSafDocumentResult(this@RecordingService, finalSafUri)
                                    if (safDel is SafDeleteResult.Deleted || safDel is SafDeleteResult.NotFound) {
                                        dao.updateSafDocumentUri(id, null)
                                    }
                                }
                                // Never wipe smbRelativePath or delete NAS file if the NAS is merely unreachable right now.
                                if (!finalSmbPath.isNullOrBlank() && !smbUnreachableAtFinalize && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                    runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, finalSmbPath) }
                                    dao.updateSmbRelativePath(id, null, null)
                                }
                            }
                            hasMedia
                        }
                        if (task.interruption.isNotEmpty()) {
                            detail = task.interruption
                            detailCode = RecordingDetailCodes.INTERRUPTED
                            incomplete = true
                        }
                        if (!playable && detail.isEmpty()) {
                            detail = locStr(R.string.recordings_detail_no_complete_media)
                            detailCode = detailCode ?: RecordingDetailCodes.STREAM_ERROR
                        }
                        val status = when {
                            !playable && disabled -> Recording.SKIPPED
                            !playable -> Recording.FAILED
                            incomplete -> Recording.PARTIAL
                            else -> Recording.COMPLETE
                        }
                        val finalFailovers = failoverCountRef.get()
                        val finalAdMarkers = latestAdMarkersJson.get() ?: item.adMarkersJson
                        val finalDetail = when {
                            detail.isNotBlank() -> detail
                            storageFallback && fallbackMessage.isNotBlank() -> fallbackMessage
                            finalFailovers > 0 -> locStr(R.string.recordings_detail_failover_recovered, finalFailovers)
                            else -> ""
                        }
                        val finalCode = when {
                            !playable && disabled -> RecordingDetailCodes.SOURCE_DISABLED
                            !playable -> detailCode ?: RecordingDetailCodes.STREAM_ERROR
                            status == Recording.PARTIAL -> detailCode ?: RecordingDetailCodes.PARTIAL
                            task.stopped -> RecordingDetailCodes.STOPPED_BY_USER
                            storageFallback -> RecordingDetailCodes.STORAGE_FALLBACK
                            finalFailovers > 0 -> RecordingDetailCodes.FAILOVER_RECOVERED
                            else -> RecordingDetailCodes.COMPLETED
                        }
                        dao.updateCaptureMetadata(id, finalAdMarkers, finalFailovers)
                        dao.transitionWithCode(id, Recording.ACTIVE, status, finalDetail, finalCode)
                        if (!finalSmbPath.isNullOrBlank() && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                            withContext(Dispatchers.IO) {
                                // Never publish split SMB+internal recordings (fallback OR process-restart split) to peer TVs.
                                val splitWithInternalFallback = hasInternalMedia
                                val finalSubdir = SmbRecordingStorage.sanitizeRelativeFilePath(finalSmbPath)?.substringBeforeLast('\\', "")
                                if (playable && !splitWithInternalFallback) {
                                    val finalRecord = effectiveItem.copy(
                                        status = status,
                                        adMarkersJson = finalAdMarkers,
                                        failoverCount = finalFailovers,
                                    )
                                    val published = runCatching {
                                        SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                    }.getOrDefault(false)
                                    if (!published) {
                                        delay(1_000L)
                                        runCatching {
                                            SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                        }
                                    }
                                } else if (!smbUnreachableAtFinalize) {
                                    runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = finalSubdir) }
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
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelfResult(maxOf(lastStartId, maxTimedOutStartId))
                    } else {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
                    }
                }
            }
        }
    }

    override fun onTimeout(startId: Int) {
        onTimeout(startId, 0)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        maxTimedOutStartId = maxOf(maxTimedOutStartId, startId)
        val msg = locStr(R.string.recordings_detail_android_timeout)
        tasks.values.forEach {
            it.deadline?.cancel()
            it.interruption = msg
            it.stopNetwork()
        }
        val pendingFinalizations = tasks.values.map { it.finalizationDone }
        if (pendingFinalizations.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(maxOf(lastStartId, maxTimedOutStartId))
            return
        }
        timeoutStopJob?.cancel()
        timeoutStopJob = scope.launch {
            try {
                awaitFinalizationsWithinGrace(pendingFinalizations, ON_TIMEOUT_FINALIZE_GRACE_MS)
            } finally {
                timeoutStopJob = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(maxOf(lastStartId, maxTimedOutStartId))
            }
        }
    }

    override fun onDestroy() {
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
        private const val EXTRA_NOTIFICATION_STOP = "notification_stop"
        private const val NOTIFICATION = 2801
        private const val CHANNEL = "dialbird_recordings"
        internal const val ON_TIMEOUT_FINALIZE_GRACE_MS = 3_500L

        internal fun syncSecretRedactionRegistry(
            allSecrets: Collection<com.dialbird.app.data.config.SourceSecrets>,
            extraEpgUrls: Collection<String>,
            smbDvrConfig: com.dialbird.app.data.config.SmbDvrConfig?,
            jellyfinConfig: com.dialbird.app.data.config.JellyfinConfig?,
            plexConfig: com.dialbird.app.data.config.PlexConfig?,
        ) {
            StreamUrlResolver.updateActiveConfiguredSecrets(
                allSecrets = allSecrets,
                extraEpgUrls = extraEpgUrls,
                smbDvrConfig = smbDvrConfig,
                jellyfinConfig = jellyfinConfig,
                plexConfig = plexConfig,
            )
        }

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

        fun isRunning(id: String): Boolean = id in running
        fun hasRunningRecordings(): Boolean = running.isNotEmpty()
        fun activeBytesWritten(id: String): Long = activeBytes[id] ?: 0L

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
