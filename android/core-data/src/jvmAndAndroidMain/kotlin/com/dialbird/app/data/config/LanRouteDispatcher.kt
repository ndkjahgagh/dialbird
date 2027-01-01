package com.dialbird.app.data.config

import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Socket
import java.time.ZoneId
import java.util.Base64

/**
 * Route dispatcher for [LanOnboardingServer] enforcing a uniform security pipeline:
 * 1. Route existence & mode isolation check (clone-export vs onboarding)
 * 2. Centralized PIN verification BEFORE reading any HTTP request body
 * 3. Route-specific body byte caps (8 KiB / 64 KiB / 2 MiB)
 * 4. NonCancellable persistence and safe exception redaction (allowlisting only
 *    [IllegalArgumentException] / [IllegalStateException] messages).
 */
internal class LanRouteDispatcher(
    private val json: Json,
    private val onAddSource: suspend (PlaylistSourceEntity, SourceSecrets) -> String,
    private val onImportBackupJson: suspend (String) -> String,
    private val onExportBackupJson: (suspend (Boolean) -> String)?,
    private val onImportBackupJsonWithPassphrase: (suspend (String, String?) -> String)?,
    private val zoneIdProvider: () -> ZoneId,
    private val onConfigureJellyfin: (suspend (serverUrl: String, username: String, password: String) -> String)?,
    private val onConfigureSmb: (suspend (WebSmbSubmission) -> String)?,
    private val editorHandler: LanPlaylistEditorHandler?,
    private val resolveEditorHtml: () -> String?,
    private val buildSetupHtml: (String) -> String,
    private val verifyPin: (peerKey: String, suppliedPin: String, lang: String) -> PinCheckResult,
    private val onSessionBurned: () -> Unit,
    private val validateFieldLengths: (WebSourceSubmission, String) -> String?,
) {
    data class SessionSnapshot(
        val cloneExportMode: Boolean,
        val cloneIncludeCredentials: Boolean,
        val phone: LanPhoneAccess? = null,
        val onCloneTransferComplete: () -> Unit = {},
    )

    suspend fun dispatch(
        socket: Socket,
        input: BufferedInputStream,
        out: OutputStream,
        head: LanHttpFrameParser.ParsedHttpHead,
        peerKey: String,
        lang: String,
        deadlineNanos: Long,
        session: SessionSnapshot,
    ) {
        val strings = LanOnboardingI18n.stringsFor(lang)
        val esc = LanHttpFrameParser::jsonEscape

        // Strict mode isolation: while clone sharing is active, reject all onboarding/restore routes.
        if (session.cloneExportMode && !(head.method == "POST" && head.path == "/api/clone-export")) {
            LanHttpFrameParser.writeResponse(out, 403, "application/json", """{"ok":false,"error":${esc(strings.errRouteDisabledClone)}}""")
            return
        }

        fun checkPinOrWriteError(): Boolean {
            val pinCheck = verifyPin(peerKey, head.headers["x-setup-pin"].orEmpty(), lang)
            if (pinCheck.ok) return true
            LanHttpFrameParser.writeResponse(
                out,
                pinCheck.httpStatus,
                "application/json",
                """{"ok":false,"errorCode":${esc(pinCheck.errorCode)},"error":${esc(pinCheck.message)}}""",
            )
            if (pinCheck.shouldStopSession) {
                onSessionBurned()
            }
            return false
        }

        fun readBoundedBodyOrWriteError(maxBytes: Int): String? {
            return when (val bodyRes = LanHttpFrameParser.readHttpBody(
                socket = socket,
                input = input,
                head = head,
                maxBodyBytes = maxBytes,
                deadlineNanos = deadlineNanos,
                payloadTooLargeMessage = strings.errPayloadTooLarge,
            )) {
                is LanHttpFrameParser.BodyReadResult.Ok -> bodyRes.body
                is LanHttpFrameParser.BodyReadResult.Error -> {
                    LanHttpFrameParser.writeResponse(
                        out,
                        bodyRes.httpStatus,
                        "application/json",
                        """{"ok":false,"error":${esc(bodyRes.message)}}""",
                    )
                    null
                }
            }
        }

        // A phone session has an exclusive route table. Never fall through to setup or the editor.
        session.phone?.let { phone ->
            phone.dispatch(head, peerKey, out, ::checkPinOrWriteError) { readBoundedBodyOrWriteError(2_048) }
            return
        }

        when {
            head.method == "GET" && head.path == "/" -> {
                LanHttpFrameParser.writeResponse(out, 200, "text/html; charset=utf-8", buildSetupHtml(lang))
            }
            head.method == "GET" && head.path == "/editor" -> {
                val editorHtml = resolveEditorHtml()
                if (editorHtml == null) {
                    LanHttpFrameParser.writeResponse(out, 404, "text/plain; charset=utf-8", strings.errNotFound)
                } else {
                    LanHttpFrameParser.writeResponse(
                        out,
                        200,
                        "text/html; charset=utf-8",
                        LanOnboardingI18n.localizeEditorHtml(editorHtml, lang),
                    )
                }
            }
            head.method == "POST" && head.path == "/api/source" -> {
                if (!checkPinOrWriteError()) return
                val body = readBoundedBodyOrWriteError(SOURCE_MAX_BODY_BYTES) ?: return
                val sub = runCatching { json.decodeFromString<WebSourceSubmission>(body) }.getOrNull()
                if (sub == null) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errMalformedJson)}}""")
                    return
                }
                val lengthError = validateFieldLengths(sub, lang)
                if (lengthError != null) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(lengthError)}}""")
                    return
                }
                val (entity, secrets) = when (val built = LanOnboardingServer.buildSourceFromSubmission(sub, lang, zoneIdProvider())) {
                    is SourceSubmissionBuild.Rejected -> {
                        LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(built.error)}}""")
                        return
                    }
                    is SourceSubmissionBuild.Ok -> built.entity to built.secrets
                }
                val msg = try {
                    withContext(NonCancellable) { onAddSource(entity, secrets) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (bad: IllegalArgumentException) {
                    val safeErr = bad.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(safeErr)}}""")
                    return
                } catch (badState: IllegalStateException) {
                    val safeErr = badState.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(safeErr)}}""")
                    return
                } catch (_: Exception) {
                    LanHttpFrameParser.writeResponse(out, 503, "application/json", """{"ok":false,"error":${esc(strings.errSaveFailed)}}""")
                    return
                }
                LanHttpFrameParser.writeResponse(out, 200, "application/json", """{"ok":true,"message":${esc(msg)}}""")
            }
            head.method == "POST" && head.path == "/api/jellyfin" -> {
                val handler = onConfigureJellyfin
                if (handler == null) {
                    LanHttpFrameParser.writeResponse(out, 404, "application/json", """{"ok":false,"error":${esc(strings.errNotFound)}}""")
                    return
                }
                if (!checkPinOrWriteError()) return
                val body = readBoundedBodyOrWriteError(SMALL_CONFIG_MAX_BODY_BYTES) ?: return
                val sub = runCatching { json.decodeFromString<WebJellyfinSubmission>(body) }.getOrNull()
                if (sub == null) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errMalformedJson)}}""")
                    return
                }
                val cleanUrl = sub.serverUrl.trim().trimEnd('/')
                val cleanUser = sub.username.trim()
                if (cleanUrl.length > MAX_URL_LENGTH || cleanUser.length > MAX_NAME_LENGTH || sub.password.length > MAX_HEADER_LENGTH) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errFieldTooLong)}}""")
                    return
                }
                // Align with localized UI label ("optional URL"): allow blank URL (reusing existing/auto-discovered URL),
                // and strictly validate whenever a URL is supplied.
                if (cleanUrl.isNotEmpty()) {
                    if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(cleanUrl)) {
                        LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errUnsafeUrl)}}""")
                        return
                    }
                    if (StreamUrlResolver.isStrictHttpsCredentialsEnabled() && !cleanUrl.startsWith("https://", ignoreCase = true)) {
                        LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errHttpsRequired)}}""")
                        return
                    }
                }
                if (cleanUser.isEmpty()) {
                    LanHttpFrameParser.writeResponse(
                        out,
                        400,
                        "application/json",
                        """{"ok":false,"error":${esc(LanOnboardingI18n.jellyfinStringsFor(lang).userRequiredError)}}""",
                    )
                    return
                }
                try {
                    val resMsg = withContext(NonCancellable) { handler.invoke(cleanUrl, cleanUser, sub.password) }
                    LanHttpFrameParser.writeResponse(out, 200, "application/json", """{"ok":true,"message":${esc(resMsg.ifBlank { strings.jsDone })}}""")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (bad: IllegalArgumentException) {
                    val safeErr = bad.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(safeErr)}}""")
                } catch (badState: IllegalStateException) {
                    val safeErr = badState.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(safeErr)}}""")
                } catch (_: Exception) {
                    LanHttpFrameParser.writeResponse(out, 503, "application/json", """{"ok":false,"error":${esc(strings.errSaveFailed)}}""")
                }
            }
            head.method == "POST" && head.path == "/api/restore" -> {
                if (!checkPinOrWriteError()) return
                val body = readBoundedBodyOrWriteError(MAX_BODY_BYTES) ?: return
                val rawPassB64 = head.headers["x-backup-passphrase-b64"]?.trim()
                val passphrase = if (!rawPassB64.isNullOrEmpty()) {
                    val decoded = runCatching { String(Base64.getDecoder().decode(rawPassB64), Charsets.UTF_8) }.getOrNull()
                    if (decoded == null) {
                        val errMsg = "${strings.errRestoreFailedPrefix}${strings.errBackupPassInvalid}"
                        LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(errMsg)}}""")
                        return
                    }
                    decoded.takeIf { it.isNotEmpty() }
                } else {
                    head.headers["x-backup-passphrase"]?.takeIf { it.isNotEmpty() }
                }
                val result = runCatching {
                    withContext(NonCancellable) {
                        onImportBackupJsonWithPassphrase?.invoke(body, passphrase) ?: onImportBackupJson(body)
                    }
                }
                result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                if (result.isSuccess) {
                    LanHttpFrameParser.writeResponse(out, 200, "application/json", """{"ok":true,"message":${esc(result.getOrDefault(strings.jsRestored))}}""")
                } else {
                    val err = result.exceptionOrNull()
                    val chain = generateSequence(err) { it.cause }
                    val detail = when {
                        chain.any { it is EncryptedBackupPassphraseRequiredException } -> strings.errBackupPassRequired
                        chain.any { it is InvalidBackupPassphraseException } -> strings.errBackupPassInvalid
                        err is IllegalArgumentException && !err.message.isNullOrBlank() -> err.message!!.trim().take(180)
                        else -> strings.errInvalidBackup
                    }
                    val errMsg = "${strings.errRestoreFailedPrefix}$detail"
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(errMsg)}}""")
                }
            }
            head.method == "POST" && head.path == "/api/clone-export" -> {
                val exporter = onExportBackupJson
                if (!session.cloneExportMode || exporter == null) {
                    LanHttpFrameParser.writeResponse(out, 403, "application/json", """{"ok":false,"error":${esc(strings.errCloneNotActive)}}""")
                    return
                }
                if (!checkPinOrWriteError()) return
                // Bound optional request body ("{}") tightly so clone-export cannot be used for body amplification.
                readBoundedBodyOrWriteError(SMALL_CONFIG_MAX_BODY_BYTES) ?: return
                val exported = runCatching { exporter.invoke(session.cloneIncludeCredentials) }
                exported.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                if (exported.isSuccess) {
                    val backupStr = exported.getOrThrow()
                    kotlinx.coroutines.coroutineScope {
                        // SO_TIMEOUT only bounds reads. Close the socket if the receiving TV stops reading.
                        val watchdog = launch(kotlinx.coroutines.Dispatchers.IO) {
                            kotlinx.coroutines.delay(30_000L)
                            runCatching { socket.close() }
                        }
                        try {
                            LanHttpFrameParser.writeResponse(out, 200, "application/json", """{"ok":true,"backupJson":${esc(backupStr)}}""")
                        } finally {
                            watchdog.cancel()
                            session.onCloneTransferComplete()
                        }
                    }
                } else {
                    LanHttpFrameParser.writeResponse(out, 500, "application/json", """{"ok":false,"error":${esc(strings.errCloneExportFailed)}}""")
                }
            }
            head.method == "POST" && head.path == "/api/smb" -> {
                val handler = onConfigureSmb
                if (handler == null) {
                    LanHttpFrameParser.writeResponse(out, 404, "application/json", """{"ok":false,"error":${esc(strings.errNotFound)}}""")
                    return
                }
                if (!checkPinOrWriteError()) return
                val body = readBoundedBodyOrWriteError(SMALL_CONFIG_MAX_BODY_BYTES) ?: return
                val sub = runCatching { json.decodeFromString<WebSmbSubmission>(body) }.getOrNull()
                if (sub == null) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errMalformedJson)}}""")
                    return
                }
                val cleanHost = sub.host.trim()
                val cleanShareRaw = sub.share.trim()
                if (sub.enabled && (cleanHost.isEmpty() || cleanShareRaw.isEmpty())) {
                    val smb = LanOnboardingI18n.smbStringsFor(lang)
                    val missing = if (cleanHost.isEmpty()) smb.hostLabel else smb.shareLabel
                    val error = "${strings.errSaveFailed} ($missing)"
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(error)}}""")
                    return
                }
                if (cleanHost.length > MAX_NAME_LENGTH || cleanShareRaw.length > MAX_NAME_LENGTH ||
                    sub.subdir.length > MAX_NAME_LENGTH || sub.username.length > MAX_NAME_LENGTH ||
                    sub.password.length > MAX_HEADER_LENGTH || sub.domain.length > MAX_NAME_LENGTH
                ) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errFieldTooLong)}}""")
                    return
                }
                if (cleanHost.isNotEmpty() && !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errUnsafeUrl)}}""")
                    return
                }
                val cleanShare = if (cleanShareRaw.isEmpty()) "" else {
                    SmbRecordingStorage.sanitizeShareName(cleanShareRaw) ?: run {
                        LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errMalformedJson)}}""")
                        return
                    }
                }
                val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(sub.subdir) ?: run {
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(strings.errMalformedJson)}}""")
                    return
                }
                val sanitized = sub.copy(
                    host = cleanHost,
                    share = cleanShare,
                    subdir = cleanSubdir,
                    username = sub.username.trim(),
                    domain = sub.domain.trim(),
                )
                try {
                    val resMsg = withContext(NonCancellable) { handler.invoke(sanitized) }
                    LanHttpFrameParser.writeResponse(out, 200, "application/json", """{"ok":true,"message":${esc(resMsg.ifBlank { strings.jsDone })}}""")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (bad: IllegalArgumentException) {
                    val safeErr = bad.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(safeErr)}}""")
                } catch (badState: IllegalStateException) {
                    val safeErr = badState.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                    LanHttpFrameParser.writeResponse(out, 400, "application/json", """{"ok":false,"error":${esc(safeErr)}}""")
                } catch (_: Exception) {
                    LanHttpFrameParser.writeResponse(out, 503, "application/json", """{"ok":false,"error":${esc(strings.errSaveFailed)}}""")
                }
            }
            head.path == "/api/editor/catalog" || head.path.startsWith("/api/editor/") -> {
                val handler = editorHandler
                if (handler == null) {
                    LanHttpFrameParser.writeResponse(out, 404, "application/json", """{"ok":false,"error":${esc(strings.errNotFound)}}""")
                    return
                }
                val routeCap: Int = when {
                    head.method == "GET" && head.path == "/api/editor/catalog" -> 0
                    head.method == "POST" && head.path == "/api/editor/channels" -> MAX_BODY_BYTES
                    head.method == "POST" && head.path == "/api/editor/groups" -> MAX_BODY_BYTES
                    head.method == "POST" && head.path == "/api/editor/epg" -> SOURCE_MAX_BODY_BYTES
                    head.method == "POST" && head.path == "/api/editor/probe" -> SOURCE_MAX_BODY_BYTES
                    head.method == "POST" && head.path == "/api/editor/probe/cancel" -> SMALL_CONFIG_MAX_BODY_BYTES
                    else -> {
                        LanHttpFrameParser.writeResponse(out, 404, "application/json", """{"ok":false,"error":${esc(strings.errNotFound)}}""")
                        return
                    }
                }
                if (!checkPinOrWriteError()) return
                val body = if (head.method == "POST") {
                    readBoundedBodyOrWriteError(routeCap) ?: return
                } else {
                    ""
                }
                if (head.method == "GET" && head.path == "/api/editor/catalog") {
                    // P52: Stream EditorCatalogPayload directly through Json.encodeToStream + optional gzip.
                    val (status, payload, errBody) = handler.loadCatalogForStreaming()
                    if (payload == null) {
                        LanHttpFrameParser.writeResponse(out, status, "application/json", errBody)
                    } else {
                        val acceptGzip = head.headers["accept-encoding"]?.contains("gzip", ignoreCase = true) == true
                        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
                        LanHttpFrameParser.writeChunkedJsonResponse(out, status, gzip = acceptGzip) { stream ->
                            handler.catalogJson.encodeToStream(
                                EditorCatalogPayload.serializer(),
                                payload,
                                stream,
                            )
                        }
                    }
                    return
                }
                val (status, jsonBody) = when {
                    head.method == "POST" && head.path == "/api/editor/channels" ->
                        withContext(NonCancellable) { handler.handlePatchChannels(body) }
                    head.method == "POST" && head.path == "/api/editor/groups" ->
                        withContext(NonCancellable) { handler.handlePatchGroups(body) }
                    head.method == "POST" && head.path == "/api/editor/epg" ->
                        withContext(NonCancellable) { handler.handleEpgAction(body) }
                    head.method == "POST" && head.path == "/api/editor/probe" ->
                        handler.handleProbe(body)
                    head.method == "POST" && head.path == "/api/editor/probe/cancel" ->
                        handler.handleCancelProbe()
                    else -> 404 to """{"ok":false,"error":${esc(strings.errNotFound)}}"""
                }
                LanHttpFrameParser.writeResponse(out, status, "application/json", jsonBody)
            }
            else -> {
                LanHttpFrameParser.writeResponse(out, 404, "text/plain; charset=utf-8", strings.errNotFound)
            }
        }
    }

    companion object {
        const val MAX_BODY_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES
        const val SOURCE_MAX_BODY_BYTES = 64 * 1024
        const val SMALL_CONFIG_MAX_BODY_BYTES = 8 * 1024
        const val MAX_URL_LENGTH = 2048
        const val MAX_NAME_LENGTH = 120
        const val MAX_HEADER_LENGTH = 512
    }
}
