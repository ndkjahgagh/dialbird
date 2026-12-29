package com.dialbird.app.windows.desktop.player

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** A growing file must retain its identity as well as its path across a demuxer reopen. */
internal data class LocalRecordingSnapshot(val identity: Any, val bytes: Long) {
    fun continues(previous: LocalRecordingSnapshot): Boolean =
        identity == previous.identity && bytes >= previous.bytes
}

/**
 * Windows JDK 17 returns a null BasicFileAttributes.fileKey(). Obtain both the file ID and
 * logical length from one handle. While mpv opens the path, allow recording writes but deny
 * replacement. Release the handle when the demuxer reports ready, error or cancellation.
 */
internal class LocalRecordingLease private constructor(
    val snapshot: LocalRecordingSnapshot,
    private var handle: WinNT.HANDLE?,
) : Closeable {
    @Synchronized
    override fun close() {
        val current = handle ?: return
        handle = null
        Kernel32.INSTANCE.CloseHandle(current)
    }

    private data class FileIdentity(val volume: Long, val fileId: List<Int>)

    companion object {
        fun acquire(file: File): LocalRecordingLease? = runCatching {
            val attributes = Files.readAttributes(
                file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
            )
            if (!attributes.isRegularFile) return null
            if (!Platform.isWindows()) {
                val key = attributes.fileKey() ?: return null
                return LocalRecordingLease(LocalRecordingSnapshot(key, attributes.size()), null)
            }
            val api = Kernel32.INSTANCE
            val handle = api.CreateFile(
                file.absolutePath, WinNT.FILE_READ_ATTRIBUTES, WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE,
                null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null,
            )
            if (handle == WinBase.INVALID_HANDLE_VALUE) return null
            var retain = false
            try {
                val id = WinBase.FILE_ID_INFO()
                val length = WinBase.FILE_STANDARD_INFO()
                if (!api.GetFileInformationByHandleEx(
                        handle, WinBase.FileIdInfo, id.pointer, WinDef.DWORD(id.size().toLong()),
                    ) || !api.GetFileInformationByHandleEx(
                        handle, WinBase.FileStandardInfo, length.pointer, WinDef.DWORD(length.size().toLong()),
                    )
                ) return null
                id.read()
                length.read()
                val key = FileIdentity(id.VolumeSerialNumber, id.FileId.Identifier.map { it.toInt() })
                if (key.fileId.all { it == 0 }) return null
                val snapshot = LocalRecordingSnapshot(key, length.EndOfFile.value)
                LocalRecordingLease(snapshot, handle).also { retain = true }
            } finally {
                if (!retain) api.CloseHandle(handle)
            }
        }.getOrNull()
    }
}
