package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.FilterReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

data class XmltvParseStats(
    val programsKept: Int,
    val programsSkipped: Int,
)

/**
 * Low-RAM, streaming XMLTV SAX parser:
 * - Auto-detects GZIP (.xml.gz) via magic bytes with bounded decompression
 * - Disables external entity resolution to prevent XXE / external DTD SSRF
 * - Preserves `<![CDATA[...]]>` and comments, strips illegal XML 1.0 chars/numeric refs, and repairs bare `&` / `&&`
 * - Validates Gregorian calendar dates and timezone bounds via Howard Hinnant civil-day math
 */
object XmltvStreamParser {
    private const val MAX_DECOMPRESSED_BYTES = 512L * 1024L * 1024L
    private val MATCHUP_HINT_RE = Regex("""(?:@|\b(?:VS\.?|AT|V\.?)\b)""", RegexOption.IGNORE_CASE)
    private val DATE_RE = Regex("""^(\d{12,14})(?:\s*([+-]\d{2}:?\d{2}|Z))?$""", RegexOption.IGNORE_CASE)
    private val PROGRAMME_TEXT_TAGS = setOf("title", "sub-title", "desc", "category")

    fun parseAndStreamBatches(
        rawStream: InputStream,
        sourceId: String,
        activeTvgIdsLower: Set<String>,
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        epgOffsetMinutes: Int = 0,
        displayNameToTvgIdLower: Map<String, String> = emptyMap(),
        batchSize: Int = 500,
        onBatch: (List<EpgProgramEntity>) -> Unit,
    ): XmltvParseStats {
        if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty()) {
            return XmltvParseStats(programsKept = 0, programsSkipped = 0)
        }
        val buffered = BufferedInputStream(rawStream, 32_768)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val isGzip = (b0 == 0x1F && b1 == 0x8B)
        val rawEffective: InputStream = if (isGzip) GZIPInputStream(buffered, 32_768) else buffered
        val effectiveStream = BoundedInputStream(rawEffective, MAX_DECOMPRESSED_BYTES)

        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val parser = factory.newSAXParser()
        runCatching {
            parser.xmlReader.entityResolver = EntityResolver { _, _ -> InputSource(StringReader("")) }
        }

        val batch = ArrayList<EpgProgramEntity>(batchSize)
        var kept = 0
        var skipped = 0
        val offsetSec = epgOffsetMinutes.toLong() * 60L

        val xmltvChannelAliasMap = HashMap<String, MutableList<String>>()
        for (id in activeTvgIdsLower) {
            xmltvChannelAliasMap[id] = mutableListOf(id)
        }

