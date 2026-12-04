package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType

/** Dispatcharr already fails over between its own provider streams; Dialbird must not hop between its channels. */
object DispatcharrFailoverPolicy {
    /** true when [from] is on a DISPATCHARR source and [to] is on any DISPATCHARR source (same server already failed over). */
    fun isRedundantHop(from: ChannelEntity, to: ChannelEntity, sourceTypeBySourceId: Map<String, String>): Boolean =
        isDispatcharr(sourceTypeBySourceId[from.sourceId]) && isDispatcharr(sourceTypeBySourceId[to.sourceId])

    private fun isDispatcharr(rawType: String?): Boolean =
        rawType != null && SourceType.fromString(rawType) == SourceType.DISPATCHARR
}
