package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.i18n.DialbirdLocales
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.awt.CheckboxMenuItem
import java.awt.Cursor
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.MenuItem
import java.awt.Point
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/**
 * Single-instance coordinator combining an advisory [FileLock] (`desktop-ui.lock`) with an
 * authenticated `127.0.0.1` loopback wakeup socket (`desktop-ui.wakeup`).
 *
 * When a second Dialbird Desktop process launches for the same [rootDir], it sends `RAISE <nonce>`
 * to the running instance and exits cleanly so the primary window raises & focuses itself.
 */
class DesktopSingleInstanceCoordinator private constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
    private val wakeupFile: File,
    private val serverSocket: ServerSocket,
    private val nonce: String,
    private val onRaiseRequested: () -> Unit,
    private val dispatchOnEdt: Boolean = true,
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val shuttingDown = AtomicBoolean(false)

    fun beginShutdown() { shuttingDown.set(true) }
    private val activeClients: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val clientExecutor = ThreadPoolExecutor(
        4,
        4,
        10L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(4),
        { task -> Thread(task, "dialbird-single-instance-client").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
    private val acceptThread: Thread

    val wakeupPort: Int get() = serverSocket.localPort
    internal val lockDirectory: File get() = wakeupFile.parentFile ?: File(".")
    internal val activeClientCountForTest: Int get() = activeClients.size

    init {
        acceptThread = Thread({
            var consecutiveErrors = 0
            while (!closed.get() && !serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept().also { consecutiveErrors = 0 }
                } catch (_: IOException) {
                    if (closed.get() || serverSocket.isClosed) break
                    consecutiveErrors++
                    val backoffMs = (ACCEPT_RETRY_BASE_MS * consecutiveErrors).coerceAtMost(ACCEPT_RETRY_MAX_MS)
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    continue
                } catch (_: Throwable) {
                    if (closed.get() || serverSocket.isClosed) break
                    continue
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                activeClients.add(client)
                if (closed.get()) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                    break
                }
                try {
                    clientExecutor.execute { handleWakeupClient(client) }
                } catch (_: RejectedExecutionException) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                }
            }
        }, "dialbird-single-instance-wakeup").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleWakeupClient(client: Socket) {
        try {
            client.use { sock ->
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAKEUP_READ_DEADLINE_MS)
                val line = readBoundedLine(sock, maxBytes = 256, deadlineNs = deadlineNs) ?: return@use
                val expected = "RAISE $nonce"
                val matched = MessageDigest.isEqual(
                    line.toByteArray(StandardCharsets.UTF_8),
                    expected.toByteArray(StandardCharsets.UTF_8),
                )
                if (matched && shuttingDown.get()) {
                    sock.getOutputStream().write("SHUTTING_DOWN\n".toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                } else if (matched) {
                    sock.getOutputStream().write("OK\n".toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                    dispatchRaiseRequested()
                }
            }
        } catch (_: Throwable) {
        } finally {
            activeClients.remove(client)
        }
    }

    private fun dispatchRaiseRequested() {
        if (dispatchOnEdt && !GraphicsEnvironment.isHeadless() && !SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { if (!shuttingDown.get()) runCatching { onRaiseRequested() } }
        } else {
            runCatching { onRaiseRequested() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        // Weakly-consistent direct iteration avoids Kotlin Collection.toList()'s size==1 race.
        for (sock in activeClients) {
            activeClients.remove(sock)
            runCatching { sock.close() }
        }
        runCatching { clientExecutor.shutdownNow() }
        runCatching { wakeupFile.delete() }
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    sealed interface AcquireResult {
        data class Acquired(val coordinator: DesktopSingleInstanceCoordinator) : AcquireResult
        data object SignaledExisting : AcquireResult
        data class Failed(val reason: String, val cause: Throwable? = null, val contended: Boolean = false) : AcquireResult
    }

    companion object {
        // Shared with the DVR agent daemon, which probes it to leave guide refreshes to a running GUI (D-22).
        private const val LOCK_FILE_NAME = com.dialbird.app.windows.agent.DesktopUiPresence.LOCK_FILE_NAME
        private const val WAKEUP_FILE_NAME = "desktop-ui.wakeup"
        private const val STARTUP_SIGNAL_RETRY_BUDGET_MS = 1_500L
        private const val SHUTDOWN_SIGNAL_RETRY_BUDGET_MS = 6_500L
        private const val STARTUP_SIGNAL_RETRY_INTERVAL_MS = 60L
        private const val WAKEUP_READ_DEADLINE_MS = 1_000L
        private const val ACCEPT_RETRY_BASE_MS = 50L
        private const val ACCEPT_RETRY_MAX_MS = 200L
        private val secureRandom = SecureRandom()

        private enum class SignalOutcome { RAISED, SHUTTING_DOWN, NO_ANSWER }

        fun acquireOrSignalExistingResult(
            rootDir: File,
            onRaiseRequested: () -> Unit,
            wakeupTimeoutMs: Int = 800,
        ): AcquireResult = acquireOrSignalExistingResultInternal(
            rootDir = rootDir,
            onRaiseRequested = onRaiseRequested,
            wakeupTimeoutMs = wakeupTimeoutMs,
        )

        internal fun acquireOrSignalExistingResultInternal(
            rootDir: File,
            onRaiseRequested: () -> Unit,
            wakeupTimeoutMs: Int = 800,
            isFallbackAttempt: Boolean = false,
            lockAttemptFn: (FileChannel) -> Pair<FileLock?, Throwable?> = ::tryLockWithError,
            fallbackDirProvider: (File) -> File = ::resolveFallbackLockDir,
        ): AcquireResult {
            if (isFallbackAttempt) {
                if (!ensureSafeFallbackLockDirectory(rootDir)) {
                    return AcquireResult.Failed("Unsafe or inaccessible fallback single-instance directory ${rootDir.absolutePath}.")
                }
            } else if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory) {
                return AcquireResult.Failed("Failed to create single-instance directory ${rootDir.absolutePath}.")
            }
            val lockFile = File(rootDir, LOCK_FILE_NAME)
            val wakeupFile = File(rootDir, WAKEUP_FILE_NAME)
            val ch = try {
                FileChannel.open(
                    lockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
            } catch (t: Throwable) {
                if (!isFallbackAttempt && t is IOException) {
                    val fallbackDir = fallbackDirProvider(rootDir)
                    if (!sameCanonicalDir(rootDir, fallbackDir)) {
                        return acquireOrSignalExistingResultInternal(
                            rootDir = fallbackDir,
                            onRaiseRequested = onRaiseRequested,
                            wakeupTimeoutMs = wakeupTimeoutMs,
                            isFallbackAttempt = true,
                            lockAttemptFn = ::tryLockWithError,
                            fallbackDirProvider = fallbackDirProvider,
                        )
                    }
                }
                return AcquireResult.Failed("Failed to open single-instance lock file ${lockFile.absolutePath}.", t)
            }

            var (lock, lastLockError) = lockAttemptFn(ch)
            if (lock == null && lastLockError is IOException && !isFallbackAttempt) {
                // NFS / FUSE / overlayfs home directories may reject flock/fcntl with IOException (ENOLCK/EOPNOTSUPP):
                // fall back to a deterministic local lock directory under $XDG_RUNTIME_DIR or java.io.tmpdir.
                runCatching { ch.close() }
                val fallbackDir = fallbackDirProvider(rootDir)
                if (!sameCanonicalDir(rootDir, fallbackDir)) {
                    return acquireOrSignalExistingResultInternal(
                        rootDir = fallbackDir,
                        onRaiseRequested = onRaiseRequested,
                        wakeupTimeoutMs = wakeupTimeoutMs,
                        isFallbackAttempt = true,
                        lockAttemptFn = ::tryLockWithError,
                        fallbackDirProvider = fallbackDirProvider,
                    )
                }
            }
            if (lock == null) {
                var contended = lastLockError == null
                val startMs = System.currentTimeMillis()
                var deadlineMs = startMs + STARTUP_SIGNAL_RETRY_BUDGET_MS
                var signaled = false
                while (true) {
                    when (probeExistingInstance(wakeupFile, wakeupTimeoutMs)) {
                        SignalOutcome.RAISED -> {
                            signaled = true
                            break
                        }
                        SignalOutcome.SHUTTING_DOWN -> {
                            // Extend retry window past performShutdown() so quick relaunches acquire the lock cleanly.
                            deadlineMs = maxOf(deadlineMs, startMs + SHUTDOWN_SIGNAL_RETRY_BUDGET_MS)
                        }
                        SignalOutcome.NO_ANSWER -> Unit
                    }
                    val attempt = lockAttemptFn(ch)
                    lock = attempt.first
                    if (lock == null && attempt.second == null) contended = true
                    if (attempt.second != null) {
                        lastLockError = attempt.second
                    }
                    if (lock != null) {
                        break
                    }
                    if (System.currentTimeMillis() >= deadlineMs) {
                        break
                    }
                    try {
                        Thread.sleep(STARTUP_SIGNAL_RETRY_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                if (lock == null) {
                    runCatching { ch.close() }
                    if (!signaled) {
                        signaled = signalExistingInstance(wakeupFile, wakeupTimeoutMs)
                    }
                    return if (signaled) {
                        AcquireResult.SignaledExisting
                    } else {
                        AcquireResult.Failed(
                            "Could not acquire single-instance lock ${lockFile.absolutePath} and no running instance answered wakeup.",
                            lastLockError,
                            contended = contended,
                        )
                    }
                }
            }

            val nonceBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
            val nonce = nonceBytes.joinToString("") { "%02x".format(it) }
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val (server, bindError) = bindLoopbackServerWithRetry(loopback)
            if (server == null) {
                runCatching { lock.release() }
                runCatching { ch.close() }
                return AcquireResult.Failed(
                    "Failed to bind single-instance loopback wakeup socket on 127.0.0.1.",
                    bindError,
                )
            }
            writeWakeupFileAtomically(wakeupFile, "${server.localPort}:$nonce")
            return AcquireResult.Acquired(
                DesktopSingleInstanceCoordinator(
                    channel = ch,
                    lock = lock,
                    wakeupFile = wakeupFile,
                    serverSocket = server,
                    nonce = nonce,
                    onRaiseRequested = onRaiseRequested,
                ),
            )
        }

        internal fun createForTest(
            channel: FileChannel,
            lock: FileLock,
            wakeupFile: File,
            serverSocket: ServerSocket,
            nonce: String,
            onRaiseRequested: () -> Unit,
            dispatchOnEdt: Boolean = true,
        ): DesktopSingleInstanceCoordinator = DesktopSingleInstanceCoordinator(
            channel = channel,
            lock = lock,
            wakeupFile = wakeupFile,
            serverSocket = serverSocket,
            nonce = nonce,
            onRaiseRequested = onRaiseRequested,
            dispatchOnEdt = dispatchOnEdt,
        )

        internal fun resolveFallbackLockDir(
            rootDir: File,
            env: Map<String, String> = System.getenv(),
            tmpDir: String = System.getProperty("java.io.tmpdir", "/tmp"),
            userName: String = System.getProperty("user.name", "user"),
        ): File {
            val canonicalRoot = runCatching { rootDir.canonicalPath }.getOrElse { rootDir.absolutePath }
            val hashBytes = MessageDigest.getInstance("SHA-256")
                .digest(canonicalRoot.toByteArray(StandardCharsets.UTF_8))
            val rootHash = hashBytes.take(8).joinToString("") { "%02x".format(it) }
            val xdgRuntime = env["XDG_RUNTIME_DIR"]?.trim()?.takeIf { it.isNotEmpty() }
            val baseDir = if (xdgRuntime != null) {
                File(File(xdgRuntime), "dialbird")
            } else {
                val safeUser = userName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "user" }
                File(File(tmpDir), "dialbird-$safeUser")
            }
            return File(baseDir, "lock-$rootHash")
        }

        private fun sameCanonicalDir(a: File, b: File): Boolean {
            val ca = runCatching { a.canonicalFile }.getOrElse { a.absoluteFile }
            val cb = runCatching { b.canonicalFile }.getOrElse { b.absoluteFile }
            return ca == cb
        }

        private fun tryLockWithError(ch: FileChannel): Pair<FileLock?, Throwable?> = try {
            ch.tryLock() to null
        } catch (_: OverlappingFileLockException) {
            null to null
        } catch (t: Throwable) {
            null to t
        }

        private fun bindLoopbackServerWithRetry(loopback: InetAddress): Pair<ServerSocket?, Throwable?> {
            var lastError: Throwable? = null
            repeat(3) { attempt ->
                try {
                    return ServerSocket(0, 4, loopback) to null
                } catch (t: Throwable) {
                    lastError = t
                }
                if (attempt < 2) {
                    try {
                        Thread.sleep(40L)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null to ie
                    }
                }
            }
            return null to lastError
        }

        internal fun ensureSafeFallbackLockDirectory(lockDir: File): Boolean {
            val baseDir = lockDir.parentFile
            val dirsToValidate = buildList {
                if (baseDir != null && baseDir.name.startsWith("dialbird")) {
                    add(baseDir)
                }
                add(lockDir)
            }
            val ownerOnlyDirPerms = PosixFilePermissions.fromString("rwx------")
            val expectedUser = System.getProperty("user.name")?.trim()?.takeIf { it.isNotEmpty() }
            for (dir in dirsToValidate) {
                val path = dir.toPath()
                val parentPath = path.parent
                if (parentPath != null && !Files.exists(parentPath)) {
                    if (runCatching { Files.createDirectories(parentPath) }.isFailure) return false
                }
                val supportsPosix = runCatching {
                    val probeTarget = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path else parentPath ?: path
                    Files.getFileStore(probeTarget).supportsFileAttributeView(PosixFileAttributeView::class.java)
                }.getOrDefault(false)
                if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                    val created = runCatching {
                        if (supportsPosix) {
                            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(ownerOnlyDirPerms))
                        } else {
                            Files.createDirectory(path)
                        }
                        true
                    }.getOrElse { it is java.nio.file.FileAlreadyExistsException }
                    if (!created) return false
                }
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    return false
                }
                if (supportsPosix) {
                    val ownerOk = runCatching {
                        val actualOwner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
                        if (expectedUser != null) {
                            val expectedPrincipal = path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(expectedUser)
                            if (actualOwner != expectedPrincipal) return@runCatching false
                        }
                        // Enforcing 0700 also verifies kernel-level ownership (non-owners receive EPERM).
                        Files.setPosixFilePermissions(path, ownerOnlyDirPerms)
                        !Files.isSymbolicLink(path) &&
                            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) &&
                            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS) == ownerOnlyDirPerms
                    }.getOrDefault(false)
                    if (!ownerOk) return false
                }
            }
            return true
        }

        internal fun writeWakeupFileAtomically(wakeupFile: File, payload: String) {
            val parent = wakeupFile.parentFile ?: File(".")
            if (!parent.exists()) parent.mkdirs()
            val parentPath = parent.toPath()
            val targetPath = wakeupFile.toPath()
            val payloadBytes = payload.toByteArray(StandardCharsets.UTF_8)
            val supportsPosix = runCatching {
                Files.getFileStore(parentPath).supportsFileAttributeView(PosixFileAttributeView::class.java)
            }.getOrDefault(false)
            var tmpPath: Path? = null
            val moved = runCatching {
                val createdTmp = if (supportsPosix) {
                    val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
                    Files.createTempFile(parentPath, "$WAKEUP_FILE_NAME.", ".tmp", attrs)
                } else {
                    Files.createTempFile(parentPath, "$WAKEUP_FILE_NAME.", ".tmp").also {
                        restrictOwnerOnlyAclBestEffort(it)
                    }
                }
                tmpPath = createdTmp
                Files.newByteChannel(
                    createdTmp,
                    setOf(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING),
                ).use { ch ->
                    val buf = ByteBuffer.wrap(payloadBytes)
                    while (buf.hasRemaining()) ch.write(buf)
                }
                enforceOwnerOnlyPermissions(createdTmp, supportsPosix)
                try {
                    Files.move(
                        createdTmp,
                        targetPath,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(createdTmp, targetPath, StandardCopyOption.REPLACE_EXISTING)
                }
                enforceOwnerOnlyPermissions(targetPath, supportsPosix)
                true
            }.getOrDefault(false)
            if (!moved) {
                tmpPath?.let { runCatching { Files.deleteIfExists(it) } }
                runCatching {
                    Files.deleteIfExists(targetPath)
                    writeOwnerOnlyFile(targetPath, payloadBytes, supportsPosix)
                }
            }
        }

        private fun writeOwnerOnlyFile(path: Path, bytes: ByteArray, supportsPosix: Boolean) {
            if (supportsPosix) {
                val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
                Files.newByteChannel(
                    path,
                    setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    attrs,
                ).use { ch ->
                    val buf = ByteBuffer.wrap(bytes)
                    while (buf.hasRemaining()) ch.write(buf)
                }
                runCatching {
                    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
                }
            } else {
                Files.newByteChannel(
                    path,
                    setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                ).use { ch ->
                    val buf = ByteBuffer.wrap(bytes)
                    while (buf.hasRemaining()) ch.write(buf)
                }
                restrictOwnerOnlyAclBestEffort(path)
            }
        }

        private fun enforceOwnerOnlyPermissions(path: Path, supportsPosix: Boolean) {
            if (supportsPosix) {
                runCatching {
                    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
                }
            } else {
                restrictOwnerOnlyAclBestEffort(path)
            }
        }

        private fun restrictOwnerOnlyAclBestEffort(path: Path) {
            if (!Platform.isWindows()) return
            runCatching {
                val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return
                val owner = aclView.owner ?: return
                val ownerEntry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
                    .build()
                aclView.acl = listOf(ownerEntry)
            }
        }

        internal fun signalExistingInstance(wakeupFile: File, timeoutMs: Int = 800): Boolean =
            probeExistingInstance(wakeupFile, timeoutMs) == SignalOutcome.RAISED

        private fun probeExistingInstance(wakeupFile: File, timeoutMs: Int = 800): SignalOutcome {
            if (!wakeupFile.isFile) return SignalOutcome.NO_ANSWER
            val raw = runCatching { wakeupFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
                ?: return SignalOutcome.NO_ANSWER
            val sep = raw.indexOf(':')
            if (sep <= 0) return SignalOutcome.NO_ANSWER
            val port = raw.substring(0, sep).toIntOrNull() ?: return SignalOutcome.NO_ANSWER
            val nonce = raw.substring(sep + 1).trim()
            if (port !in 1..65535 || nonce.isEmpty()) return SignalOutcome.NO_ANSWER

            return runCatching {
                val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                Socket().use { sock ->
                    sock.soTimeout = timeoutMs
                    sock.connect(InetSocketAddress(loopback, port), timeoutMs)
                    val out = sock.getOutputStream()
                    out.write("RAISE $nonce\n".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    when (sock.getInputStream().bufferedReader(StandardCharsets.UTF_8).readLine()) {
                        "OK" -> SignalOutcome.RAISED
                        "SHUTTING_DOWN" -> SignalOutcome.SHUTTING_DOWN
                        else -> SignalOutcome.NO_ANSWER
                    }
                }
            }.getOrDefault(SignalOutcome.NO_ANSWER)
        }

        private fun readBoundedLine(sock: Socket, maxBytes: Int, deadlineNs: Long): String? {
            val input = sock.getInputStream()
            val out = ByteArrayOutputStream(64)
            while (out.size() < maxBytes) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) return null
                sock.soTimeout = remainingMs.coerceAtMost(WAKEUP_READ_DEADLINE_MS).toInt().coerceAtLeast(1)
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name())
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
            }
            return out.toString(StandardCharsets.UTF_8.name())
        }

        fun raiseAwtWindow(window: Window?) {
            if (window == null) return
            if (!SwingUtilities.isEventDispatchThread()) {
                SwingUtilities.invokeLater { raiseAwtWindow(window) }
                return
            }
            // A pop-out can close as soon as its promotion callback returns. Restore the host in this EDT turn.
            val frame = window as? Frame
            val wasIconified = frame != null && (frame.extendedState and Frame.ICONIFIED) != 0
            window.isVisible = true
            frame?.let { f ->
                if (wasIconified) {
                    f.extendedState = f.extendedState and Frame.ICONIFIED.inv()
                }
            }
            if (Platform.isWindows() && window.isDisplayable) {
                runCatching {
                    val hwnd = WinDef.HWND(Native.getWindowPointer(window))
                    val isIconic = runCatching {
                        Win32RestoreHelper.INSTANCE?.IsIconic(hwnd) ?: false
                    }.getOrDefault(wasIconified)
                    User32.INSTANCE.ShowWindow(
                        hwnd,
                        if (isIconic) WinUser.SW_RESTORE else WinUser.SW_SHOW,
                    )
                    User32.INSTANCE.SetForegroundWindow(hwnd)
                }
            }
            window.toFront()
            window.requestFocus()
        }

        private interface Win32RestoreHelper : com.sun.jna.win32.StdCallLibrary {
            fun IsIconic(hWnd: WinDef.HWND): Boolean

            companion object {
                val INSTANCE: Win32RestoreHelper? by lazy {
                    if (!Platform.isWindows()) null
                    else runCatching { Native.load("user32", Win32RestoreHelper::class.java) }.getOrNull()
                }
            }
        }
    }
}

/**
 * Cross-OS desktop System Tray controller (`dialbird_tray.png`) with graceful fallback
 * for headless, Wayland, or tiling WM environments where [SystemTray.isSupported] is false.
 */
class DesktopTrayManager(
    private val prefs: PreferencesStore? = null,
    private val isTraySupportedProvider: () -> Boolean = {
        runCatching { !GraphicsEnvironment.isHeadless() && SystemTray.isSupported() }.getOrDefault(false)
    },
) {
    enum class CloseBehavior {
        HIDE_TO_TRAY,
        EXIT_APP,
    }

    @Volatile
    var windowRef: Window? = null

    private val trayInstalled = AtomicBoolean(false)

    val isInstalled: Boolean
        get() = trayInstalled.get()

    @Volatile private var trayIcon: TrayIcon? = null
    @Volatile private var openItemRef: MenuItem? = null
    @Volatile private var playPauseItem: MenuItem? = null
    @Volatile private var popOutMvItem: MenuItem? = null
    @Volatile private var dvrStatusItem: MenuItem? = null
    @Volatile private var copySecretItemRef: MenuItem? = null
    @Volatile private var resetPairingItemRef: MenuItem? = null
    @Volatile private var popupRef: PopupMenu? = null

    /** LAN DVR pairing is only served while the DVR module is enabled AND parental/Kids restrictions allow it. */
    @Volatile private var copySecretVisible: Boolean = true
    @Volatile private var canCopyPairingSecretProvider: () -> Boolean = { true }
    @Volatile private var copyPairingSecretActionRef: (() -> Unit)? = null
    @Volatile private var canResetPairingProvider: () -> Boolean = { true }
    @Volatile private var resetPairingActionRef: (() -> Unit)? = null
    @Volatile private var closeToTrayCheckbox: CheckboxMenuItem? = null
    @Volatile private var minimizeToTrayCheckbox: CheckboxMenuItem? = null
    @Volatile private var nativeHdrCheckbox: CheckboxMenuItem? = null
    private class PendingNotification(
        val label: String,
        val action: () -> Unit,
        val postedAtMs: Long,
    ) {
        override fun toString(): String = "• $label"
    }

    @Volatile private var quitItemRef: MenuItem? = null
    private val pendingNotifications = AtomicReference(emptyList<PendingNotification>())

    @Volatile private var currentLanguageTag: String = Locale.getDefault().toLanguageTag()
    @Volatile private var lastPlayerOpen: Boolean = false
    @Volatile private var lastPaused: Boolean = false
    @Volatile private var lastHasMvTiles: Boolean = false
    @Volatile private var hasDvrSummary: Boolean = false
    @Volatile private var lastActiveDvr: Int = 0
    @Volatile private var lastScheduledDvr: Int = 0

    private val preferenceWriter = DesktopPreferenceWriter()
    @Volatile private var closeToTray = prefs?.getBoolean(PREF_CLOSE_TO_TRAY, false) ?: false
    @Volatile private var minimizeToTray = prefs?.getBoolean(PREF_MINIMIZE_TO_TRAY, false) ?: false
    @Volatile private var nativeHdr = Platform.isWindows() && (prefs?.getBoolean(PREF_NATIVE_HDR_SURFACE, false) ?: false)

    fun finishPreferenceWrites() = preferenceWriter.close()

    fun isCloseToTrayEnabled(): Boolean = closeToTray

    fun setCloseToTrayEnabled(enabled: Boolean) {
        closeToTray = enabled
        preferenceWriter.queue(PREF_CLOSE_TO_TRAY) { prefs?.edit { putBoolean(PREF_CLOSE_TO_TRAY, enabled) } }
        if (!isInstalled) return
        SwingUtilities.invokeLater {
            closeToTrayCheckbox?.state = enabled
        }
    }

    fun isMinimizeToTrayEnabled(): Boolean = minimizeToTray

    fun setMinimizeToTrayEnabled(enabled: Boolean) {
        minimizeToTray = enabled
        preferenceWriter.queue(PREF_MINIMIZE_TO_TRAY) { prefs?.edit { putBoolean(PREF_MINIMIZE_TO_TRAY, enabled) } }
        if (!isInstalled) return
        SwingUtilities.invokeLater {
            minimizeToTrayCheckbox?.state = enabled
        }
    }

    fun isNativeHdrSurfaceEnabled(): Boolean = nativeHdr

    fun setNativeHdrSurfaceEnabled(enabled: Boolean) {
        val effective = Platform.isWindows() && enabled
        nativeHdr = effective
        preferenceWriter.queue(PREF_NATIVE_HDR_SURFACE) { prefs?.edit { putBoolean(PREF_NATIVE_HDR_SURFACE, effective) } }
        if (!isInstalled) return
        SwingUtilities.invokeLater {
            nativeHdrCheckbox?.state = effective
        }
    }

    fun resolveCloseBehavior(): CloseBehavior =
        resolveWindowCloseBehavior(
            trayInstalled = isInstalled,
            closeToTrayEnabled = isCloseToTrayEnabled(),
        )

    fun install(
        onOpen: () -> Unit,
        onTogglePause: () -> Unit,
        onPopOutMultiView: () -> Unit,
        onQuit: () -> Unit,
        onToggleNativeHdrSurface: (Boolean) -> Unit = {},
        onCopyPairingSecret: (() -> Unit)? = null,
        initialLanguageTag: String = Locale.getDefault().toLanguageTag(),
        copyPairingSecretVisible: Boolean = true,
        canCopyPairingSecret: () -> Boolean = { true },
        onResetPairing: (() -> Unit)? = null,
        canResetPairing: () -> Boolean = { true },
    ): Boolean {
        copySecretVisible = copyPairingSecretVisible
        canCopyPairingSecretProvider = canCopyPairingSecret
        copyPairingSecretActionRef = onCopyPairingSecret
        canResetPairingProvider = canResetPairing
        resetPairingActionRef = onResetPairing
        if (!isTraySupportedProvider()) {
            trayInstalled.set(false)
            return false
        }
        if (!trayInstalled.compareAndSet(false, true)) {
            return true
        }
        currentLanguageTag = initialLanguageTag
        hasDvrSummary = false
        val strings = DesktopTrayAndDialogStrings.forTray(initialLanguageTag)
        return runCatching {
            val img = loadTrayAwtImage()
            val popup = PopupMenu()
            val openItem = MenuItem(strings.openApp).apply { addActionListener { onOpen() } }
            val pauseItem = MenuItem(strings.pauseOrResume).apply {
                isEnabled = false
                addActionListener { onTogglePause() }
            }
            val popMvItem = MenuItem(strings.popOutMultiView).apply {
                isEnabled = false
                addActionListener { onPopOutMultiView() }
            }
            val dvrStatus = MenuItem(strings.dvrInitialStatus).apply { isEnabled = false }
            val copySecretItem = onCopyPairingSecret?.let { copyAction ->
                MenuItem(strings.copyPairingSecret).apply {
                    addActionListener {
                        if (canExecuteCopyPairingSecret()) {
                            copyAction()
                        }
                    }
                }
            }
            val resetPairingItem = onResetPairing?.let { resetAction ->
                MenuItem(strings.resetPairing).apply {
                    addActionListener {
                        if (canExecuteResetPairing()) {
                            resetAction()
                        }
                    }
                }
            }
            val closeTrayItem = CheckboxMenuItem(strings.closeToTray, isCloseToTrayEnabled()).apply {
                addItemListener { setCloseToTrayEnabled(state) }
            }
            val minimizeTrayItem = CheckboxMenuItem(strings.minimizeToTray, isMinimizeToTrayEnabled()).apply {
                addItemListener { setMinimizeToTrayEnabled(state) }
            }
            val nativeHdrItem = if (Platform.isWindows()) {
                CheckboxMenuItem(strings.nativeHdrSurface, isNativeHdrSurfaceEnabled()).apply {
                    addItemListener {
                        val enabled = state
                        setNativeHdrSurfaceEnabled(enabled)
                        onToggleNativeHdrSurface(enabled)
                    }
                }
            } else {
                null
            }
            val quitItem = MenuItem(strings.quitKeepDvrActive).apply { addActionListener { onQuit() } }

            popup.add(openItem)
            popup.add(pauseItem)
            popup.add(popMvItem)
            popup.addSeparator()
            popup.add(dvrStatus)
            if (copySecretItem != null && canExecuteCopyPairingSecret()) {
                popup.add(copySecretItem)
            }
            if (resetPairingItem != null && canExecuteResetPairing()) {
                popup.add(resetPairingItem)
            }
            popup.add(closeTrayItem)
            popup.add(minimizeTrayItem)
            if (nativeHdrItem != null) {
                popup.add(nativeHdrItem)
            }
            popup.addSeparator()
            popup.add(quitItem)

            val icon = TrayIcon(img, strings.trayDefaultTooltip, popup).apply {
                isImageAutoSize = true
                // AWT cannot distinguish an icon activation from a specific notification.
                addActionListener {
                    val notices = takeNotices(monotonicNowMs())
                    onOpen()
                    if (notices.isNotEmpty()) {
                        val selected = javax.swing.JOptionPane.showInputDialog(
                            windowRef, strings.trayDefaultTooltip, "Dialbird", javax.swing.JOptionPane.PLAIN_MESSAGE,
                            null, notices.toTypedArray(), null,
                        ) as? PendingNotification
                        selected?.action?.invoke()
                    }
                }
            }
            SystemTray.getSystemTray().add(icon)
            openItemRef = openItem
            playPauseItem = pauseItem
            popOutMvItem = popMvItem
            dvrStatusItem = dvrStatus
            copySecretItemRef = copySecretItem
            resetPairingItemRef = resetPairingItem
            popupRef = popup
            closeToTrayCheckbox = closeTrayItem
            minimizeToTrayCheckbox = minimizeTrayItem
            nativeHdrCheckbox = nativeHdrItem
            quitItemRef = quitItem
            trayIcon = icon
            true
        }.getOrElse {
            trayInstalled.set(false)
            false
        }
    }

    /** Activation always opens the window. Tuning requires a separate, explicit selection. */
    fun showNotification(caption: String, text: String, onClick: (() -> Unit)? = null): Boolean {
        val icon = trayIcon ?: return false
        if (!isInstalled) return false
        if (onClick != null) enqueueNotice("$caption · $text", onClick, monotonicNowMs())
        SwingUtilities.invokeLater {
            runCatching { icon.displayMessage(caption, text, TrayIcon.MessageType.INFO) }
        }
        return true
    }

    fun clearPendingNotificationAction() {
        pendingNotifications.set(emptyList())
    }

    private fun enqueueNotice(label: String, action: () -> Unit, nowMs: Long) {
        pendingNotifications.updateAndGet { current ->
            current.filter { nowMs - it.postedAtMs in 0L..NOTIFICATION_CLICK_WINDOW_MS } +
                PendingNotification(label, action, nowMs)
        }
    }

    private fun takeNotices(nowMs: Long) = pendingNotifications.getAndSet(emptyList()).filter {
        nowMs - it.postedAtMs in 0L..NOTIFICATION_CLICK_WINDOW_MS
    }

    internal fun setPendingNotificationActionForTest(action: (() -> Unit)?, timestampMs: Long = monotonicNowMs()) {
        if (action == null) clearPendingNotificationAction() else enqueueNotice("Reminder", action, timestampMs)
    }

    internal fun takePendingNotificationAction(nowMs: Long = monotonicNowMs()): (() -> Unit)? =
        takeNotices(nowMs).singleOrNull()?.action

    fun updateLocale(languageTag: String) {
        currentLanguageTag = languageTag
        if (!isInstalled) return
        SwingUtilities.invokeLater {
            refreshTrayLabelsOnEdt()
        }
    }

    private fun refreshTrayLabelsOnEdt() {
        val strings = DesktopTrayAndDialogStrings.forTray(currentLanguageTag)
        openItemRef?.label = strings.openApp
        playPauseItem?.apply {
            isEnabled = lastPlayerOpen
            label = resolvePlayPauseLabel(strings, lastPlayerOpen, lastPaused)
        }
        popOutMvItem?.apply {
            isEnabled = lastHasMvTiles
            label = strings.popOutMultiView
        }
        val dvrLabel = resolveDvrStatusLabel(strings, hasDvrSummary, lastActiveDvr, lastScheduledDvr)
        dvrStatusItem?.label = dvrLabel
        copySecretItemRef?.label = strings.copyPairingSecret
        resetPairingItemRef?.label = strings.resetPairing
        closeToTrayCheckbox?.label = strings.closeToTray
        minimizeToTrayCheckbox?.label = strings.minimizeToTray
        nativeHdrCheckbox?.label = strings.nativeHdrSurface
        quitItemRef?.label = strings.quitKeepDvrActive
        trayIcon?.toolTip = if (hasDvrSummary) {
            strings.trayDvrTooltipFmt(dvrLabel)
        } else {
            strings.trayDefaultTooltip
        }
    }

    fun updatePlaybackAndMultiViewState(
        isPlayerOpen: Boolean,
        isPaused: Boolean,
        hasMultiViewTiles: Boolean,
    ) {
        lastPlayerOpen = isPlayerOpen
        lastPaused = isPaused
        lastHasMvTiles = hasMultiViewTiles
        if (!isInstalled) return
        SwingUtilities.invokeLater {
            val strings = DesktopTrayAndDialogStrings.forTray(currentLanguageTag)
            playPauseItem?.apply {
                isEnabled = isPlayerOpen
                label = resolvePlayPauseLabel(strings, isPlayerOpen, isPaused)
            }
            popOutMvItem?.isEnabled = hasMultiViewTiles
        }
    }

    internal fun canExecuteCopyPairingSecret(): Boolean =
        copySecretVisible && runCatching { canCopyPairingSecretProvider() }.getOrDefault(false)

    internal fun triggerCopyPairingSecretForTest(): Boolean {
        if (!canExecuteCopyPairingSecret()) return false
        val action = copyPairingSecretActionRef ?: return false
        action()
        return true
    }

    /** Resetting stays offered when the secret cannot be read, but follows the same DVR and parental/Kids gate. */
    internal fun canExecuteResetPairing(): Boolean =
        copySecretVisible && resetPairingActionRef != null &&
            runCatching { canResetPairingProvider() }.getOrDefault(false)

    internal fun triggerResetPairingForTest(): Boolean {
        if (!canExecuteResetPairing()) return false
        val action = resetPairingActionRef ?: return false
        action()
        return true
    }

    /** Whether "Copy LAN DVR Pairing Secret" is offered; follows DVR module AND parental/Kids lock state. */
    val isCopyPairingSecretVisible: Boolean
        get() = canExecuteCopyPairingSecret()

    fun setCopyPairingSecretVisible(visible: Boolean) {
        copySecretVisible = visible
        if (!isInstalled) return
        SwingUtilities.invokeLater { syncCopySecretItemOnEdt() }
    }

    fun refreshCopyPairingSecretVisibility() {
        if (!isInstalled) return
        SwingUtilities.invokeLater { syncCopySecretItemOnEdt() }
    }

    private fun syncCopySecretItemOnEdt() {
        val popup = popupRef ?: return
        copySecretItemRef?.let { syncPairingItemOnEdt(popup, it, canExecuteCopyPairingSecret(), listOf(dvrStatusItem)) }
        resetPairingItemRef?.let {
            syncPairingItemOnEdt(popup, it, canExecuteResetPairing(), listOf(copySecretItemRef, dvrStatusItem))
        }
    }

    /** Shows or hides [item], inserting it below the first of [anchors] that is currently in [popup]. */
    private fun syncPairingItemOnEdt(popup: PopupMenu, item: MenuItem, shouldShow: Boolean, anchors: List<MenuItem?>) {
        fun indexOf(target: MenuItem?): Int? = (0 until popup.itemCount).firstOrNull { popup.getItem(it) === target }
        val present = indexOf(item) != null
        if (shouldShow && !present) {
            val anchor = anchors.firstNotNullOfOrNull { indexOf(it) }
            if (anchor != null) popup.insert(item, anchor + 1) else popup.add(item)
        } else if (!shouldShow && present) {
            popup.remove(item)
        }
    }

    fun updateDvrSummary(activeCount: Int, scheduledCount: Int) {
        hasDvrSummary = true
        lastActiveDvr = activeCount
        lastScheduledDvr = scheduledCount
        if (!isInstalled) return
        SwingUtilities.invokeLater {
            val strings = DesktopTrayAndDialogStrings.forTray(currentLanguageTag)
            val label = resolveDvrStatusLabel(strings, hasSummary = true, activeCount = activeCount, scheduledCount = scheduledCount)
            dvrStatusItem?.label = label
            trayIcon?.toolTip = strings.trayDvrTooltipFmt(label)
        }
    }

    fun uninstall() {
        if (!trayInstalled.compareAndSet(true, false)) {
            return
        }
        trayIcon?.let { icon ->
            runCatching { SystemTray.getSystemTray().remove(icon) }
        }
        trayIcon = null
        clearPendingNotificationAction()
        copyPairingSecretActionRef = null
        resetPairingActionRef = null
        openItemRef = null
        playPauseItem = null
        popOutMvItem = null
        dvrStatusItem = null
        copySecretItemRef = null
        resetPairingItemRef = null
        popupRef = null
        closeToTrayCheckbox = null
        minimizeToTrayCheckbox = null
        nativeHdrCheckbox = null
        quitItemRef = null
        hasDvrSummary = false
        lastPlayerOpen = false
        lastPaused = false
        lastHasMvTiles = false
        lastActiveDvr = 0
        lastScheduledDvr = 0
    }

    companion object {
        const val PREF_CLOSE_TO_TRAY = "desktop_close_to_tray"
        const val PREF_MINIMIZE_TO_TRAY = "desktop_minimize_to_tray"
        const val PREF_NATIVE_HDR_SURFACE = "desktop_native_hdr_surface"
        /** How long after a notification a tray click is treated as a click on that notification. */
        const val NOTIFICATION_CLICK_WINDOW_MS = 15_000L

        internal fun resolvePlayPauseLabel(
            strings: DesktopTrayAndDialogStrings,
            isPlayerOpen: Boolean,
            isPaused: Boolean,
        ): String = when {
            !isPlayerOpen -> strings.pauseOrResume
            isPaused -> strings.resumePlayback
            else -> strings.pausePlayback
        }

        internal fun resolveDvrStatusLabel(
            strings: DesktopTrayAndDialogStrings,
            hasSummary: Boolean,
            activeCount: Int,
            scheduledCount: Int,
        ): String = when {
            !hasSummary -> strings.dvrInitialStatus
            activeCount > 0 -> strings.dvrRecordingFmt(activeCount, scheduledCount)
            else -> strings.dvrScheduledFmt(scheduledCount)
        }

        fun copyTextToClipboard(
            text: String,
            sensitive: Boolean = false,
            isHeadless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
            clipboardWriter: ((String) -> Unit)? = null,
        ): Boolean {
            if (text.isEmpty() || isHeadless()) return false
            if (clipboardWriter != null) {
                return runCatching {
                    clipboardWriter(text)
                    true
                }.getOrDefault(false)
            }
            return DesktopSensitiveClipboard.copy(
                text = text,
                sensitive = sensitive,
                isHeadless = isHeadless,
            )
        }

        fun copySensitiveTextToClipboard(
            text: String,
            ttlMs: Long = DesktopSensitiveClipboard.DEFAULT_SENSITIVE_TTL_MS,
            isHeadless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
        ): Boolean = DesktopSensitiveClipboard.copy(
            text = text,
            sensitive = true,
            ttlMs = ttlMs,
            isHeadless = isHeadless,
        )

        fun resolveWindowCloseBehavior(
            trayInstalled: Boolean,
            closeToTrayEnabled: Boolean,
        ): CloseBehavior = if (trayInstalled && closeToTrayEnabled) {
            CloseBehavior.HIDE_TO_TRAY
        } else {
            CloseBehavior.EXIT_APP
        }

        fun loadTrayAwtImage(): Image = DesktopPlayIcon.image

        fun createFallbackTrayIcon(): BufferedImage = DesktopPlayIcon.render(64)
    }
}

internal data class DesktopTrayAndDialogStrings(
    val trayDefaultTooltip: String,
    val openApp: String,
    val pauseOrResume: String,
    val pausePlayback: String,
    val resumePlayback: String,
    val popOutMultiView: String,
    val dvrInitialStatus: String,
    val dvrRecordingFmt: (Int, Int) -> String,
    val dvrScheduledFmt: (Int) -> String,
    val trayDvrTooltipFmt: (String) -> String,
    val copyPairingSecret: String,
    val resetPairing: String,
    val closeToTray: String,
    val minimizeToTray: String,
    val nativeHdrSurface: String,
    val quitKeepDvrActive: String,
    val selectDvrFolderTitle: String,
) {
    companion object {
        /** AWT PopupMenu is a MenuComponent with no ComponentOrientation setter. Isolate RTL labels at the peer. */
        fun forTray(rawTag: String): DesktopTrayAndDialogStrings {
            val labels = forLanguageTag(rawTag)
            if (!DialbirdLocales.isRtlLocale(DialbirdLocales.resolveLocaleForTag(rawTag))) return labels
            fun rtl(value: String) = "\u200F\u2067$value\u2069\u200F"
            return labels.copy(
                trayDefaultTooltip = rtl(labels.trayDefaultTooltip),
                openApp = rtl(labels.openApp),
                pauseOrResume = rtl(labels.pauseOrResume),
                pausePlayback = rtl(labels.pausePlayback),
                resumePlayback = rtl(labels.resumePlayback),
                popOutMultiView = rtl(labels.popOutMultiView),
                dvrInitialStatus = rtl(labels.dvrInitialStatus),
                dvrRecordingFmt = { active, scheduled -> rtl(labels.dvrRecordingFmt(active, scheduled)) },
                dvrScheduledFmt = { rtl(labels.dvrScheduledFmt(it)) },
                trayDvrTooltipFmt = { rtl(labels.trayDvrTooltipFmt(it)) },
                copyPairingSecret = rtl(labels.copyPairingSecret),
                resetPairing = rtl(labels.resetPairing),
                closeToTray = rtl(labels.closeToTray),
                minimizeToTray = rtl(labels.minimizeToTray),
                nativeHdrSurface = rtl(labels.nativeHdrSurface),
                quitKeepDvrActive = rtl(labels.quitKeepDvrActive),
            )
        }

        fun forLanguageTag(rawTag: String): DesktopTrayAndDialogStrings {
            val norm = DialbirdLocales.normalizeTag(rawTag).lowercase(Locale.ROOT)
            return when {
                norm.startsWith("es") -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird Escritorio",
                    openApp = "Abrir Dialbird",
                    pauseOrResume = "Pausar / Reanudar",
                    pausePlayback = "Pausar reproducción",
                    resumePlayback = "Reanudar reproducción",
                    popOutMultiView = "Desacoplar Multivista",
                    dvrInitialStatus = "DVR: Listo (0 activas · 0 programadas)",
                    dvrRecordingFmt = { a, s -> "DVR: Grabando $a activa(s) · $s programada(s)" },
                    dvrScheduledFmt = { s -> "DVR: $s programada(s)" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "Copiar clave de vinculación DVR LAN",
                    resetPairing = "Restablecer vinculación DVR LAN…",
                    closeToTray = "Cerrar a la bandeja",
                    minimizeToTray = "Minimizar a la bandeja",
                    nativeHdrSurface = "Superficie HDR nativa (Windows GPU-Next)",
                    quitKeepDvrActive = "Salir de la interfaz — Mantener DVR activo",
                    selectDvrFolderTitle = "Seleccionar carpeta de grabaciones DVR de Dialbird",
                )
                norm.startsWith("fr") -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird Bureau",
                    openApp = "Ouvrir Dialbird",
                    pauseOrResume = "Pause / Reprendre",
                    pausePlayback = "Mettre la lecture en pause",
                    resumePlayback = "Reprendre la lecture",
                    popOutMultiView = "Détacher Multi-Vues",
                    dvrInitialStatus = "DVR : Prêt (0 actif · 0 programmé)",
                    dvrRecordingFmt = { a, s -> "DVR : $a enregistrement(s) actif(s) · $s programmé(s)" },
                    dvrScheduledFmt = { s -> "DVR : $s programmé(s)" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "Copier la clé d'appairage DVR LAN",
                    resetPairing = "Réinitialiser l'appairage DVR LAN…",
                    closeToTray = "Fermer dans la barre d'état",
                    minimizeToTray = "Réduire dans la barre d'état",
                    nativeHdrSurface = "Surface HDR native (Windows GPU-Next)",
                    quitKeepDvrActive = "Quitter l'interface — Garder le DVR actif",
                    selectDvrFolderTitle = "Sélectionner le dossier d'enregistrements DVR Dialbird",
                )
                norm.startsWith("pt") -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird Desktop",
                    openApp = "Abrir Dialbird",
                    pauseOrResume = "Pausar / Retomar",
                    pausePlayback = "Pausar reprodução",
                    resumePlayback = "Retomar reprodução",
                    popOutMultiView = "Destacar Multivisualização",
                    dvrInitialStatus = "DVR: Pronto (0 ativa · 0 agendada)",
                    dvrRecordingFmt = { a, s -> "DVR: Gravando $a ativa(s) · $s agendada(s)" },
                    dvrScheduledFmt = { s -> "DVR: $s agendada(s)" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "Copiar chave de pareamento DVR LAN",
                    resetPairing = "Redefinir pareamento DVR LAN…",
                    closeToTray = "Fechar para a bandeja",
                    minimizeToTray = "Minimizar para a bandeja",
                    nativeHdrSurface = "Superfície HDR nativa (Windows GPU-Next)",
                    quitKeepDvrActive = "Sair da interface — Manter DVR ativo",
                    selectDvrFolderTitle = "Selecionar pasta de gravações DVR do Dialbird",
                )
                norm.startsWith("zh") -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird 桌面版",
                    openApp = "打开 Dialbird",
                    pauseOrResume = "暂停 / 继续",
                    pausePlayback = "暂停播放",
                    resumePlayback = "继续播放",
                    popOutMultiView = "弹出多画面",
                    dvrInitialStatus = "DVR：就绪（0 个活动 · 0 个已计划）",
                    dvrRecordingFmt = { a, s -> "DVR：正在录制 $a 个 · 已计划 $s 个" },
                    dvrScheduledFmt = { s -> "DVR：已计划 $s 个" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "复制局域网 DVR 配对密钥",
                    resetPairing = "重置局域网 DVR 配对…",
                    closeToTray = "关闭到托盘",
                    minimizeToTray = "最小化到托盘",
                    nativeHdrSurface = "原生 HDR 渲染表面 (Windows GPU-Next)",
                    quitKeepDvrActive = "退出界面 — 保持 DVR 后台运行",
                    selectDvrFolderTitle = "选择 Dialbird DVR 录制文件夹",
                )
                norm.startsWith("hi") -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird डेस्कटॉप",
                    openApp = "Dialbird खोलें",
                    pauseOrResume = "रोकें / फिर चलाएँ",
                    pausePlayback = "प्लेबैक रोकें",
                    resumePlayback = "प्लेबैक फिर चलाएँ",
                    popOutMultiView = "मल्टी-व्यू पॉप-आउट करें",
                    dvrInitialStatus = "DVR: तैयार (0 सक्रिय · 0 शेड्यूल)",
                    dvrRecordingFmt = { a, s -> "DVR: $a सक्रिय रिकॉर्डिंग · $s शेड्यूल" },
                    dvrScheduledFmt = { s -> "DVR: $s शेड्यूल" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "LAN DVR पेयरिंग सीक्रेट कॉपी करें",
                    resetPairing = "LAN DVR पेयरिंग रीसेट करें…",
                    closeToTray = "ट्रे में बंद करें",
                    minimizeToTray = "ट्रे में छोटा करें",
                    nativeHdrSurface = "नेटिव HDR सरफ़ेस (Windows GPU-Next)",
                    quitKeepDvrActive = "UI बंद करें — DVR सक्रिय रखें",
                    selectDvrFolderTitle = "Dialbird DVR रिकॉर्डिंग फ़ोल्डर चुनें",
                )
                norm.startsWith("ar") -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird لسطح المكتب",
                    openApp = "فتح Dialbird",
                    pauseOrResume = "إيقاف مؤقت / استئناف",
                    pausePlayback = "إيقاف التشغيل مؤقتاً",
                    resumePlayback = "استئناف التشغيل",
                    popOutMultiView = "فصل العرض المتعدد",
                    dvrInitialStatus = "التسجيل: جاهز (0 نشط · 0 مجدول)",
                    dvrRecordingFmt = { a, s -> "التسجيل: $a قيد التسجيل · $s مجدول" },
                    dvrScheduledFmt = { s -> "التسجيل: $s مجدول" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "نسخ رمز إقران مسجل الشبكة المحلية",
                    resetPairing = "إعادة تعيين إقران مسجل الشبكة المحلية…",
                    closeToTray = "الإغلاق إلى شريط النظام",
                    minimizeToTray = "التصغير إلى شريط النظام",
                    nativeHdrSurface = "سطح HDR الأصلي (Windows GPU-Next)",
                    quitKeepDvrActive = "إغلاق الواجهة — إبقاء التسجيل نشطاً",
                    selectDvrFolderTitle = "اختر مجلد تسجيلات Dialbird DVR",
                )
                else -> DesktopTrayAndDialogStrings(
                    trayDefaultTooltip = "Dialbird Desktop",
                    openApp = "Open Dialbird",
                    pauseOrResume = "Pause / Resume",
                    pausePlayback = "Pause Playback",
                    resumePlayback = "Resume Playback",
                    popOutMultiView = "Pop Out Multi-View",
                    dvrInitialStatus = "DVR: Ready (0 active · 0 scheduled)",
                    dvrRecordingFmt = { a, s -> "DVR: Recording $a active · $s scheduled" },
                    dvrScheduledFmt = { s -> "DVR: $s scheduled" },
                    trayDvrTooltipFmt = { lbl -> "Dialbird — $lbl" },
                    copyPairingSecret = "Copy LAN DVR Pairing Secret",
                    resetPairing = "Reset LAN DVR Pairing…",
                    closeToTray = "Close to Tray",
                    minimizeToTray = "Minimize to Tray",
                    nativeHdrSurface = "Native HDR Surface (Windows GPU-Next)",
                    quitKeepDvrActive = "Quit UI — Keep DVR Active",
                    selectDvrFolderTitle = "Select Dialbird DVR Recordings Folder",
                )
            }
        }
    }
}

/**
 * Pure testable state machine + AWT helper for hiding the mouse cursor after ~3 seconds of
 * inactivity during fullscreen playback and restoring it immediately on mouse motion, key press,
 * or exiting fullscreen.
 */
class IdleCursorController(
    val idleTimeoutMs: Long = DEFAULT_IDLE_HIDE_DELAY_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Volatile
    var lastActivityMs: Long = nowMs()
        private set

    @Volatile
    var isFullscreen: Boolean = false
        private set

    @Volatile
    var isPlaybackActive: Boolean = false
        private set

    @Volatile
    var isCursorHidden: Boolean = false
        private set

    fun onUserActivity(timestampMs: Long = nowMs()): Boolean {
        lastActivityMs = timestampMs
        val wasHidden = isCursorHidden
        isCursorHidden = false
        return wasHidden
    }

    fun updatePlaybackContext(
        fullscreen: Boolean,
        playbackActive: Boolean,
        timestampMs: Long = nowMs(),
    ): Boolean {
        val enteredFullscreen = fullscreen && !isFullscreen
        isFullscreen = fullscreen
        isPlaybackActive = playbackActive
        if (!fullscreen || !playbackActive) {
            isCursorHidden = false
            return false
        }
        if (enteredFullscreen) {
            lastActivityMs = timestampMs
            isCursorHidden = false
        }
        return evaluate(timestampMs)
    }

    fun evaluate(timestampMs: Long = nowMs()): Boolean {
        if (!isFullscreen || !isPlaybackActive) {
            isCursorHidden = false
            return false
        }
        val shouldHide = (timestampMs - lastActivityMs) >= idleTimeoutMs
        isCursorHidden = shouldHide
        return shouldHide
    }

    fun remainingUntilHideMs(timestampMs: Long = nowMs()): Long {
        if (!isFullscreen || !isPlaybackActive) return idleTimeoutMs
        return (idleTimeoutMs - (timestampMs - lastActivityMs)).coerceAtLeast(0L)
    }

    companion object {
        const val DEFAULT_IDLE_HIDE_DELAY_MS = 3_000L

        fun createTransparentBlankCursor(): Cursor? {
            if (GraphicsEnvironment.isHeadless()) return null
            return runCatching {
                val blankImg = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
                Toolkit.getDefaultToolkit().createCustomCursor(
                    blankImg,
                    Point(0, 0),
                    "dialbird-blank-cursor",
                )
            }.getOrNull()
        }
    }
}

/** Per-window cursor override. Child Skia layers and heavyweight canvases can own their own cursors. */
internal class DesktopCursorOverride(private val blank: Cursor) {
    private val saved = java.util.IdentityHashMap<java.awt.Component, Cursor?>()

    fun hide(component: java.awt.Component) {
        if (!saved.containsKey(component)) {
            saved[component] = if (component.isCursorSet) component.cursor else null
        }
        component.cursor = blank
        if (component is java.awt.Container) {
            component.components.forEach(::hide)
        }
    }

    fun restore() {
        saved.forEach { (component, previous) ->
            if (component.isCursorSet && component.cursor === blank) component.cursor = previous
        }
        saved.clear()
    }
}