        val handler = object : DefaultHandler() {
            var inChannelTag = false
            var curChanIdLower = ""
            var readingDisplayName = false
            val curChanDisplay = StringBuilder()

            var inWantedProgram = false
            var curTargetTvgIds: List<String> = emptyList()
            var curStartSec = 0L
            var curStopSec = 0L
            val curTitle = StringBuilder()
            val curSubTitle = StringBuilder()
            val curDesc = StringBuilder()
            val curCategory = StringBuilder()
            var hasLockedTitle = false
            var hasLockedSubTitle = false
            var hasLockedDesc = false
            var curIconUrl = ""
            var curIsLive = false
            var curIsNew = false
            var activeField: StringBuilder? = null
            var activeTag = ""

            override fun startElement(
                uri: String?,
                localName: String?,
                qName: String?,
                attributes: Attributes?,
            ) {
                val tag = (qName ?: localName ?: "").lowercase(Locale.US)
                if (tag == "channel" && displayNameToTvgIdLower.isNotEmpty()) {
                    curChanIdLower = attributes?.getValue("id")?.trim()?.lowercase(Locale.US).orEmpty()
                    inChannelTag = curChanIdLower.isNotEmpty()
                    readingDisplayName = false
                    curChanDisplay.setLength(0)
                    return
                }
                if (inChannelTag && tag == "display-name") {
                    readingDisplayName = true
                    curChanDisplay.setLength(0)
                    return
                }
                if (tag == "programme") {
                    val chAttr = attributes?.getValue("channel")?.trim()?.lowercase(Locale.US).orEmpty()
                    val targets = xmltvChannelAliasMap[chAttr]
                        ?: displayNameToTvgIdLower[chAttr]?.let(::listOf)
                        ?: displayNameToTvgIdLower[SmartChannelMapper.normalizeSearchBlob(chAttr)]?.let(::listOf)
                    if (chAttr.isEmpty() || targets.isNullOrEmpty()) {
                        inWantedProgram = false
                        skipped++
                        return
                    }
                    val startRaw = parseXmltvTimestampOrNull(attributes?.getValue("start"))
                    if (startRaw == null) {
                        inWantedProgram = false
                        skipped++
                        return
                    }
                    val rawStop = parseXmltvTimestampOrNull(attributes?.getValue("stop"))
                    val stopRaw = if (rawStop != null && rawStop > startRaw) rawStop else startRaw + 3600L
                    val startEff = startRaw + offsetSec
                    val stopEff = stopRaw + offsetSec
                    if (stopEff < windowStartEpochSec || startEff > windowEndEpochSec) {
                        inWantedProgram = false
                        skipped++
                        return
                    }
                    inWantedProgram = true
                    curTargetTvgIds = targets
                    curStartSec = startEff
                    curStopSec = stopEff
                    curTitle.setLength(0)
                    curSubTitle.setLength(0)
                    curDesc.setLength(0)
                    curCategory.setLength(0)
                    hasLockedTitle = false
                    hasLockedSubTitle = false
                    hasLockedDesc = false
                    curIconUrl = ""
                    curIsLive = false
                    curIsNew = false
                    activeField = null
                    activeTag = ""
                    return
                }
                if (!inWantedProgram) return
                activeTag = tag
                when (tag) {
                    "title" -> activeField = if (!hasLockedTitle) curTitle else null
                    "sub-title" -> activeField = if (!hasLockedSubTitle) curSubTitle else null
                    "desc" -> activeField = if (!hasLockedDesc) curDesc else null
                    "category" -> {
                        if (curCategory.isNotEmpty()) curCategory.append(", ")
                        activeField = curCategory
                    }
                    "icon" -> {
                        if (curIconUrl.isEmpty()) {
                            val src = attributes?.getValue("src")?.trim().orEmpty()
                            if (StreamUrlResolver.isSafeHttpUrl(src)) {
                                curIconUrl = src.take(512)
                            }
                        }
                    }
                    "live" -> curIsLive = true
                    "new" -> curIsNew = true
                    else -> activeField = null
                }
            }

            override fun characters(ch: CharArray?, start: Int, length: Int) {
                if (ch == null || length <= 0) return
                if (inChannelTag && readingDisplayName) {
                    if (curChanDisplay.length < 256) {
                        curChanDisplay.append(ch, start, minOf(length, 256 - curChanDisplay.length))
                    }
                    return
                }
                val target = activeField ?: return
                if (!inWantedProgram) return
                if (target.length < 4096) {
                    val remaining = 4096 - target.length
                    target.append(ch, start, minOf(length, remaining))
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = (qName ?: localName ?: "").lowercase(Locale.US)
                if (inChannelTag) {
                    if (tag == "display-name" && readingDisplayName) {
                        readingDisplayName = false
                        val normDisp = SmartChannelMapper.normalizeSearchBlob(curChanDisplay.toString())
                        val mappedId = displayNameToTvgIdLower[normDisp]
                        if (mappedId != null) {
                            val list = xmltvChannelAliasMap.getOrPut(curChanIdLower) { mutableListOf() }
                            if (mappedId !in list) list.add(mappedId)
                        }
                    } else if (tag == "channel") {
                        inChannelTag = false
                        readingDisplayName = false
                    }
                    return
                }
                if (tag == "programme") {
                    if (inWantedProgram) {
                        val title = SmartChannelMapper.sanitizeMetadataField(curTitle.toString())
                        if (title.isNotEmpty()) {
                            val sub = SmartChannelMapper.sanitizeMetadataField(curSubTitle.toString())
                            val desc = SmartChannelMapper.sanitizeMetadataField(curDesc.toString()).take(1200)
                            val cat = SmartChannelMapper.sanitizeMetadataField(curCategory.toString()).take(128)
                            val normBlob = SmartChannelMapper.normalizeSearchBlob("$title $sub $desc")
                            val isMatchup = MATCHUP_HINT_RE.containsMatchIn("$title $sub")
                            for (targetTvg in curTargetTvgIds) {
                                batch.add(
                                    EpgProgramEntity(
                                        sourceId = sourceId,
                                        tvgIdLower = targetTvg,
                                        startEpochSec = curStartSec,
                                        endEpochSec = curStopSec,
                                        title = title,
                                        subtitle = sub,
                                        description = desc,
                                        category = cat,
                                        isLive = curIsLive,
                                        isNew = curIsNew,
                                        iconUrl = curIconUrl,
                                        normBlob = normBlob,
                                        isSpecificMatchup = isMatchup,
                                    ),
                                )
                                kept++
                                if (batch.size >= batchSize) {
                                    onBatch(ArrayList(batch))
                                    batch.clear()
                                }
                            }
                        }
                    }
                    inWantedProgram = false
                    activeField = null
                    activeTag = ""
                    return
                }
                if (tag in PROGRAMME_TEXT_TAGS) {
                    when (tag) {
                        "title" -> if (curTitle.isNotEmpty()) hasLockedTitle = true
                        "sub-title" -> if (curSubTitle.isNotEmpty()) hasLockedSubTitle = true
                        "desc" -> if (curDesc.isNotEmpty()) hasLockedDesc = true
                    }
                    if (activeTag == tag) {
                        activeField = null
                        activeTag = ""
                    }
                }
            }
        }

        val xmlReader = parser.xmlReader
        xmlReader.contentHandler = handler
        SanitizingXmlReader(InputStreamReader(effectiveStream, Charsets.UTF_8)).use { reader ->
            xmlReader.parse(InputSource(reader))
        }
        if (batch.isNotEmpty()) {
            onBatch(ArrayList(batch))
            batch.clear()
        }
        return XmltvParseStats(programsKept = kept, programsSkipped = skipped)
    }

