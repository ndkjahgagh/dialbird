package com.dialbird.app.data.ingest

import okio.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AppleDnsCacheTest {
    private val host = "media.example.com"
    private val lan = byteArrayOf(192.toByte(), 168.toByte(), 1, 50)
    private val wan = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)

    @Test
    fun flushDropsAnAddressLearnedOnThePreviousNetwork() {
        var calls = 0
        var answer = lan
        val cache = AppleDnsCache(resolver = { calls++; listOf(answer) })
        assertContentEquals(lan, cache.lookup(host).single())
        answer = wan
        assertContentEquals(lan, cache.lookup(host).single())
        assertEquals(1, calls)

        cache.clearPositiveCache()
        assertContentEquals(wan, cache.lookup(host).single())
        assertEquals(2, calls)
    }

    @Test
    fun lookupInFlightDuringAFlushIsNotCached() {
        var calls = 0
        var onFirstCall: () -> Unit = {}
        val cache = AppleDnsCache(resolver = {
            calls++
            if (calls == 1) {
                onFirstCall()
                listOf(lan)
            } else {
                listOf(wan)
            }
        })
        onFirstCall = { cache.clearPositiveCache() }

        cache.lookup(host)
        assertContentEquals(wan, cache.lookup(host).single())
        assertEquals(2, calls)
        cache.lookup(host)
        assertEquals(2, calls, "a lookup after the flush is cached as usual")
    }

    @Test
    fun failureInFlightDuringAFlushIsNotCached() {
        var calls = 0
        var onFirstCall: () -> Unit = {}
        val cache = AppleDnsCache(resolver = {
            calls++
            if (calls == 1) {
                onFirstCall()
                throw AppleDnsCache.PosixNameNotFound(host, 8)
            }
            listOf(wan)
        })
        onFirstCall = { cache.clearNegativeCache() }

        assertFailsWith<IOException> { cache.lookup(host) }
        assertContentEquals(wan, cache.lookup(host).single())
        assertEquals(2, calls)
    }
}
