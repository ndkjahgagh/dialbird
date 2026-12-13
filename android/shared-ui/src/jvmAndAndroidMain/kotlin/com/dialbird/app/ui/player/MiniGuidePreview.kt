package com.dialbird.app.ui.player

import com.dialbird.app.data.db.EpgProgramEntity

/** The rows are already shifted to display time. Compare instants, including across midnight and DST. */
internal fun miniGuideUpcoming(programs: List<EpgProgramEntity>, cutoff: Long): List<EpgProgramEntity> =
    programs.asSequence()
        .filter { it.startEpochSec >= cutoff && it.endEpochSec > it.startEpochSec && it.title.isNotBlank() }
        .sortedBy { it.startEpochSec }
        .distinctBy { it.startEpochSec }
        .take(2)
        .toList()
