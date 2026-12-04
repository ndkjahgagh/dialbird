package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.SmartChannelMapper
import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.FilterReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

data class XmltvParseStats(
    val programsKept: Int,
    val programsSkipped: Int,
    val programsParsedRaw: Int = programsKept + programsSkipped,
    val programsUnmatchedChannel: Int = 0,
)

/** Channel metadata for normalized XMLTV `<channel id>` / `<display-name>` fallback matching. */
data class XmltvFallbackTarget(
    val tvgIdLower: String,
    val rawTvgId: String = "",
    val title: String = "",
    val tvgName: String = "",
    val rawGroup: String = "",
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
    private const val XZ_DICT_MEMORY_LIMIT_KB = 65_536
    private const val PROLOG_SNIFF_BYTES = 1024
    private val XML_ENCODING_RE = Regex("""\bencoding\s*=\s*(?:"([A-Za-z][A-Za-z0-9._+-]*)"|'([A-Za-z][A-Za-z0-9._+-]*)')""")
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
        fallbackCharset: Charset? = null,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        onBatch: (List<EpgProgramEntity>) -> Unit,
    ): XmltvParseStats {
        if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty() && fallbackTargets.isEmpty()) {
            return XmltvParseStats(programsKept = 0, programsSkipped = 0)
        }
        val buffered = BufferedInputStream(rawStream, 32_768)
        buffered.mark(8)
        val b0 = buffered.read()
        val b1 = buffered.read()
        val b2 = buffered.read()
        val b3 = buffered.read()
        val b4 = buffered.read()
        val b5 = buffered.read()
        buffered.reset()
        val isGzip = (b0 == 0x1F && b1 == 0x8B)
        val isXz = (b0 == 0xFD && b1 == 0x37 && b2 == 0x7A && b3 == 0x58 && b4 == 0x5A && b5 == 0x00)
        val rawEffective: InputStream = when {
            isGzip -> GZIPInputStream(buffered, 32_768)
            isXz -> org.tukaani.xz.XZInputStream(buffered, XZ_DICT_MEMORY_LIMIT_KB)
            else -> buffered
        }
        val effectiveStream = BoundedInputStream(rawEffective, MAX_DECOMPRESSED_BYTES)
        val peekable = BufferedInputStream(effectiveStream, 65_536)
        val resolvedCharset = detectCharsetAndSkipBom(peekable, fallbackCharset)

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
        var parsedRaw = 0
        var unmatchedChannel = 0
        val offsetSec = epgOffsetMinutes.toLong() * 60L

        val aliasIndex = XmltvChannelAliasIndex(activeTvgIdsLower, displayNameToTvgIdLower, fallbackTargets)
        // Programmes whose channel id is not declared yet (interleaved / channels-after-programmes
        // generators). Bounded so a feed full of orphan programmes cannot grow memory without limit.
        val pendingProgrammes = PendingProgrammeBuffer()

        fun emitProgramme(template: EpgProgramEntity, targets: List<String>) {
            for (targetTvg in targets) {
                batch.add(template.copy(tvgIdLower = targetTvg))
                kept++
                if (batch.size >= batchSize) {
                    onBatch(ArrayList(batch))
                    batch.clear()
                }
            }
        }

        val handler = object : DefaultHandler() {
            var inChannelTag = false
            var curChanIdLower = ""
            var readingDisplayName = false
            val curChanDisplay = StringBuilder()

            var inWantedProgram = false
            var curTargetTvgIds: List<String> = emptyList()
            var curPendingChannelId = ""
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
                if (tag == "channel") {
                    val chId = attributes?.getValue("id")?.trim()?.lowercase(Locale.US).orEmpty()
                    if (chId.isNotEmpty()) aliasIndex.declareChannel(chId)
                    curChanIdLower = chId
                    inChannelTag = aliasIndex.hasAliasesOrFallbacks && chId.isNotEmpty()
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
                    parsedRaw++
                    aliasIndex.finalizeAliases()
                    val chAttr = attributes?.getValue("channel")?.trim()?.lowercase(Locale.US).orEmpty()
                    val targets = if (chAttr.isEmpty()) null else aliasIndex.targetsForProgramme(chAttr)
                    // A channel id not declared yet may still be declared later in the file; hold the
                    // programme (bounded) instead of dropping it, and resolve it when its <channel> ends.
                    val pendingChannelId = if (
                        targets.isNullOrEmpty() &&
                        aliasIndex.mayResolveLater(chAttr) &&
                        !pendingProgrammes.isFull()
                    ) {
                        chAttr
                    } else {
                        ""
                    }
                    if (chAttr.isEmpty() || (targets.isNullOrEmpty() && pendingChannelId.isEmpty())) {
                        inWantedProgram = false
                        skipped++
                        unmatchedChannel++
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
                    curTargetTvgIds = targets.orEmpty()
                    curPendingChannelId = pendingChannelId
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
                            val safeIcon = StreamUrlResolver.sanitizePublicLogoUrl(src)
                            if (safeIcon.isNotEmpty() && safeIcon.length <= 512) {
                                curIconUrl = safeIcon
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
                        aliasIndex.addDisplayName(curChanIdLower, curChanDisplay.toString())
                    } else if (tag == "channel") {
                        inChannelTag = false
                        readingDisplayName = false
                        val held = pendingProgrammes.drain(curChanIdLower)
                        if (held != null) {
                            val targets = aliasIndex.aliasTargets(curChanIdLower)
                            if (targets.isNullOrEmpty()) {
                                skipped += held.size
                            } else {
                                for (template in held) emitProgramme(template, targets)
                            }
                        }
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
                            val isMatchup = IngestRegexes.MATCHUP_HINT_RE.containsMatchIn("$title $sub")
                            val template = EpgProgramEntity(
                                sourceId = sourceId,
                                tvgIdLower = curTargetTvgIds.firstOrNull().orEmpty(),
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
                            )
                            if (curTargetTvgIds.isNotEmpty()) {
                                emitProgramme(template, curTargetTvgIds)
                            } else if (curPendingChannelId.isEmpty() ||
                                !pendingProgrammes.add(curPendingChannelId, template)
                            ) {
                                skipped++
                            }
                        } else if (curTargetTvgIds.isEmpty()) {
                            // An unresolved programme (held candidate) was always counted skipped
                            // before buffering existed; keep that even when it has no title.
                            skipped++
                        }
                    }
                    inWantedProgram = false
                    curPendingChannelId = ""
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
        SanitizingXmlReader(BufferedReader(InputStreamReader(peekable, resolvedCharset), 32_768)).use { reader ->
            xmlReader.parse(InputSource(reader))
        }
        // Programmes whose channel was never declared (or never resolved) stay unmatched.
        val orphanedUnmatched = pendingProgrammes.clearAndCount()
        skipped += orphanedUnmatched
        unmatchedChannel += orphanedUnmatched
        if (batch.isNotEmpty()) {
            onBatch(ArrayList(batch))
            batch.clear()
        }
        return XmltvParseStats(
            programsKept = kept,
            programsSkipped = skipped,
            programsParsedRaw = parsedRaw,
            programsUnmatchedChannel = unmatchedChannel,
        )
    }

    private fun isAsciiXmlCompatible(cs: Charset): Boolean = runCatching {
        "<".toByteArray(cs).contentEquals(byteArrayOf(0x3C))
    }.getOrDefault(false)

    private fun isXmlPrologLeadByte(v: Int): Boolean =
        v == 0x3C || v == 0x3F || v == 0x20 || v == 0x09 || v == 0x0A || v == 0x0D

    private fun skipExact(stream: BufferedInputStream, count: Int) {
        var remaining = count
        while (remaining > 0) {
            val r = stream.read()
            if (r < 0) break
            remaining--
        }
    }

    internal fun detectCharsetAndSkipBom(stream: BufferedInputStream, fallbackCharset: Charset? = null): Charset {
        stream.mark(PROLOG_SNIFF_BYTES)
        val buf = ByteArray(PROLOG_SNIFF_BYTES)
        var n = 0
        while (n < buf.size) {
            val r = stream.read(buf, n, buf.size - n)
            if (r <= 0) break
            n += r
        }
        stream.reset()
        if (n == 0) return fallbackCharset ?: Charsets.UTF_8

        fun u(i: Int): Int = buf[i].toInt() and 0xFF
        // 1. BOM checks (4-byte before 2-byte)
        if (n >= 4 && u(0) == 0x00 && u(1) == 0x00 && u(2) == 0xFE && u(3) == 0xFF) {
            val cs = runCatching { Charset.forName("UTF-32BE") }.getOrNull()
            if (cs != null) {
                skipExact(stream, 4)
                return cs
            }
        }
        if (n >= 4 && u(0) == 0xFF && u(1) == 0xFE && u(2) == 0x00 && u(3) == 0x00) {
            val cs = runCatching { Charset.forName("UTF-32LE") }.getOrNull()
            if (cs != null) {
                skipExact(stream, 4)
                return cs
            }
        }
        if (n >= 3 && u(0) == 0xEF && u(1) == 0xBB && u(2) == 0xBF) {
            skipExact(stream, 3)
            return Charsets.UTF_8
        }
        if (n >= 2 && u(0) == 0xFE && u(1) == 0xFF) {
            skipExact(stream, 2)
            return Charsets.UTF_16BE
        }
        if (n >= 2 && u(0) == 0xFF && u(1) == 0xFE) {
            skipExact(stream, 2)
            return Charsets.UTF_16LE
        }

        // 2. BOM-less UTF-32 / UTF-16 prolog sniff
        if (n >= 4) {
            if (u(0) == 0x00 && u(1) == 0x00 && u(2) == 0x00 && isXmlPrologLeadByte(u(3))) {
                runCatching { Charset.forName("UTF-32BE") }.getOrNull()?.let { return it }
            }
            if (isXmlPrologLeadByte(u(0)) && u(1) == 0x00 && u(2) == 0x00 && u(3) == 0x00) {
                runCatching { Charset.forName("UTF-32LE") }.getOrNull()?.let { return it }
            }
            if (u(0) == 0x00 && isXmlPrologLeadByte(u(1)) && u(2) == 0x00 && u(3) in 0x09..0x7E) {
                return Charsets.UTF_16BE
            }
            if (isXmlPrologLeadByte(u(0)) && u(1) == 0x00 && u(2) in 0x09..0x7E && u(3) == 0x00) {
                return Charsets.UTF_16LE
            }
        }

        // 3. Single-byte XML declaration encoding="..."
        val prolog = String(buf, 0, n, Charsets.ISO_8859_1).trimStart()
        if (prolog.startsWith("<?xml") && prolog.length > 5 && prolog[5].isWhitespace()) {
            val endDecl = prolog.indexOf("?>")
            if (endDecl > 5) {
                val decl = prolog.substring(0, endDecl)
                val encMatch = XML_ENCODING_RE.find(decl)
                val encName = encMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                if (!encName.isNullOrBlank()) {
                    val declared = runCatching { Charset.forName(encName) }.getOrNull()
                    if (declared != null && isAsciiXmlCompatible(declared)) {
                        return declared
                    }
                }
            }
        }

        // 4. HTTP Content-Type charset fallback (if single-byte ASCII-compatible)
        if (fallbackCharset != null && isAsciiXmlCompatible(fallbackCharset)) {
            return fallbackCharset
        }
        return Charsets.UTF_8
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
        // Reusable scratch buffers to avoid millions of per-tag/per-entity allocations during large XMLTV parses.
        private val endMarkerScratch = CharArray(2)
        private val tagLookahead = CharArray(8)
        private val ampLookahead = CharArray(24)
        private val ampFiltered = CharArray(28)

        private fun prependSinglePushback(ch: Char) {
            if (pushIdx > 0) {
                pushback[--pushIdx] = ch
                return
            }
            tagLookahead[0] = ch
            prependPushback(tagLookahead, 1)
        }

        private fun matchesCdataOpen(buf: CharArray): Boolean =
            buf[0] == '!' && buf[1] == '[' && buf[2] == 'C' && buf[3] == 'D' &&
                buf[4] == 'A' && buf[5] == 'T' && buf[6] == 'A' && buf[7] == '['

        private fun isStandardNamedEntity(buf: CharArray, len: Int): Boolean = when (len) {
            3 -> buf[2] == ';' && ((buf[0] == 'l' && buf[1] == 't') || (buf[0] == 'g' && buf[1] == 't'))
            4 -> buf[0] == 'a' && buf[1] == 'm' && buf[2] == 'p' && buf[3] == ';'
            5 -> buf[4] == ';' && (
                (buf[0] == 'q' && buf[1] == 'u' && buf[2] == 'o' && buf[3] == 't') ||
                    (buf[0] == 'a' && buf[1] == 'p' && buf[2] == 'o' && buf[3] == 's')
                )
            else -> false
        }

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
                        var n = 0
                        while (n < 2) {
                            val ch = readRawChar()
                            if (ch < 0) break
                            endMarkerScratch[n++] = ch.toChar()
                        }
                        if (n == 2 && endMarkerScratch[0] == ']' && endMarkerScratch[1] == '>') {
                            inCdata = false
                            literalPassRemaining = 2
                        }
                        if (n > 0) prependPushback(endMarkerScratch, n)
                    }
                    return c
                }

                if (inComment) {
                    if (c == '-'.code) {
                        var n = 0
                        while (n < 2) {
                            val ch = readRawChar()
                            if (ch < 0) break
                            endMarkerScratch[n++] = ch.toChar()
                        }
                        if (n == 2 && endMarkerScratch[0] == '-' && endMarkerScratch[1] == '>') {
                            inComment = false
                            literalPassRemaining = 2
                        }
                        if (n > 0) prependPushback(endMarkerScratch, n)
                    }
                    return c
                }

                if (c == '<'.code) {
                    val first = readRawChar()
                    if (first < 0) return c
                    if (first != '!'.code) {
                        prependSinglePushback(first.toChar())
                        return c
                    }
                    tagLookahead[0] = '!'
                    var n = 1
                    while (n < 8) {
                        val ch = readRawChar()
                        if (ch < 0) break
                        tagLookahead[n++] = ch.toChar()
                        if (n == 3 && tagLookahead[1] == '-' && tagLookahead[2] == '-') {
                            inComment = true
                            literalPassRemaining = 3
                            break
                        }
                        if (n == 8 && matchesCdataOpen(tagLookahead)) {
                            inCdata = true
                            literalPassRemaining = 8
                            break
                        }
                    }
                    prependPushback(tagLookahead, n)
                    return c
                }

                if (c == '&'.code && !isInjectedEscapedTail) {
                    var readAhead = 0
                    while (readAhead < ampLookahead.size) {
                        val lc = readRawChar()
                        if (lc < 0) break
                        ampLookahead[readAhead++] = lc.toChar()
                        if (lc == ';'.code || lc == '<'.code || lc == '&'.code || lc <= ' '.code) break
                    }
                    // Fast zero-alloc path for standard XML named entities (&amp;, &lt;, &gt;, &quot;, &apos;)
                    if (isStandardNamedEntity(ampLookahead, readAhead)) {
                        prependPushback(ampLookahead, readAhead)
                        return c
                    }

                    var fLen = 0
                    for (i in 0 until readAhead) {
                        val ch = ampLookahead[i]
                        if (isLegalXmlCharCode(ch.code)) {
                            ampFiltered[4 + fLen++] = ch
                        }
                    }

                    if (readAhead >= 3 && ampLookahead[0] == '#' && ampLookahead[readAhead - 1] == ';') {
                        val slice = String(ampLookahead, 0, readAhead)
                        val numMatch = DECIMAL_ENTITY_RE.matchEntire(slice)
                        val hexMatch = if (numMatch == null) HEX_ENTITY_RE.matchEntire(slice) else null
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
                            System.arraycopy(ampFiltered, 4, ampFiltered, 0, fLen)
                            prependPushback(ampFiltered, fLen)
                            return c
                        }
                    }

                    ampFiltered[0] = 'a'
                    ampFiltered[1] = 'm'
                    ampFiltered[2] = 'p'
                    ampFiltered[3] = ';'
                    escapedAmpRemaining = 4
                    prependPushback(ampFiltered, 4 + fLen)
                    return c
                }
                return c
            }
        }

        companion object {
            private val DECIMAL_ENTITY_RE = Regex("""^#(\d+);""")
            private val HEX_ENTITY_RE = Regex("""^#x([0-9A-Fa-f]+);""")
        }
    }
}

