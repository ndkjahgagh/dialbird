package com.dialbird.app.plex

/** The provider key belongs to Plex and is never rendered or used as a request URL. */
class PlexSubtitleMatch internal constructor(
    val ratingKey: String,
    internal val sourceKey: String,
    val provider: String,
    val codec: String,
    val language: String,
    val forced: Boolean,
    val hearingImpaired: Boolean,
    val title: String,
) {
    fun addedStream(previous: PlexMediaPart, current: PlexMediaPart): PlexMediaStream? {
        if (current.id != previous.id) return null
        val old = previous.streams.mapTo(mutableSetOf()) { it.id }
        return current.streams.singleOrNull {
            it.isSubtitle && it.id > 0 && it.id !in old && it.key.isNotBlank() &&
                it.codec.equals(codec, true) && it.languageCode.equals(language, true) &&
                it.forced == forced && it.hearingImpaired == hearingImpaired
        }
    }
}