    internal fun parseXmltvTimestampOrNull(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val m = DATE_RE.matchEntire(raw.trim()) ?: return null
        val digits = m.groupValues[1]
        if (digits.length != 12 && digits.length != 14) return null
        val year = parseIntFast(digits, 0, 4)
        val month = parseIntFast(digits, 4, 6)
        val day = parseIntFast(digits, 6, 8)
        val hour = parseIntFast(digits, 8, 10)
        val minute = parseIntFast(digits, 10, 12)
        val second = if (digits.length == 14) parseIntFast(digits, 12, 14) else 0
        if (year < 1970 || month !in 1..12 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        val maxDay = daysInMonth(year, month)
        if (day !in 1..maxDay) return null

        val epochDays = civilDaysFromUnixEpoch(year, month, day)
        val baseUtcSec = (epochDays * 86_400L) + (hour * 3_600L) + (minute * 60L) + second

        val tzRaw = m.groupValues[2].trim()
        if (tzRaw.isEmpty() || tzRaw.equals("Z", ignoreCase = true)) return baseUtcSec
        val cleanTz = tzRaw.replace(":", "")
        if (cleanTz.length != 5) return null
        val sign = if (cleanTz[0] == '-') -1 else 1
        val hh = parseIntFast(cleanTz, 1, 3)
        val mm = parseIntFast(cleanTz, 3, 5)
        if (hh !in 0..14 || mm !in 0..59 || (hh == 14 && mm > 0)) return null
        val offsetSec = sign * ((hh * 60L) + mm) * 60L
        return baseUtcSec - offsetSec
    }

    internal fun parseXmltvTimestamp(raw: String?): Long = parseXmltvTimestampOrNull(raw) ?: Long.MIN_VALUE

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if ((year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)) 29 else 28
        else -> 0
    }

