package com.dialbird.app.data.db

import androidx.room.Transactor
import androidx.room.useReaderConnection

/**
 * Read one consistent snapshot. Limit temporary Room rows to a page and reuse installed
 * instances before loading the next page, so a refresh can share the previous catalog.
 */
suspend fun DialbirdDatabase.readChannelCatalog(
    previous: Map<String, ChannelEntity> = emptyMap(),
): List<ChannelEntity> = useReaderConnection { connection ->
    connection.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) {
        val rows = ArrayList<ChannelEntity>(previous.size)
        val priority = mutableMapOf<String, Int>()
        val shared = mutableMapOf<String, String>()
        fun canonical(value: String): String = when {
            value.isEmpty() -> ""
            shared.size < 4096 -> shared.getOrPut(value) { value }
            else -> shared[value] ?: value
        }
        var cursor = Long.MIN_VALUE
        while (true) {
            val page = channelDao().readCatalogPage(cursor, 1024)
            for ((key, rank, channel) in page) {
                cursor = key
                priority[channel.sourceId] = rank
                val installed = previous[channel.channelId]
                rows.add(if (installed == channel) installed else channel.copy(
                    sourceId = canonical(channel.sourceId),
                    rawGroup = canonical(channel.rawGroup),
                    bucket = canonical(channel.bucket),
                    network = canonical(channel.network),
                    tvgIdLower = if (channel.tvgIdLower == channel.tvgId) channel.tvgId else channel.tvgIdLower,
                    tvgName = if (channel.tvgName == channel.title) channel.title else channel.tvgName,
                    visibility = canonical(channel.visibility),
                    streamUserAgent = canonical(channel.streamUserAgent),
                    streamReferer = canonical(channel.streamReferer),
                    catchupType = canonical(channel.catchupType),
                    drmScheme = canonical(channel.drmScheme),
                ))
            }
            if (page.size < 1024) break
        }
        rows.sortWith(compareBy<ChannelEntity> { priority[it.sourceId] }.thenBy { it.sortOrder })
        rows
    }
}
