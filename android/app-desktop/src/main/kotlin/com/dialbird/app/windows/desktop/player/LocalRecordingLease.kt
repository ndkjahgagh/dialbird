package com.dialbird.app.windows.desktop.player

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Structure
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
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
    private data class LegacyFileIdentity(
        val volumeSerial: Int,
        val fileIndexHigh: Int,
        val fileIndexLow: Int,
    )

    @Structure.FieldOrder(
        "dwFileAttributes",
        "ftCreationTimeLow",
        "ftCreationTimeHigh",
        "ftLastAccessTimeLow",
        "ftLastAccessTimeHigh",
        "ftLastWriteTimeLow",
        "ftLastWriteTimeHigh",
        "dwVolumeSerialNumber",
        "nFileSizeHigh",
        "nFileSizeLow",
        "nNumberOfLinks",
        "nFileIndexHigh",
        "nFileIndexLow",
    )
    internal class BY_HANDLE_FILE_INFORMATION : Structure() {
        @JvmField var dwFileAttributes: Int = 0
        @JvmField var ftCreationTimeLow: Int = 0
        @JvmField var ftCreationTimeHigh: Int = 0
        @JvmField var ftLastAccessTimeLow: Int = 0
        @JvmField var ftLastAccessTimeHigh: Int = 0
        @JvmField var ftLastWriteTimeLow: Int = 0
        @JvmField var ftLastWriteTimeHigh: Int = 0
        @JvmField var dwVolumeSerialNumber: Int = 0
        @JvmField var nFileSizeHigh: Int = 0
        @JvmField var nFileSizeLow: Int = 0
        @JvmField var nNumberOfLinks: Int = 0
        @JvmField var nFileIndexHigh: Int = 0
        @JvmField var nFileIndexLow: Int = 0
    }

    private interface Kernel32FileInfo : StdCallLibrary {
        fun GetFileInformationByHandle(
            hFile: WinNT.HANDLE,
            lpFileInformation: BY_HANDLE_FILE_INFORMATION,
        ): Boolean

        companion object {
            val INSTANCE: Kernel32FileInfo? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("kernel32", Kernel32FileInfo::class.java) }.getOrNull()
            }
        }
    }

    companion object {
        internal fun isRejectedHandleAttributes(attributes: Int): Boolean =
            (attributes and (WinNT.FILE_ATTRIBUTE_REPARSE_POINT or WinNT.FILE_ATTRIBUTE_DIRECTORY)) != 0

        internal fun snapshotFromByHandleFileInfo(info: BY_HANDLE_FILE_INFORMATION): LocalRecordingSnapshot? {
            if (isRejectedHandleAttributes(info.dwFileAttributes)) return null
            if (info.nFileIndexHigh == 0 && info.nFileIndexLow == 0) return null
            val bytes = ((info.nFileSizeHigh.toLong() and 0xFFFF_FFFFL) shl 32) or
                (info.nFileSizeLow.toLong() and 0xFFFF_FFFFL)
            if (bytes < 0L) return null
            val key = LegacyFileIdentity(
                volumeSerial = info.dwVolumeSerialNumber,
                fileIndexHigh = info.nFileIndexHigh,
                fileIndexLow = info.nFileIndexLow,
            )
            return LocalRecordingSnapshot(key, bytes)
        }

        private fun readWindowsSnapshot(api: Kernel32, handle: WinNT.HANDLE): LocalRecordingSnapshot? {
            val basic = WinBase.FILE_BASIC_INFO()
            val hasBasic = api.GetFileInformationByHandleEx(
                handle, WinBase.FileBasicInfo, basic.pointer, WinDef.DWORD(basic.size().toLong()),
            )
            if (hasBasic) {
                basic.read()
                if (isRejectedHandleAttributes(basic.FileAttributes)) return null
                val id = WinBase.FILE_ID_INFO()
                val length = WinBase.FILE_STANDARD_INFO()
                if (api.GetFileInformationByHandleEx(
                        handle, WinBase.FileIdInfo, id.pointer, WinDef.DWORD(id.size().toLong()),
                    ) && api.GetFileInformationByHandleEx(
                        handle, WinBase.FileStandardInfo, length.pointer, WinDef.DWORD(length.size().toLong()),
                    )
                ) {
                    id.read()
                    length.read()
                    val key = FileIdentity(id.VolumeSerialNumber, id.FileId.Identifier.map { it.toInt() })
                    if (!key.fileId.all { it == 0 }) {
                        return LocalRecordingSnapshot(key, length.EndOfFile.value)
                    }
                }
            }
            // FAT32 / exFAT do not support FileIdInfo; fall back to GetFileInformationByHandle.
            val legacyApi = Kernel32FileInfo.INSTANCE ?: return null
            val info = BY_HANDLE_FILE_INFORMATION()
            if (!legacyApi.GetFileInformationByHandle(handle, info)) return null
            return snapshotFromByHandleFileInfo(info)
        }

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
                val snapshot = readWindowsSnapshot(api, handle) ?: return null
                LocalRecordingLease(snapshot, handle).also { retain = true }
            } finally {
                if (!retain) api.CloseHandle(handle)
            }
        }.getOrNull()
    }
}