    private fun parseIntFast(s: String, start: Int, end: Int): Int {
        var acc = 0
        for (i in start until end) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            acc = acc * 10 + d
        }
        return acc
    }

    /** Howard Hinnant civil-from-days inverse algorithm (exact Proleptic Gregorian, zero alloc). */
    private fun civilDaysFromUnixEpoch(yIn: Int, mIn: Int, d: Int): Long {
        val y = (if (mIn <= 2) yIn - 1 else yIn).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153L * (if (mIn > 2) mIn - 3 else mIn + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    /**
     * Streaming FilterReader that:
     * - Strips UTF-8 BOM, illegal XML 1.0 control chars, and 0xFFFE/0xFFFF non-chars
     * - Tracks `<![CDATA[...]]>` and `<!--...-->` sections so literal `&` inside CDATA is preserved
     * - Drops illegal XML 1.0 numeric character references (e.g. `&#0;`, `&#xD800;`)
     * - Escapes unescaped bare `&` (including `&&`) using a dynamically sized pushback buffer
     */
    internal class SanitizingXmlReader(
        delegate: Reader,
    ) : FilterReader(delegate) {
        private var pushback = CharArray(128)
        private var pushCount = 0
        private var pushIdx = 0
        private var escapedAmpRemaining = 0
        private var literalPassRemaining = 0
        private var atStart = true
        private var inCdata = false
        private var inComment = false

        override fun read(): Int {
            val one = CharArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].code
        }

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            var written = 0
            while (written < len) {
                val nextCh = nextSanitizedChar()
                if (nextCh < 0) {
                    return if (written == 0) -1 else written
                }
                cbuf[off + written] = nextCh.toChar()
                written++
            }
            return written
        }

        private fun readRawChar(): Int {
            if (pushIdx < pushCount) {
                val ch = pushback[pushIdx++].code
                if (pushIdx >= pushCount) {
                    pushIdx = 0
                    pushCount = 0
                }
                return ch
            }
            return `in`.read()
        }

        private fun prependPushback(prefix: CharArray, prefixLen: Int) {
            val tailCount = pushCount - pushIdx
            val total = prefixLen + tailCount
            if (total > pushback.size) {
                val grown = CharArray(maxOf(pushback.size * 2, total + 32))
                System.arraycopy(prefix, 0, grown, 0, prefixLen)
                if (tailCount > 0) {
                    System.arraycopy(pushback, pushIdx, grown, prefixLen, tailCount)
                }
                pushback = grown
            } else {
                if (tailCount > 0) {
                    System.arraycopy(pushback, pushIdx, pushback, prefixLen, tailCount)
                }
                System.arraycopy(prefix, 0, pushback, 0, prefixLen)
            }
            pushIdx = 0
            pushCount = total
        }

        private fun isLegalXmlCharCode(c: Int): Boolean {
            if (c < 0x20) return c == 0x09 || c == 0x0A || c == 0x0D
            if (c == 0xFFFE || c == 0xFFFF) return false
            return true
        }

        private fun isLegalNumericCodepoint(cp: Int): Boolean {
            return cp == 0x09 || cp == 0x0A || cp == 0x0D ||
                cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF
        }

        private fun nextSanitizedChar(): Int {
            while (true) {
                val c = readRawChar()
                if (c < 0) return -1
                if (atStart) {
                    atStart = false
                    if (c == 0xFEFF) continue
                }
                if (!isLegalXmlCharCode(c)) {
                    continue
                }

                if (literalPassRemaining > 0) {
                    literalPassRemaining--
                    return c
                }

                val isInjectedEscapedTail = escapedAmpRemaining > 0
                if (escapedAmpRemaining > 0) {
                    escapedAmpRemaining--
                }

                if (inCdata) {
                    if (c == ']'.code) {
                        val la = CharArray(2)
                        var n = 0
                        while (n < 2) {
                            val ch = readRawChar()
                            if (ch < 0) break
                            la[n++] = ch.toChar()
                        }
                        if (n == 2 && la[0] == ']' && la[1] == '>') {
                            inCdata = false
                            literalPassRemaining = 2
                        }
                        prependPushback(la, n)
                    }
                    return c
                }

                if (inComment) {
                    if (c == '-'.code) {
                        val la = CharArray(2)
                        var n = 0
                        while (n < 2) {
                            val ch = readRawChar()
                            if (ch < 0) break
                            la[n++] = ch.toChar()
                        }
                        if (n == 2 && la[0] == '-' && la[1] == '>') {
                            inComment = false
                            literalPassRemaining = 2
                        }
                        prependPushback(la, n)
                    }
                    return c
                }

                if (c == '<'.code) {
                    val la = CharArray(8)
                    var n = 0
                    while (n < 8) {
                        val ch = readRawChar()
                        if (ch < 0) break
                        la[n++] = ch.toChar()
                        if (n == 1 && la[0] != '!') break
                        if (n == 3 && la[0] == '!' && la[1] == '-' && la[2] == '-') {
                            inComment = true
                            literalPassRemaining = 3
                            break
                        }
                        if (n == 8 && String(la, 0, 8) == "![CDATA[") {
                            inCdata = true
                            literalPassRemaining = 8
                            break
                        }
                    }
                    prependPushback(la, n)
                    return c
                }

                if (c == '&'.code && !isInjectedEscapedTail) {
                    val lookahead = CharArray(24)
                    var readAhead = 0
                    while (readAhead < lookahead.size) {
                        val lc = readRawChar()
                        if (lc < 0) break
                        lookahead[readAhead++] = lc.toChar()
                        if (lc == ';'.code || lc == '<'.code || lc == '&'.code || lc <= ' '.code) break
                    }
                    val slice = String(lookahead, 0, readAhead)
                    val filteredLook = CharArray(readAhead)
                    var fLen = 0
                    for (i in 0 until readAhead) {
                        val ch = lookahead[i]
                        if (isLegalXmlCharCode(ch.code)) {
                            filteredLook[fLen++] = ch
                        }
                    }

                    val namedValid = NAMED_ENTITY_RE.matches(slice)
                    val numMatch = DECIMAL_ENTITY_RE.matchEntire(slice)
                    val hexMatch = HEX_ENTITY_RE.matchEntire(slice)
                    if (numMatch != null || hexMatch != null) {
                        val cp = if (numMatch != null) {
                            numMatch.groupValues[1].toIntOrNull(10)
                        } else {
                            hexMatch!!.groupValues[1].toIntOrNull(16)
                        }
                        if (cp == null || !isLegalNumericCodepoint(cp)) {
                            // Drop illegal XML 1.0 numeric character reference completely
                            continue
                        }
                        prependPushback(filteredLook, fLen)
                        return c
                    }

                    if (namedValid) {
                        prependPushback(filteredLook, fLen)
                        return c
                    }

                    val withAmp = CharArray(4 + fLen)
                    withAmp[0] = 'a'
                    withAmp[1] = 'm'
                    withAmp[2] = 'p'
                    withAmp[3] = ';'
                    System.arraycopy(filteredLook, 0, withAmp, 4, fLen)
                    escapedAmpRemaining = 4
                    prependPushback(withAmp, withAmp.size)
                    return c
                }
                return c
            }
        }

        companion object {
            private val NAMED_ENTITY_RE = Regex("""^(?:amp|lt|gt|quot|apos);""")
            private val DECIMAL_ENTITY_RE = Regex("""^#(\d+);""")
            private val HEX_ENTITY_RE = Regex("""^#x([0-9A-Fa-f]+);""")
        }
    }
}
