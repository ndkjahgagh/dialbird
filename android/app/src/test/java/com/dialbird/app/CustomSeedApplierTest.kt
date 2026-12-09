package com.dialbird.app

import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomSeedApplierTest {

    @Test
    fun parseSeedJsonHandlesMultiHostXtreamAndM3uAndRejectsInvalidPayloads() {
        assertNull(CustomSeedImporter.parseSeedJson(""))
        assertNull(CustomSeedImporter.parseSeedJson("""{"seedId":"s1","sources":[]}"""))
        assertNull(CustomSeedImporter.parseSeedJson("""{"seedId":"","sources":[{"id":"a","name":"A"}]}"""))

        val payload = CustomSeedImporter.parseSeedJson(
            """
            {
              "seedId": "seed-v1",
              "replaceExisting": true,
              "sources": [
                {
                  "id": "src_test__staging",
                  "name": "Ignored Reserved",
                  "sourceType": "XTREAM"
                },
                {
                  "id": "src_xt",
                  "name": "Alpha XC",
                  "sourceType": "XTREAM",
                  "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                  "priority": 10,
                  "xtreamBaseUrl": "http://primary.example.com/",
                  "xtreamBackupBaseUrl": "http://backup.example.com/",
                  "xtreamFallbackBaseUrls": [
                    "http://fallback1.example.com/",
                    "http://backup.example.com",
                    "http://fallback2.example.com/"
                  ],
                  "xtreamUsername": "demoUser",
                  "xtreamPassword": "demoPass"
                },
                {
                  "id": "src_m3u",
                  "name": "Beta M3U",
                  "sourceType": "M3U_PLAYLIST",
                  "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                  "priority": 20,
                  "playlistUrl": "https://cdn.example.com/list.m3u"
                }
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(payload)
        assertEquals("seed-v1", payload!!.seedId)
        assertTrue(payload.replaceExisting)
        assertEquals(2, payload.entries.size)

        val xt = payload.entries[0]
        assertEquals("src_xt", xt.entity.id)
        assertEquals(SourceType.XTREAM.name, xt.entity.sourceType)
        assertEquals(ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, xt.entity.classificationMode)
        assertEquals(10, xt.entity.priority)
        assertEquals("http://primary.example.com/", xt.secrets.xtreamBaseUrl)
        assertEquals(listOf("http://fallback1.example.com", "http://fallback2.example.com"), xt.secrets.xtreamFallbackBaseUrls)

        val m3u = payload.entries[1]
        assertEquals(SourceType.M3U_PLAYLIST.name, m3u.entity.sourceType)
        assertEquals("https://cdn.example.com/list.m3u", m3u.secrets.playlistUrl)
        assertTrue(m3u.secrets.xtreamFallbackBaseUrls.isEmpty())
    }
}