/**
 * Incremental XMLTV channel-id -> playlist tvg-id alias resolution.
 *
 * XMLTV ids that are not playlist tvg-ids can still be matched through their `<display-name>`
 * (via [displayNameToTvgIdLower]). An alias X -> T is only granted when it is unambiguous:
 * exactly one XMLTV channel claims T, T itself is not a declared XMLTV channel id (the real
 * channel then carries the data), and no programme already owns T through the name fallback.
 *
 * Aliases collected before the first `<programme>` are granted in bulk by [finalizeAliases]
 * (the spec-compliant channels-first layout). Channels declared after that point are resolved
 * incrementally as they appear, so generators that interleave `<channel>` and `<programme>`
 * blocks (or append channels at the end) keep their aliases. When a later channel makes an
 * existing alias invalid (a second claimant for T, or T itself declared as a channel), the
 * alias is revoked for all following programmes, matching what the channels-first layout would
 * have decided; programmes already streamed out are not recalled.
 */
internal class XmltvChannelAliasIndex(
    private val activeTvgIdsLower: Set<String>,
    private val displayNameToTvgIdLower: Map<String, String>,
    fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
) {
    private data class FallbackBinding(
        val targetTvgIdLower: String,
        val key: String,
        val rank: Int,
        val targetCountry: String?,
    )

    private val aliasMap = HashMap<String, MutableList<String>>()
    private val declaredChannelIds = HashSet<String>()
    private val candidateAliasesByXmltvId = HashMap<String, MutableSet<String>>()
    private val claimantsByTarget = HashMap<String, MutableSet<String>>()
    private val fallbackOwnerByTarget = HashMap<String, String>()
    private val tier1GrantedTargets = HashSet<String>()

    // Tier 2 normalized fallback index (O(playlist) keys only; ignores unrelated XMLTV channels).
    private val targetsByFallbackKey = HashMap<String, MutableList<FallbackBinding>>()
    private val bindingsByTarget = HashMap<String, List<FallbackBinding>>()
    private val xmltvClaimantsByKey = HashMap<String, MutableSet<String>>()
    private val xmltvCountryByClaimantKey = HashMap<Pair<String, String>, String?>()
    private val xmltvDeclaredCountryById = HashMap<String, String?>()
    private val tier2GrantByTarget = HashMap<String, String>()

    val hasAliasesOrFallbacks: Boolean
        get() = displayNameToTvgIdLower.isNotEmpty() || targetsByFallbackKey.isNotEmpty()

    var isFinalized: Boolean = false
        private set

    init {
        for (id in activeTvgIdsLower) {
            aliasMap[id] = mutableListOf(id)
        }
        val representedTargets = HashSet<String>(fallbackTargets.size + activeTvgIdsLower.size)
        for (target in fallbackTargets) {
            if (target.tvgIdLower.isNotBlank() && representedTargets.add(target.tvgIdLower)) {
                registerFallbackTarget(target)
            }
        }
        for (id in activeTvgIdsLower) {
            if (id.isNotBlank() && !id.startsWith("dialbird-name:") && representedTargets.add(id)) {
                registerFallbackTarget(XmltvFallbackTarget(tvgIdLower = id, rawTvgId = id))
            }
        }
    }

    private fun registerFallbackTarget(target: XmltvFallbackTarget) {
        val groupCountry = CountryChannelFilter.detectFromGroup(target.rawGroup)
        val hasRealTvgId = !target.tvgIdLower.startsWith("dialbird-name:") &&
            !target.rawTvgId.startsWith("dialbird-name:", ignoreCase = true) &&
            (target.rawTvgId.isNotBlank() || target.tvgIdLower.isNotBlank())
        val rawIdSource = target.rawTvgId.ifBlank { target.tvgIdLower }
        val idNorm = if (hasRealTvgId) SmartChannelMapper.normalizeEpgIdentity(rawIdSource, groupCountry) else null
        val tvgNameNorm = if (target.tvgName.isNotBlank()) {
            SmartChannelMapper.normalizeEpgIdentity(target.tvgName, idNorm?.countryCode ?: groupCountry)
        } else {
            null
        }
        val titleNorm = if (target.title.isNotBlank()) {
            SmartChannelMapper.normalizeEpgIdentity(target.title, idNorm?.countryCode ?: tvgNameNorm?.countryCode ?: groupCountry)
        } else {
            null
        }
        val targetCountry = idNorm?.countryCode ?: tvgNameNorm?.countryCode ?: titleNorm?.countryCode ?: groupCountry

        val bestRankByKey = LinkedHashMap<String, Int>(6)
        fun recordKey(key: String?, rank: Int) {
            if (key.isNullOrEmpty()) return
            val prev = bestRankByKey[key]
            if (prev == null || rank < prev) bestRankByKey[key] = rank
        }
        recordKey(idNorm?.qualifiedKey, 1)
        recordKey(idNorm?.baseKey, 2)
        recordKey(tvgNameNorm?.qualifiedKey, 3)
        recordKey(titleNorm?.qualifiedKey, 3)
        recordKey(tvgNameNorm?.baseKey, 4)
        recordKey(titleNorm?.baseKey, 4)
        if (bestRankByKey.isEmpty()) return

        val list = bestRankByKey.entries
            .sortedBy { it.value }
            .map { (key, rank) ->
                FallbackBinding(
                    targetTvgIdLower = target.tvgIdLower,
                    key = key,
                    rank = rank,
                    targetCountry = targetCountry,
                )
            }
        bindingsByTarget[target.tvgIdLower] = list
        for (binding in list) {
            targetsByFallbackKey.getOrPut(binding.key) { ArrayList(2) }.add(binding)
        }
    }

    /** Records a `<channel id>`; after finalization a newly declared id revokes aliases that pointed at it. */
    fun declareChannel(idLower: String) {
        if (idLower.isEmpty()) return
        val newlyDeclared = declaredChannelIds.add(idLower)
        if (isFinalized && newlyDeclared) {
            revokeTarget(idLower)
        }
        if (targetsByFallbackKey.isNotEmpty() && newlyDeclared) {
            val idNorm = SmartChannelMapper.normalizeEpgIdentity(idLower)
            xmltvDeclaredCountryById[idLower] = idNorm?.countryCode
            if (idNorm != null) {
                val affected = LinkedHashSet<String>()
                recordXmltvFallbackIdentity(idLower, idNorm, affected)
                if (isFinalized && affected.isNotEmpty()) {
                    for (t in affected) reconcileFallbackTarget(t)
                }
            }
        }
    }

    /** Records one `<display-name>` of channel [channelIdLower]; resolves it immediately once finalized. */
    fun addDisplayName(channelIdLower: String, displayName: String) {
        if (channelIdLower.isEmpty()) return
        if (displayNameToTvgIdLower.isNotEmpty()) {
            val normDisp = SmartChannelMapper.normalizeSearchBlob(displayName)
            val mappedId = displayNameToTvgIdLower[normDisp]
            if (mappedId != null && mappedId != channelIdLower && channelIdLower !in activeTvgIdsLower) {
                candidateAliasesByXmltvId.getOrPut(channelIdLower) { LinkedHashSet() }.add(mappedId)
                val claimants = claimantsByTarget.getOrPut(mappedId) { HashSet() }
                claimants.add(channelIdLower)
                if (isFinalized) {
                    if (claimants.size > 1) {
                        // Ambiguous display name: same outcome as channels-first (no alias for anyone).
                        revokeTarget(mappedId)
                    } else {
                        val fallbackOwner = fallbackOwnerByTarget[mappedId]
                        if (mappedId !in declaredChannelIds && (fallbackOwner == null || fallbackOwner == channelIdLower)) {
                            revokeTier2Target(mappedId)
                            tier1GrantedTargets.add(mappedId)
                            grant(channelIdLower, mappedId)
                        }
                    }
                }
            }
        }
        if (targetsByFallbackKey.isNotEmpty()) {
            val xmlIdCountry = xmltvDeclaredCountryById[channelIdLower]
            val dispNorm = SmartChannelMapper.normalizeEpgIdentity(displayName, fallbackCountry = xmlIdCountry)
            if (dispNorm != null) {
                val affected = LinkedHashSet<String>()
                recordXmltvFallbackIdentity(channelIdLower, dispNorm, affected)
                if (isFinalized && affected.isNotEmpty()) {
                    for (t in affected) reconcileFallbackTarget(t)
                }
            }
        }
    }

    private fun recordXmltvFallbackIdentity(
        xmltvIdLower: String,
        identity: com.dialbird.app.data.mapping.NormalizedEpgIdentity,
        affectedTargetsOut: MutableSet<String>,
    ) {
        fun recordKey(key: String?) {
            if (key.isNullOrEmpty()) return
            val bindings = targetsByFallbackKey[key] ?: return
            val claimants = xmltvClaimantsByKey.getOrPut(key) { HashSet(2) }
            claimants.add(xmltvIdLower)
            val pair = xmltvIdLower to key
            val existingCountry = xmltvCountryByClaimantKey[pair]
            if (existingCountry == null && identity.countryCode != null) {
                xmltvCountryByClaimantKey[pair] = identity.countryCode
            } else if (!xmltvCountryByClaimantKey.containsKey(pair)) {
                xmltvCountryByClaimantKey[pair] = identity.countryCode
            }
            for (b in bindings) affectedTargetsOut.add(b.targetTvgIdLower)
        }
        recordKey(identity.qualifiedKey)
        recordKey(identity.baseKey)
    }

    /** Grants every unambiguous alias collected so far. Idempotent; called at the first `<programme>`. */
    fun finalizeAliases() {
        if (isFinalized) return
        isFinalized = true
        for ((xmltvId, targets) in candidateAliasesByXmltvId) {
            for (target in targets) {
                if (target !in declaredChannelIds && claimantsByTarget[target]?.size == 1) {
                    tier1GrantedTargets.add(target)
                    grant(xmltvId, target)
                }
            }
        }
        if (bindingsByTarget.isNotEmpty()) {
            for (target in bindingsByTarget.keys) {
                reconcileFallbackTarget(target)
            }
        }
    }

    private fun reconcileFallbackTarget(targetTvgIdLower: String) {
        if (targetTvgIdLower in declaredChannelIds || targetTvgIdLower in tier1GrantedTargets) {
            revokeTier2Target(targetTvgIdLower)
            return
        }
        val existingFallbackOwner = fallbackOwnerByTarget[targetTvgIdLower]
        val bindings = bindingsByTarget[targetTvgIdLower] ?: return

        var i = 0
        while (i < bindings.size) {
            val rank = bindings[i].rank
            val candidates = LinkedHashSet<String>(2)
            while (i < bindings.size && bindings[i].rank == rank) {
                val b = bindings[i]
                i++
                val claimants = xmltvClaimantsByKey[b.key] ?: continue
                if (claimants.size != 1) continue
                val xmltvId = claimants.first()
                if (xmltvId == targetTvgIdLower) continue
                val xmlCountry = xmltvCountryByClaimantKey[xmltvId to b.key]
                if (xmlCountry != null && b.targetCountry != null && xmlCountry != b.targetCountry) continue
                candidates.add(xmltvId)
            }
            if (candidates.size == 1) {
                val winner = candidates.first()
                if (existingFallbackOwner != null && existingFallbackOwner != winner) return
                val prev = tier2GrantByTarget[targetTvgIdLower]
                if (prev != winner) {
                    revokeTier2Target(targetTvgIdLower)
                    tier2GrantByTarget[targetTvgIdLower] = winner
                    grant(winner, targetTvgIdLower)
                }
                return
            }
            if (candidates.size > 1) {
                revokeTier2Target(targetTvgIdLower)
                return
            }
        }
        revokeTier2Target(targetTvgIdLower)
    }

    /** Alias targets granted for a declared XMLTV id (or the id itself when it is a playlist tvg-id). */
    fun aliasTargets(xmltvIdLower: String): List<String>? = aliasMap[xmltvIdLower]?.takeIf { it.isNotEmpty() }

    /**
     * Targets for a programme's `channel` attribute: a granted alias, else (for undeclared ids)
     * a programme that references its channel by display name or normalized fallback, owned by the first such id.
     */
    fun targetsForProgramme(chAttrLower: String): List<String>? {
        aliasTargets(chAttrLower)?.let { return it }
        if (chAttrLower.isEmpty() || chAttrLower in declaredChannelIds) return null
        val candTarget = displayNameToTvgIdLower[chAttrLower]
            ?: displayNameToTvgIdLower[SmartChannelMapper.normalizeSearchBlob(chAttrLower)]
        if (candTarget != null) {
            val owner = fallbackOwnerByTarget[candTarget]
            if (owner == chAttrLower) return listOf(candTarget)
            if (owner == null && claimantsByTarget[candTarget].isNullOrEmpty()) {
                revokeTier2Target(candTarget)
                fallbackOwnerByTarget[candTarget] = chAttrLower
                return listOf(candTarget)
            }
            return null
        }
        if (targetsByFallbackKey.isEmpty()) return null
        val chNorm = SmartChannelMapper.normalizeEpgIdentity(chAttrLower) ?: return null
        val matched = ArrayList<String>(2)
        val seen = HashSet<String>(4)
        for (key in listOfNotNull(chNorm.qualifiedKey, chNorm.baseKey)) {
            val bindings = targetsByFallbackKey[key] ?: continue
            for (b in bindings) {
                val t = b.targetTvgIdLower
                if (!seen.add(t)) continue
                if (t in declaredChannelIds || t in tier1GrantedTargets || t in tier2GrantByTarget) continue
                if (chNorm.countryCode != null && b.targetCountry != null && chNorm.countryCode != b.targetCountry) continue
                if (!claimantsByTarget[t].isNullOrEmpty()) continue
                val owner = fallbackOwnerByTarget[t]
                if (owner == chAttrLower) {
                    matched.add(t)
                } else if (owner == null) {
                    fallbackOwnerByTarget[t] = chAttrLower
                    matched.add(t)
                }
            }
            if (matched.isNotEmpty()) break
        }
        return matched.takeIf { it.isNotEmpty() }
    }

    /** True when an unresolved programme channel id could still gain an alias from a later `<channel>`. */
    fun mayResolveLater(chAttrLower: String): Boolean =
        chAttrLower.isNotEmpty() &&
            hasAliasesOrFallbacks &&
            chAttrLower !in declaredChannelIds &&
            chAttrLower !in activeTvgIdsLower

    private fun grant(xmltvId: String, target: String) {
        val list = aliasMap.getOrPut(xmltvId) { mutableListOf() }
        if (target !in list) list.add(target)
    }

    private fun revokeTier2Target(target: String) {
        val prevXmltvId = tier2GrantByTarget.remove(target) ?: return
        aliasMap[prevXmltvId]?.remove(target)
    }

    private fun revokeTarget(target: String) {
        tier1GrantedTargets.remove(target)
        val claimants = claimantsByTarget[target]
        if (claimants != null) {
            for (claimant in claimants) {
                // Claimants are never playlist tvg-ids themselves, so this never touches a self mapping.
                aliasMap[claimant]?.remove(target)
            }
        }
        revokeTier2Target(target)
    }
}

