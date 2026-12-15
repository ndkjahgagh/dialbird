package com.dialbird.app.data.config

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.data
import platform.Foundation.dataWithBytes
import platform.darwin.NSUInteger
import platform.posix.memcpy
import platform.posix.size_t

/**
 * Bulk `ByteArray` <-> `NSData` conversion helper for Apple targets (`O5`).
 *
 * Avoids byte-by-byte Objective-C bridge loops in `KotlinInterop.swift` during
 * multi-megabyte backup/sync encryption and decryption.
 */
object AppleByteBridge {

    @OptIn(ExperimentalForeignApi::class)
    fun toNSData(bytes: ByteArray): NSData {
        if (bytes.isEmpty()) return NSData.data()
        return bytes.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), bytes.size.convert<NSUInteger>())
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    fun fromNSData(data: NSData): ByteArray {
        val lenLong = data.length.toLong()
        if (lenLong <= 0L) return ByteArray(0)
        require(lenLong <= Int.MAX_VALUE.toLong()) { "NSData length exceeds ByteArray capacity: $lenLong" }
        val len = lenLong.toInt()
        val srcPtr = data.bytes ?: return ByteArray(0)
        val out = ByteArray(len)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), srcPtr, len.convert<size_t>())
        }
        return out
    }
}
