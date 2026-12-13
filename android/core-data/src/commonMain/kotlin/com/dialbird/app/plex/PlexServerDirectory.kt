package com.dialbird.app.plex

/** Use only server IDs from the account directory. Plex never needs a DTD here. */
internal fun ownedPlexServerIds(xml: String): Set<String> {
    if (xml.isBlank() || "<!DOCTYPE" in xml || "<!ENTITY" in xml) return emptySet()
    return parseOwnedPlexServerIds(xml)
}

internal expect fun parseOwnedPlexServerIds(xml: String): Set<String>
