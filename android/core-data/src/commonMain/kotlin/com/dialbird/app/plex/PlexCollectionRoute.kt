package com.dialbird.app.plex

/**
 * Local navigation keys, never server-provided paths. Plex section and collection
 * identifiers are decimal. Only those identifiers may enter a request path.
 */
object PlexCollectionRoute {
    private const val PREFIX = "@collections/"
    private val route = Regex("""@collections/([0-9]+|home)(?:/([0-9]+))?""")
    private fun match(key: String?) = key?.takeIf { it.startsWith(PREFIX) }?.let(route::matchEntire)

    fun index(sectionKey: String): String {
        require(sectionKey.toLongOrNull()?.let { it > 0 } == true && sectionKey.all { it in '0'..'9' })
        return PREFIX + sectionKey
    }

    fun members(origin: String?, ratingKey: String): String? {
        if (ratingKey.toLongOrNull()?.let { it > 0 } != true || !ratingKey.all { it in '0'..'9' }) return null
        val base = origin?.takeIf(::isIndex) ?: (PREFIX + "home")
        return "$base/$ratingKey"
    }

    fun section(key: String?): String? {
        if (key == null || !key.startsWith(PREFIX)) return key
        return match(key)?.groupValues?.get(1)?.takeUnless { it == "home" }
    }

    fun isIndex(key: String?): Boolean = match(key)?.let {
        it.groupValues[1] != "home" && it.groups[2] == null
    } == true

    fun isMembers(key: String?): Boolean = match(key)?.groups?.get(2) != null

    fun parent(key: String?): String? {
        val section = section(key) ?: return null
        return when {
            isMembers(key) -> index(section)
            isIndex(key) -> section
            else -> null
        }
    }

    internal fun libraryPath(key: String): String? {
        val result = match(key) ?: return null
        return when {
            isMembers(key) -> "collections/" + result.groupValues[2] + "/children"
            isIndex(key) -> "sections/" + result.groupValues[1] + "/collections"
            else -> null
        }
    }
}

/** A previously selected server is a hint only within the same Plex account. */
fun choosePlexServer(
    servers: List<PlexResourceServer>,
    previousMachineId: String,
    sameAccount: Boolean,
): PlexResourceServer? {
    val usable = servers.filter { it.connections.isNotEmpty() && it.clientIdentifier.isNotBlank() }
    if (sameAccount && previousMachineId.isNotBlank()) {
        usable.firstOrNull { it.clientIdentifier.equals(previousMachineId, ignoreCase = true) }?.let { return it }
    }
    return usable.firstOrNull { it.owned } ?: usable.firstOrNull()
}
