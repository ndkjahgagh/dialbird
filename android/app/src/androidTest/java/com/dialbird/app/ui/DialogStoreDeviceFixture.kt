package com.dialbird.app.ui

import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule as createQueuedAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.StorePlatformHost
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.rules.ExternalResource

/** Real Room publication, isolated preferences, no Android alarm service or network provider. */
@OptIn(ExperimentalTestApi::class)
abstract class DialogStoreDeviceFixture(queuePlaybackEffects: Boolean = false) {
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val originalLocales = LocaleList.getDefault()
    private val stores = mutableListOf<DialbirdStore>()
    protected lateinit var database: DialbirdDatabase

    @get:Rule(order = 0)
    val releaseAfterComposition = object : ExternalResource() {
        override fun after() {
            try {
                instrumentation.runOnMainSync { stores.forEach { it.onCleared() } }
                runBlocking { stores.forEach { it.parentScope.coroutineContext[Job]?.cancelAndJoin() } }
            } finally {
                LocaleList.setDefault(originalLocales)
                if (::database.isInitialized) database.close()
            }
        }
    }

    // URI resolution finishes on an IO worker. Queue its continuation on the
    // test clock before Compose touches a view. The other forms exercise
    // synchronous focus requests and Android keyboard events.
    @get:Rule(order = 1)
    val compose = if (queuePlaybackEffects) {
        createQueuedAndroidComposeRule<ComponentActivity>()
    } else {
        createAndroidComposeRule<ComponentActivity>()
    }

    protected fun seed(groups: Int, stations: Int = 1) {
        LocaleList.setDefault(LocaleList(Locale.ENGLISH))
        val source = PlaylistSourceEntity(
            id = "fixture", name = "Offline fixture", sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, maxConnections = 2,
        )
        val channels = List(groups * stations) { i ->
            val group = "Station area " + (i / stations).toString().padStart(2, '0')
            ChannelEntity(
                channelId = "station-$i", sourceId = source.id, title = "Station $i",
                rawGroup = group, bucket = group, visibility = "visible",
                streamRef = "https://example.invalid/$i.ts",
            )
        }
        database = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, DialbirdDatabase::class.java).build()
        runBlocking {
            database.playlistSourceDao().upsert(source)
            database.channelDao().insertBatch(channels)
        }
    }

    protected fun loadStore(tv: Boolean, visible: Int, dvr: DvrPlatform? = null): DialbirdStore {
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
        }
        ModuleGatingPolicy.persistModules(
            prefs, EnabledAppModules(iptvLive = true, dvrRecordings = true, sportsHub = false),
            configured = true,
        )
        val playback = object : PlaybackEngine {
            override val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            override fun acquireSlot(slotId: Int): Nothing = error("Dialog unexpectedly opened playback")
            override fun releaseSlot(slotId: Int) = Unit
            override fun supportsSoftwareVideoDecoder() = false
            override fun recommendedMaxMultiViewSlots() = 2
        }
        val client = IptvHttpClient(OkHttpClient.Builder().addInterceptor {
            throw IOException("No external requests in dialog tests")
        }.build())
        val store = compose.runOnUiThread {
            DialbirdStore(
                parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                prefs = prefs, dbProvider = { database }, playbackEngine = playback,
                storePlatform = object : StorePlatformHost { override fun isTvDevice() = tv },
                httpClient = client, dvrPlatform = dvr,
                espnFetcher = EspnFetcher { _, _, _, _, _ ->
                    EspnFetchSnapshot(
                        scoreboardEventsByLeague = emptyMap(), teamSchedules = emptyMap(),
                        allEvents = emptyList(), scoresStale = false, lastSuccessEpochSec = 0.0,
                    )
                },
            ).also { stores += it }
        }
        runBlocking {
            withTimeout(15_000L) {
                store.uiState.first { it.hasLoadedCatalog && it.visibleChannels.size == visible }
            }
        }
        return store
    }

    protected fun mount(tv: Boolean, fontScale: Float, content: @Composable () -> Unit) {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.Locales(androidx.compose.ui.text.intl.LocaleList("en-US")),
            ) {
                CompositionLocalProvider(
                    LocalIsTvDevice provides tv,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost { content() }
                    }
                }
            }
        }
    }
}
