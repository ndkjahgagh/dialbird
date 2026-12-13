package com.dialbird.app.ui.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class XtreamSetupParserTest {
    private val link = "https://tv.example.invalid/get.php?username=sample&password=fake"

    @Test
    fun handlesDecoratedOrderAndEscapedMarkdown() {
        val order = """
            📺 Order details
            👤 Username: example\
            🔐 Password: fake\
            🌐 URL: http\://tv.example.invalid:80\
            📡 M3U URL: http\://tv.example.invalid:80/get.php?username=example&password=fake&type=m3u_plus&output=mpegts\
            Backup dns : http://spare.example.invalid:80
        """.trimIndent()
        val setup = assertNotNull(parseXtreamSetup(order))
        assertEquals("http://tv.example.invalid", setup.server)
        assertEquals("example", setup.username)
        assertEquals("fake", setup.password)
        assertEquals("http://spare.example.invalid", setup.backup)
        assertEquals("XtreamSetup([redacted])", setup.toString())
    }

    @Test
    fun decodesOnlyQueryCredentialsOnceAndPreservesServerPrefix() {
        val setup = assertNotNull(parseXtreamSetup(
            "https://TV.example.invalid:8443/iptv/get.php?password=a%2Bb%26%2521&username=name%40example.invalid",
        ))
        assertEquals("https://tv.example.invalid:8443/iptv", setup.server)
        assertEquals("name@example.invalid", setup.username)
        assertEquals("a+b&%21", setup.password)
        assertEquals("", setup.backup)
    }

    @Test
    fun acceptsLabeledFieldsWithoutLinkAndOmitsRedundantBackup() {
        val setup = assertNotNull(parseXtreamSetup(
            "Server: https://tv.example.invalid/\r\nUSERNAME: sample\r\nPassword: a+b:c%21\r\nBackup DNS: https://tv.example.invalid:443",
        ))
        assertEquals("https://tv.example.invalid", setup.server)
        assertEquals("a+b:c%21", setup.password)
        assertEquals("", setup.backup)
    }

    @Test
    fun preservesLiteralBackslashesAndRejectsAmbiguousPasswordPadding() {
        val start = "Server: https://tv.example.invalid\nUsername: sample\nPassword: "
        assertEquals("fake\\", assertNotNull(parseXtreamSetup(start + "fake\\\nFooter: note\\")).password)
        assertEquals("fake\\", assertNotNull(parseXtreamSetup(link + "%5C")).password)
        assertNull(parseXtreamSetup(start + "fake "))
        assertNull(parseXtreamSetup(start + " fake"))
    }

    @Test
    fun stripsOnlyTheRepeatedMarkdownBreak() {
        val order = "Username: sample\\\nPassword: fake\\\\\nServer: https\\://tv.example.invalid"
        assertEquals("fake\\", assertNotNull(parseXtreamSetup(order)).password)
    }

    @Test
    fun refusesToCombineConflictingAccountsOrServers() {
        for (extra in listOf(
            "Username: other", "Password: other", "URL: https://other.example.invalid",
            "M3U URL: $link&username=other", "$link&password=other",
            "Backup DNS: https://a.example.invalid\nBackup DNS: https://b.example.invalid",
        )) assertNull(parseXtreamSetup("$link\n$extra"))
    }

    @Test
    fun rejectsIncompleteAndMalformedInput() {
        for (input in listOf(
            "", "Username: sample\nPassword: fake", "https://tv.example.invalid/get.php?username=sample",
            link.replace("fake", ""), link.replace("fake", "%0A"), link.replace("get.php", "other.php"),
            "$link#fragment", "$link&username=sample", "$link\nM3U URL: invalid", "$link\n" + "x".repeat(16_384),
        )) assertNull(parseXtreamSetup(input))
    }

    @Test
    fun rejectsMediaLoginsInBothVisibleAddressesButAllowsPrefixes() {
        val fields = "Username: sample\nPassword: fake"
        val primary = "https://tv.example.invalid/iptv"
        val backup = "https://spare.example.invalid/iptv"
        val media = "/live/sample/fake/123.ts"
        assertNull(parseXtreamSetup("$fields\nServer: $primary$media"))
        assertNull(parseXtreamSetup("$fields\nServer: $primary\nBackup DNS: $backup$media"))
        val setup = assertNotNull(parseXtreamSetup("$fields\nServer: $primary\nBackup DNS: $backup"))
        assertEquals(primary, setup.server)
        assertEquals(backup, setup.backup)
    }

    @Test
    fun rejectsUnsafeEndpointsAndCredentialBearingBackups() {
        for (input in listOf(
            link.replace("tv.example.invalid", "127.0.0.1"), link.replace("tv.", "user:pass@tv."),
            "$link\nBackup DNS: http://localhost", "$link\nBackup DNS: $link",
            "$link\nBackup DNS: https://one.example.invalid,https://two.example.invalid",
        )) assertNull(parseXtreamSetup(input))
    }
}
