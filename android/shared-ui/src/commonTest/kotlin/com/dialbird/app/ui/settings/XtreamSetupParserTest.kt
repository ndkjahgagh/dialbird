package com.dialbird.app.ui.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XtreamSetupParserTest {
    private val link = "https://tv.example.invalid/get.php?username=sample&password=fake"

    @Test
    fun importsInlineMarkdownOnlyWhenTheDisplayedAndLinkedOrdersAgree() {
        val server = "https://tv.example.invalid"
        val target = link.replace("&", "\\&")
        val order = """**Username**\*: sample  **Password**\*: fake   **URL**\*: [$server]($server) M3U URL: [$link]($target)"""
        val setup = assertNotNull(parseXtreamSetup(order))
        assertEquals(server, setup.server)
        assertEquals("sample", setup.username)
        assertEquals("fake", setup.password)
        assertNull(parseXtreamSetup(order.replace("($server)", "(https://other.example.invalid)")))
        assertNull(parseXtreamSetup(order.replace(target, target.replace("fake", "other"))))
        assertNull(parseXtreamSetup(order.replace("fake   **URL", "other   **URL")))
        assertNull(parseXtreamSetup(order.replace("[$link]($target)", "[$link](invalid)")))
        assertNull(parseXtreamSetup(order + "\nUsername: another"))
    }

    @Test
    fun checksM3uAfterEncodedSpaceAndKeepsBackup() {
        val order = """
            👤 Username: sample\
            🔑 Password: fake\
            🌐 URL: https\://tv.example.invalid\
            &#x20;👉M3U URL: $link\
            👉Backup dns : http\://backup.example.invalid:80\
        """.trimIndent()
        assertEquals("http://backup.example.invalid", assertNotNull(parseXtreamSetup(order)).backup)
        assertNull(parseXtreamSetup(order.replace("password=fake", "password=conflict")))
    }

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

    @Test
    fun acceptsPlayerApiPhpWithCredentialsAndPrefixWhileRejectingBackups() {
        val playerApi = "https://tv.example.invalid:8443/iptv/player_api.php?username=sample&password=fake"
        val setup = assertNotNull(parseXtreamSetup(playerApi))
        assertEquals("https://tv.example.invalid:8443/iptv", setup.server)
        assertEquals("sample", setup.username)
        assertEquals("fake", setup.password)
        assertEquals("", setup.backup)

        val labeled = assertNotNull(
            parseXtreamSetup(
                """
                URL: https://tv.example.invalid:8443/iptv
                M3U URL: $playerApi
                Backup Server: https://spare.example.invalid:8443/iptv/player_api.php
                """.trimIndent(),
            ),
        )
        assertEquals("https://tv.example.invalid:8443/iptv", labeled.server)
        assertEquals("https://spare.example.invalid:8443/iptv", labeled.backup)

        // Credential-bearing player_api.php in Backup DNS must still be rejected.
        assertNull(parseXtreamSetup("$playerApi\nBackup DNS: $playerApi"))
        // Unrelated PHP paths must still be rejected.
        assertNull(parseXtreamSetup(playerApi.replace("player_api.php", "other.php")))
    }

    @Test
    fun acceptsPublicIpv6EndpointsAndRejectsBlockedIpv6Addresses() {
        val v6Link = "https://[2606:4700:4700::1111]:8443/iptv/player_api.php?username=REDACTED&password=REDACTED"
        val setup = assertNotNull(
            parseXtreamSetup("$v6Link\nBackup DNS: https://[2606:4700:4700::1001]:8443/iptv"),
        )
        assertEquals("https://[2606:4700:4700::1111]:8443/iptv", setup.server)
        assertEquals("REDACTED", setup.username)
        assertEquals("REDACTED", setup.password)
        assertEquals("https://[2606:4700:4700::1001]:8443/iptv", setup.backup)

        for (blockedHost in listOf(
            "[::1]",
            "[fe80::1]",
            "[ff02::1]",
            "[fd00:ec2::254]",
            "[::ffff:127.0.0.1]",
        )) {
            assertNull(
                parseXtreamSetup("https://$blockedHost:8443/get.php?username=REDACTED&password=REDACTED"),
                "Expected blocked IPv6 endpoint $blockedHost to be rejected",
            )
            assertNull(
                parseXtreamSetup("$link\nBackup DNS: https://$blockedHost:8443"),
                "Expected blocked IPv6 backup $blockedHost to be rejected",
            )
        }
    }

    @Test
    fun parsesFormatsAndDeduplicatesXtreamMirrorInputs() {
        assertEquals(emptyList(), parseXtreamMirrorInputs("   , ; \n\t "))
        assertEquals(
            listOf(
                "https://m1.example.invalid",
                "https://m2.example.invalid:8443/iptv",
                "https://[2606:4700:4700::1111]:8443",
            ),
            parseXtreamMirrorInputs(
                "https://m1.example.invalid/player_api.php, " +
                    "https://m2.example.invalid:8443/iptv/get.php;\n" +
                    "https://m1.example.invalid/\t" +
                    "https://[2606:4700:4700::1111]:8443/xmltv.php",
            ),
        )
        // Commas inside a path segment are preserved when not followed by a URL scheme.
        assertEquals(
            listOf("https://m1.example.invalid/a,b", "https://m2.example.invalid"),
            parseXtreamMirrorInputs("https://m1.example.invalid/a,b,https://m2.example.invalid"),
        )
        assertEquals(
            "https://m1.example.invalid, https://m2.example.invalid",
            formatXtreamMirrorInputs(
                backupUrl = "https://m1.example.invalid/",
                fallbackUrls = listOf("https://m1.example.invalid/get.php", "https://m2.example.invalid/player_api.php"),
            ),
        )
        assertEquals(
            listOf("https://m2.example.invalid"),
            resolveCleanXtreamMirrorsForSave(
                rawMirrors = "https://primary.example.invalid/player_api.php, https://m2.example.invalid/",
                primaryBaseUrl = "https://primary.example.invalid/",
            ),
        )
        assertTrue(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = false,
                savedPrimaryUrl = "https://old.example.invalid/",
                savedUsername = "u1",
                savedPassword = "p1",
                nextPrimaryUrl = "https://new.example.invalid",
                nextUsername = "u1",
                nextPassword = "p1",
            ),
        )
        assertFalse(
            shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = true,
                xtreamMirrorsEditedByUser = true,
                savedPrimaryUrl = "https://old.example.invalid/",
                savedUsername = "u1",
                savedPassword = "p1",
                nextPrimaryUrl = "https://new.example.invalid",
                nextUsername = "u1",
                nextPassword = "p1",
            ),
        )
    }

    @Test
    fun parsesAllFiveRealWorldResellerFormatsWithoutLeakingSecrets() {
        // Format 1: Account + Private domain URL (with parenthetical note) + Alternate URLs + duplicate https://https:// typo.
        val fmt1 = """
            Account: sample1
            Password: fake1
            Remark:
            Private domain URL: https://primary.example.invalid (avoid sharing with others please)
            Alternate private domain URL: http://alt1.example.invalid
            Alternate URL: https://alt2.example.invalid
            Alternate URL: https://https://alt3.example.invalid
        """.trimIndent()
        val s1 = assertNotNull(parseXtreamSetup(fmt1))
        assertEquals("https://primary.example.invalid", s1.server)
        assertEquals("sample1", s1.username)
        assertEquals("fake1", s1.password)
        assertEquals("http://alt1.example.invalid", s1.backup)
        assertEquals(listOf("https://alt2.example.invalid", "https://alt3.example.invalid"), s1.fallbacks)

        // Format 2: Asterisk-suffixed labels + matching M3U URL.
        val fmt2 = """
             Username*: sample2
             Password*: fake2

             URL*: http://p2.example.invalid
            M3U URL: http://p2.example.invalid/get.php?username=sample2&password=fake2&type=m3u_plus&output=ts
        """.trimIndent()
        val s2 = assertNotNull(parseXtreamSetup(fmt2))
        assertEquals("http://p2.example.invalid", s2.server)
        assertEquals("sample2", s2.username)
        assertEquals("fake2", s2.password)
        assertEquals("", s2.backup)
        assertEquals(emptyList(), s2.fallbacks)

        // Format 3: Semicolon-delimited inline header + XTREM CODE section + LINK 1..5 + Additional Information prose.
        val fmt3 = """
            Username:sample3;Password:fake3;Host/Url:XTREM CODE :
            Username: sample3
            Password: fake3

            Host URL :
            LINK 1 : http://l1.example.invalid
            LINK 2 : http://l2.example.invalid
            LINK 3 : http://l3.example.invalid
            LINK 4 : http://l4.example.invalid
            LINK 5 : http://l5.example.invalid;Additional Information:
            Setup tutorial mentioning Password: ignored and https://ignored.example.invalid
        """.trimIndent()
        val s3 = assertNotNull(parseXtreamSetup(fmt3))
        assertEquals("http://l1.example.invalid", s3.server)
        assertEquals("sample3", s3.username)
        assertEquals("fake3", s3.password)
        assertEquals("http://l2.example.invalid", s3.backup)
        assertEquals(
            listOf("http://l3.example.invalid", "http://l4.example.invalid", "http://l5.example.invalid"),
            s3.fallbacks,
        )

        // Format 4: Single-line semicolon-delimited inline with trailing Additional Information.
        val fmt4 = "Username:sample4;Password:fake4;Host/Url:http://p4.example.invalid;Additional Information:Use any player. Server: http://ignored.example.invalid"
        val s4 = assertNotNull(parseXtreamSetup(fmt4))
        assertEquals("http://p4.example.invalid", s4.server)
        assertEquals("sample4", s4.username)
        assertEquals("fake4", s4.password)
        assertEquals("", s4.backup)

        // Format 5: Emoji-prefixed VPN-only vs WITHOUT VPN mirrors — no-VPN hosts MUST be prioritized first.
        val fmt5 = """
            Username:sample5;Password:fake5;Host/Url:Premium URLs
            🔥 URL work only with VPN :http://vpn1.example.invalid
            🔥 URL work only with VPN :http://vpn2.example.invalid
            ✅ URL WITHOUT VPN: http://direct1.example.invalid
            ✅ URL WITHOUT VPN: http://direct2.example.invalid
            ✅ URL WITHOUT VPN: http://direct3.example.invalid;Additional Information:Thank you!
        """.trimIndent()
        val s5 = assertNotNull(parseXtreamSetup(fmt5))
        assertEquals("http://direct1.example.invalid", s5.server)
        assertEquals("sample5", s5.username)
        assertEquals("fake5", s5.password)
        assertEquals("http://direct2.example.invalid", s5.backup)
        assertEquals(
            listOf(
                "http://direct3.example.invalid",
                "http://vpn1.example.invalid",
                "http://vpn2.example.invalid",
            ),
            s5.fallbacks,
        )

        // Mixed duplicate scheme must still be rejected.
        assertNull(parseXtreamSetup("Account: sample\nPassword: fake\nPrivate domain URL: http://https://bad.example.invalid"))
    }
}
