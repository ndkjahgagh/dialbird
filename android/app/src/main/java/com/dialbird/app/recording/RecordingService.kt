package com.dialbird.app.recording

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.MultiViewBudgetPolicy
import kotlinx.coroutines.*
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class RecordingService : Service() {
    private class Task {
        var endMs = Long.MAX_VALUE
        var stopped = false
        var interruption = ""
        var capture: LiveCapture? = null
        var linkJob: Job? = null
        fun stopNetwork() {
            linkJob?.cancel()
            capture?.stop()
        }
        var deadline: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasks = mutableMapOf<String, Task>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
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
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(localized, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(localized.getString(R.string.notif_recording_title, localized.getString(R.string.app_name)))
            .setContentText(localized.getString(R.string.notif_recording_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (tasks.size == 1 && !com.dialbird.app.data.config.ParentalControls(this).rules().enabled) {
            val id = tasks.keys.first()
            val stop = PendingIntent.getService(
                this,
                0,
                RecordingScheduler.service(this, RecordingScheduler.STOP, id)
                    .setData(android.net.Uri.parse("dialbird-recording:$id")),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, localized.getString(R.string.player_stop_recording), stop)
        }
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("id")
        if (intent?.action == RecordingScheduler.STOP) {
            tasks[id]?.let { it.stopped = true; it.stopNetwork() }
            if (tasks.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }
        if (id.isNullOrBlank() || intent?.action != RecordingScheduler.START) {
            if (tasks.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }
        if (tasks.containsKey(id)) return START_REDELIVER_INTENT
        if (tasks.isEmpty()) {
            try {
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } catch (_: RuntimeException) {
                // A scheduled alarm can create this service even when promotion to dataSync is denied.
                val app = applicationContext
                scope.launch {
                    try {
                        RecordingScheduler.finishUnavailable(
                            app,
                            id,
                            RecordingScheduler.androidLimitMessage(app),
                            RecordingDetailCodes.ANDROID_LIMIT,
                        )
                    } finally { stopSelfResult(startId) }
                }
                return START_NOT_STICKY
            }
        }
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
        val latestAdMarkersJson = AtomicReference<String?>(null)
        val failoverCountRef = java.util.concurrent.atomic.AtomicInteger(0)
        var smbConfigSnapshot = com.dialbird.app.data.config.SmbDvrConfig()
        var wake: PowerManager.WakeLock? = null
        try {
            val item = dao.find(id) ?: return
            // Only this instance can own an id in tasks. ACTIVE here means Android redelivered
            // the original intent after the recording process died.
            if (item.status != Recording.ACTIVE &&
                dao.transitionWithCode(id, Recording.SCHEDULED, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE) == 0) return
            record = item
            activeSafUri.set(item.safDocumentUri)
            activeSmbPath.set(item.smbRelativePath)
            task.endMs = item.endMs
            val resumedAfterRestart = item.status == Recording.ACTIVE || RecordingScheduler.isAfterBoot(item)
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
            val store = CredentialStore.getInstance(this)
            val groups = withContext(Dispatchers.IO) { MultiViewBudgetPolicy.groupAccounts(sources, store::getSecrets) }
            val quota = ProviderQuota.forSource(source.id, sources, groups)
            claimed = StreamCapacity.device.record(task, quota)
            // Exact alarms may deliver the next programme while the previous writer is
            // still closing its response at their shared boundary. Never open a second
            // connection until the previous writer has actually returned its lease.
            val closeDeadline = android.os.SystemClock.elapsedRealtime() + 8000L
            while (!claimed && !task.stopped && System.currentTimeMillis() < item.endMs &&
                android.os.SystemClock.elapsedRealtime() < closeDeadline &&
                tasks.values.any { it !== task && it.endMs <= System.currentTimeMillis() }) {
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
            val uaPref = getSharedPreferences("dialbird_prefs", MODE_PRIVATE).getString("default_user_agent", null)
                ?: StreamUrlResolver.DEFAULT_USER_AGENT
            val req = coroutineScope {
                val link = async {
                    com.dialbird.app.data.ingest.SyncRequests.run {
                        StreamUrlResolver.resolveLivePlayback(channel, source, store.getSecrets(source.id), uaPref).materialize()
                    }
                }
                task.linkJob = link
                try { link.await() } finally { task.linkJob = null }
            }
            // Build ordered mid-recording failover queue: explicit backupChannelId first, then cross-source canonical peers.
            val backupQueue = ArrayDeque<Pair<com.dialbird.app.data.db.ChannelEntity, com.dialbird.app.data.db.PlaylistSourceEntity>>()
            withContext(Dispatchers.IO) {
                val parentalRules = com.dialbird.app.data.config.ParentalControls(this@RecordingService).rules()
                val enabledById = sources.associateBy { it.id }
                val seenBackupIds = HashSet<String>().apply { add(channel.channelId) }
                val explicitId = db.channelPrefDao().getById(channel.channelId)?.backupChannelId?.trim()
                if (!explicitId.isNullOrEmpty() && seenBackupIds.add(explicitId)) {
                    val explicitCh = db.channelDao().getById(explicitId)
                    val explicitSrc = explicitCh?.let { enabledById[it.sourceId] }
                    if (explicitCh != null && explicitSrc != null && parentalRules.allows(explicitCh)) {
                        backupQueue.add(explicitCh to explicitSrc)
                    }
                }
                if (channel.canonicalKey.isNotBlank()) {
                    val peers = db.channelDao().getAllEnabledChannels()
                        .filter {
                            it.channelId !in seenBackupIds &&
                                it.canonicalKey == channel.canonicalKey &&
                                it.sourceId != channel.sourceId &&
                                parentalRules.allows(it)
                        }
                        .take(2)
                    for (peer in peers) {
                        val peerSrc = enabledById[peer.sourceId] ?: continue
                        if (seenBackupIds.add(peer.channelId)) {
                            backupQueue.add(peer to peerSrc)
                        }
                    }
                }
            }
            val backupRequestProvider: () -> com.dialbird.app.data.config.ResolvedPlaybackRequest? = {
                var resolvedBackup: com.dialbird.app.data.config.ResolvedPlaybackRequest? = null
                while (backupQueue.isNotEmpty() && resolvedBackup == null) {
                    val (bCh, bSrc) = backupQueue.removeFirst()
                    resolvedBackup = runCatching {
                        runBlocking {
                            com.dialbird.app.data.ingest.SyncRequests.run {
                                StreamUrlResolver.resolveLivePlayback(bCh, bSrc, store.getSecrets(bSrc.id), uaPref).materialize()
                            }
                        }
                    }.getOrNull()
                }
                resolvedBackup
            }
            val directory = withContext(Dispatchers.IO) { item.newCaptureDirectory(this@RecordingService) }
            val smbConfig = withContext(Dispatchers.IO) { store.getSmbDvrConfig() }
            smbConfigSnapshot = smbConfig
            val configuredSafTree = RecordingStorage.readSafTreeUri(this@RecordingService)
            val canTrySmb = smbConfig.isConfigured &&
                SmbRecordingStorage.isAllowedLanSmbHost(smbConfig.host) &&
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
                            runCatching { runBlocking { dao.updateSmbRelativePath(id, smbHandle.relativePath) } }
                            runCatching {
                                SmbSharedDvrIndex.publishRecording(
                                    smbConfig,
                                    item.copy(status = Recording.ACTIVE, smbRelativePath = smbHandle.relativePath),
                                )
                            }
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

            val capture = LiveCapture(
                dir = directory,
                request = req,
                endMs = item.endMs,
                outputStreamFactory = externalOutputFactory,
                onStorageFallback = { reason ->
                    storageFallback = true
                    fallbackMessage = reason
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
                            dao.updateCaptureMetadata(id, latestAdMarkersJson.get(), count)
                        }
                    }
                },
                onAdMarkersUpdated = { markers ->
                    val encoded = CommercialSkipMarkers.encode(markers)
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
        } catch (e: Exception) {
            if (!task.stopped && (record?.endMs ?: 0L) > System.currentTimeMillis()) {
                val (msg, code) = recordingFailure(this@RecordingService, e)
                detail = msg
                detailCode = detailCode ?: code
                incomplete = true
            }
        } finally {
            if (claimed) {
                if (task.capture != null) com.dialbird.app.player.ViewerTransport.captureClosed()
                StreamCapacity.device.release(task)
            }
            task.deadline?.cancel()
            if (wake?.isHeld == true) wake.release()
            withContext(NonCancellable) {
                try {
                    record?.let { item ->
                        val finalSafUri = activeSafUri.get()
                        val finalSmbPath = activeSmbPath.get()
                        val effectiveItem = item.copy(
                            safDocumentUri = finalSafUri,
                            smbRelativePath = finalSmbPath,
                        )
                        val playable = withContext(Dispatchers.IO) {
                            val hasMedia = effectiveItem.hasSavedMedia(this@RecordingService)
                            if (!hasMedia) {
                                item.directory(this@RecordingService).deleteRecursively()
                                if (!finalSafUri.isNullOrBlank()) {
                                    RecordingStorage.deleteSafDocument(this@RecordingService, finalSafUri)
                                    dao.updateSafDocumentUri(id, null)
                                }
                                if (!finalSmbPath.isNullOrBlank()) {
                                    runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, finalSmbPath) }
                                    dao.updateSmbRelativePath(id, null)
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
                        if (!finalSmbPath.isNullOrBlank()) {
                            withContext(Dispatchers.IO) {
                                if (playable) {
                                    runCatching {
                                        SmbSharedDvrIndex.publishRecording(
                                            smbConfigSnapshot,
                                            effectiveItem.copy(
                                                status = status,
                                                adMarkersJson = finalAdMarkers,
                                                failoverCount = finalFailovers,
                                            ),
                                        )
                                    }
                                } else {
                                    runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id) }
                                }
                            }
                        }
                    }
                } finally {
                    activeBytes.remove(id)
                    tasks.remove(id)
                    running.remove(id)
                    if (tasks.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
                    else getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
                }
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val msg = locStr(R.string.recordings_detail_android_timeout)
        tasks.values.forEach { it.interruption = msg; it.stopNetwork() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
        private const val NOTIFICATION = 2801
        private const val CHANNEL = "dialbird_recordings"
        private val running = ConcurrentHashMap.newKeySet<String>()
        private val activeBytes = ConcurrentHashMap<String, Long>()

        fun isRunning(id: String): Boolean = id in running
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
