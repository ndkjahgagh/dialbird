package com.dialbird.app.store

import com.dialbird.app.data.db.EpgProgramEntity

/** New progress and TV links use provider time. Legacy rows used the guide's display clock. */
internal fun List<EpgProgramEntity>.findArchivedProgramme(providerStart: Long): EpgProgramEntity? =
    firstOrNull { it.providerStartEpochSec() == providerStart }
        ?: singleOrNull { it.startEpochSec == providerStart }
