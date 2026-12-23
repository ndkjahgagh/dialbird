package com.dialbird.app

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.UserMarketPrefs

/** Maps [candidates] in playlist order through the mapper that playlist sync uses. */
internal fun mapCatalog(
    source: PlaylistSourceEntity,
    candidates: List<MappedChannelCandidate>,
    nowEpochSec: Long,
    marketPrefs: UserMarketPrefs = UserMarketPrefs(),
): List<ChannelEntity> {
    val map = SmartChannelMapper.streamingMapper(source, nowEpochSec, marketPrefs)
    return candidates.mapIndexedNotNull { index, candidate -> map(candidate.copy(sortOrder = index)) }
}
