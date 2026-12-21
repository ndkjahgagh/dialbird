package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.EpgProgramEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import okio.Buffer

class XmltvCategoryLimitTest {
    private fun parse(categories: String): String {
        val programs = mutableListOf<EpgProgramEntity>()
        val xml = """<tv><programme channel="test" start="20260615180000 +0000" stop="20260615190000 +0000">
            <title>Example</title>$categories</programme></tv>"""
        XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xml), sourceId = "test", activeTvgIdsLower = setOf("test"),
            windowStartEpochSec = 0L, windowEndEpochSec = 2_000_000_000L,
        ) { programs.addAll(it) }
        return programs.single().category
    }

    @Test
    fun emptyAndWhitespaceCategoriesContributeNeitherTextNorSeparators() {
        val raw = "<category>News</category>" + "<category/>".repeat(10_000)
        assertEquals("News", parse(raw))
        assertEquals("News, Local & Regional", parse(
            raw + "<category>  </category><category></category><category>Local &amp; Regional</category>",
        ))
    }

    @Test
    fun realCategoriesAreBoundedWithoutDanglingSeparators() {
        val full = "a".repeat(127)
        assertEquals(full, parse("<category>$full</category><category>Extra</category>"))
        assertEquals("a".repeat(128), parse("<category>" + "a".repeat(10_000) + "</category>"))
    }
}
