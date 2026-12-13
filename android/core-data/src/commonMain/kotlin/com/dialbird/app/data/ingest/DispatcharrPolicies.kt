package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType

/** Dispatcharr already fails over between its own provider streams; Dialbird must not hop within the same server. */
object DispatcharrFailoverPolicy {
    /** true when [from] and [to] belong to the SAME DISPATCHARR source (that server already failed over). */
    fun isRedundantHop(from: ChannelEntity, to: ChannelEntity, sourceTypeBySourceId: Map<String, String>): Boolean =
        from.sourceId == to.sourceId &&
            isDispatcharr(sourceTypeBySourceId[from.sourceId]) &&
            isDispatcharr(sourceTypeBySourceId[to.sourceId])

    private fun isDispatcharr(rawType: String?): Boolean =
        rawType != null && SourceType.fromString(rawType) == SourceType.DISPATCHARR
}
