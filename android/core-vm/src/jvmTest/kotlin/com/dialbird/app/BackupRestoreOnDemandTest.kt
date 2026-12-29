package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupRestoreOnDemandTest {
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        val body = if (url.queryParameter("action") == "get_vod_categories") {
            """[{"category_id":"c1","category_name":"${url.host}","parent_id":0}]"""
        } else {
            "[]"
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    @AfterTest
    fun tearDown() {
        http.shutdownForTest()
    }

    private val source = PlaylistSourceEntity(
        id = "s1", name = "Provider", sourceType = SourceType.XTREAM.name, enabled = true,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
    )

    private fun account(host: String) =
        SourceSecrets(xtreamBaseUrl = "https://$host", xtreamUsername = "u", xtreamPassword = "p")

    @Test
    fun restoringAnotherProviderUnderTheSameSourceDropsTheOldOnDemandCatalogue() =
        runIsolatedStoreTest(httpClient = IptvHttpClient(http)) { store, db, _, _, secrets, _ ->
            val modules = EnabledAppModules(iptvLive = true, iptvVod = true)
            db.playlistSourceDao().upsert(source)
            secrets.setSecrets("s1", account("old.example.com"))
            store.uiStateAccess.update {
                it.copy(
                    sources = listOf(source), enabledModules = modules, modulesConfigured = true, iptvVodEnabled = true,
                )
            }
            fun categories() = store.uiState.value.iptvVod.categories.map { it.name }

            store.vod.selectIptvVodSource("s1")
            assertTrue(awaitCondition(10_000L) { categories() == listOf("old.example.com") })

            val peer = InMemorySecretStore().apply { setSecrets("s1", account("new.example.com")) }
            store.importBackupJson(
                ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
                    sources = listOf(source), secretProvider = peer, favoriteIds = emptyList(), groupPrefs = emptyList(),
                    myTeams = emptyList(), settings = BackupPlaybackSettings(enabledModules = modules, iptvVodEnabled = true),
                    includeCredentials = true,
                ), "test-only"),
                passphrase = "test-only",
            )
            assertEquals("https://new.example.com", secrets.getSecrets("s1").xtreamBaseUrl)
            assertFalse("old.example.com" in categories(), "the old provider's catalogue is still on screen")

            assertTrue(awaitCondition(10_000L) { store.uiState.value.vodCapableSources.any { it.id == "s1" } })
            store.vod.selectIptvVodSource("s1")
            assertTrue(awaitCondition(10_000L) { categories().isNotEmpty() })
            assertEquals(listOf("new.example.com"), categories())
        }
}
