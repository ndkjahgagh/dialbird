package com.dialbird.app

/** One immutable search revision. The catalog owns the media, the index holds references only.
 * Rows and actions are built on demand in bounded windows. Access the cache on the UI thread. */
class GuideResultPages<T> private constructor(
    private val positions: Map<String, Int>,
    private val ids: List<String>,
    private val records: List<Any>,
    private val makeRow: (String, Any) -> T,
    val exactCount: Int,
    val catalogRevision: Long,
) : AbstractList<T>() {
    class Builder<T>(private val makeRow: (String, Any) -> T) {
        private val positions = mutableMapOf<String, Int>()
        private val ids = mutableListOf<String>()
        private val records = mutableListOf<Any>()
        val size get() = ids.size
        private var sealed = false

        fun add(id: String, record: Any) {
            check(!sealed)
            val index = positions[id]
            if (index == null) {
                positions[id] = ids.size
                ids.add(id)
                records.add(record)
            } else {
                records[index] = record
            }
        }

        fun build(exactCount: Int = size, catalogRevision: Long = 0): GuideResultPages<T> {
            check(!sealed && exactCount in 0..size)
            sealed = true
            return GuideResultPages(positions, ids, records, makeRow, exactCount, catalogRevision)
        }
    }

    data class Window<T>(
        val revision: Long,
        val total: Int,
        val start: Int,
        val focusId: String?,
        val rows: List<T>,
    )

    val revision = Any()
    override val size get() = ids.size
    val keys = object : AbstractList<String>() {
        override val size get() = ids.size
        override fun get(index: Int) = ids[index]
        override fun indexOf(element: String) = positions[element] ?: -1
        override fun contains(element: String) = element in positions
        override fun equals(other: Any?) = this === other
        override fun hashCode() = revision.hashCode()
    }
    private val cache = linkedMapOf<Int, List<T>>()
    val cachedRows get() = cache.values.sumOf { it.size }

    fun window(index: Int, focusedId: String? = null): Window<T> {
        val anchor = focusedId?.let(positions::get) ?: index
        if (isEmpty()) return Window(catalogRevision, 0, 0, null, emptyList())
        val target = anchor.coerceIn(0, lastIndex)
        val start = target / PAGE * PAGE
        return Window(catalogRevision, size, start, ids[target], page(start))
    }

    private fun page(start: Int): List<T> {
        cache[start]?.let { return it }
        if (cache.size >= 3) cache.remove(cache.keys.maxBy { kotlin.math.abs(it - start) })
        return List(minOf(PAGE, size - start)) { i -> makeRow(ids[start + i], records[start + i]) }
            .also { cache[start] = it }
    }

    fun prefetch(index: Int) {
        if (index !in indices) return
        val start = index / PAGE * PAGE
        if (index - start >= PAGE - 10 && start + PAGE < size) page(start + PAGE)
        if (index - start < 10 && start > 0) page(start - PAGE)
    }

    override fun get(index: Int): T {
        require(index in indices)
        return page(index / PAGE * PAGE)[index % PAGE]
    }

    // Compose keys compare by revision without traversing the entire index on the UI thread.
    override fun equals(other: Any?) = this === other
    override fun hashCode() = revision.hashCode()

    companion object {
        const val PAGE = 48
    }
}

/** One insertion, deletion, substitution or adjacent transposition. Only used for sparse matches. */
internal fun nearGuideTitle(query: String, title: String): Boolean {
    if (query.length !in 4..40 || query.none(Char::isLetter) || kotlin.math.abs(query.length - title.length) > 1) return false
    val a = if (query.length <= title.length) query else title
    val b = if (query.length <= title.length) title else query
    var i = 0
    while (i < a.length && a[i].equals(b[i], true)) i++
    if (i == a.length) return a.length != b.length
    if (a.length != b.length) return a.regionMatches(i, b, i + 1, a.length - i, true)
    if (a.regionMatches(i + 1, b, i + 1, a.length - i - 1, true)) return true
    return i + 1 < a.length && a[i].equals(b[i + 1], true) && a[i + 1].equals(b[i], true) &&
        a.regionMatches(i + 2, b, i + 2, a.length - i - 2, true)
}