/**
 * Bounded holding area for in-window programmes whose `channel` id has not been declared yet.
 * Limits both the entry count and the retained text so a feed with many orphan programmes keeps
 * the parser's constant-memory profile.
 */
internal class PendingProgrammeBuffer(
    private val maxEntries: Int = 2_000,
    private val maxChars: Int = 2_000_000,
) {
    private val byChannel = HashMap<String, MutableList<EpgProgramEntity>>()
    private var entries = 0
    private var chars = 0

    fun isFull(): Boolean = entries >= maxEntries || chars >= maxChars

    /** Holds [template] for [channelIdLower]; returns false (caller counts it skipped) when full. */
    fun add(channelIdLower: String, template: EpgProgramEntity): Boolean {
        val size = weight(template)
        if (entries + 1 > maxEntries || chars + size > maxChars) return false
        byChannel.getOrPut(channelIdLower) { ArrayList() }.add(template)
        entries++
        chars += size
        return true
    }

    /** Removes and returns everything held for [channelIdLower], or null when nothing is held. */
    fun drain(channelIdLower: String): List<EpgProgramEntity>? {
        val held = byChannel.remove(channelIdLower) ?: return null
        entries -= held.size
        for (p in held) chars -= weight(p)
        return held
    }

    /** Drops everything still held and returns how many programmes were dropped. */
    fun clearAndCount(): Int {
        val n = entries
        byChannel.clear()
        entries = 0
        chars = 0
        return n
    }

    private fun weight(p: EpgProgramEntity): Int =
        p.title.length + p.subtitle.length + p.description.length + p.category.length +
            p.iconUrl.length + p.normBlob.length
}
