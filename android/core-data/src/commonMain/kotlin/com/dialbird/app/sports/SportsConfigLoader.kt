package com.dialbird.app.sports


import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.platformIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

class SportsConfigLoader(
    private val rawConfigProvider: (() -> String?)? = null,
    private val prefs: PreferencesStore? = null,
    private val seedVersion: Int = 1,
    private val onDecodeFailure: ((Throwable) -> Unit)? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeConfigBundle(raw: String): SportsConfigBundle =
        json.decodeFromString<SportsConfigBundle>(raw)

    @Volatile
    private var loadProblemReported = false

    @Volatile
    private var cachedBundle: SportsConfigBundle? = null

    @Volatile
    private var cachedEffectiveDmaDirectory: Map<String, Map<String, List<String>>>? = null

    /**
     * Loads and caches the bundled sports/markets config. Never throws: a missing provider, a provider that
     * throws (for example a missing asset or classpath resource), a blank payload, a decode failure or a payload
     * that decodes to no regions and no scoreboards all return an empty bundle and are reported once per loader
     * through [onDecodeFailure], so a packaging regression is visible in platform logs instead of silent.
     */
    fun loadBundledConfig(): SportsConfigBundle {
        cachedBundle?.let { return it }
        val provider = rawConfigProvider
        if (provider == null) {
            reportLoadProblem(IllegalStateException("No bundled sports config provider is configured on this platform"))
            return SportsConfigBundle()
        }
        val raw = try {
            provider()
        } catch (exc: Exception) {
            reportLoadProblem(exc)
            return SportsConfigBundle()
        }
        if (raw.isNullOrBlank()) {
            reportLoadProblem(IllegalStateException("Bundled sports config ($BUNDLED_CONFIG_FILE_NAME) is missing or empty"))
            return SportsConfigBundle()
        }
        val decoded = try {
            decodeConfigBundle(raw)
        } catch (exc: Exception) {
            reportLoadProblem(exc)
            return SportsConfigBundle()
        }
        if (decoded.regions.isEmpty() && decoded.scoreboards.isEmpty()) {
            reportLoadProblem(IllegalStateException("Bundled sports config ($BUNDLED_CONFIG_FILE_NAME) has no regions or scoreboards"))
            return decoded
        }
        cachedBundle = decoded
        cachedEffectiveDmaDirectory = null
        return decoded
    }

    private fun reportLoadProblem(problem: Throwable) {
        if (loadProblemReported) return
        loadProblemReported = true
        runCatching { onDecodeFailure?.invoke(problem) }
    }

    suspend fun ensureTeamsSeeded(db: DialbirdDatabase): SportsConfigBundle {
        val bundle = withContext(platformIoDispatcher) { loadBundledConfig() }
        val dao = db.myTeamDao()
        val alreadySeeded = withContext(platformIoDispatcher) {
            prefs != null && prefs.getInt(PREF_TEAMS_SEEDED_VERSION, 0) >= seedVersion
        }
        if (alreadySeeded) return bundle
        withContext(platformIoDispatcher) {
            db.runInWriteTransaction {
                val existing = dao.getAll().associateBy { it.teamKey }
                val changes = bundle.myTeams.mapIndexedNotNull { index, team ->
                    val previous = existing[team.key]
                    configToEntity(team, previous?.sortOrder ?: index, previous?.enabled ?: false)
                        .takeUnless { it == previous }
                }
                for (chunk in changes.chunked(100)) {
                    dao.upsertAll(chunk)
                }
            }
            if (bundle.myTeams.isNotEmpty()) {
                prefs?.edit { putInt(PREF_TEAMS_SEEDED_VERSION, seedVersion) }
            }
        }
        return bundle
    }

    fun buildEffectiveDmaDirectory(bundle: SportsConfigBundle): Map<String, Map<String, List<String>>> {
        if (bundle === cachedBundle) {
            cachedEffectiveDmaDirectory?.let { return it }
        }
        val merged = LinkedHashMap<String, Map<String, List<String>>>()
        for ((rawKey, callSigns) in bundle.dmaDirectory) {
            val upperKey = rawKey.trim().uppercase()
            if (upperKey.isNotEmpty()) {
                merged[upperKey] = callSigns
            }
        }
        for (m in bundle.regions) {
            val upperKey = m.key.trim().uppercase()
            if (upperKey.isNotEmpty() && m.callSigns.isNotEmpty()) {
                merged[upperKey] = m.callSigns
            }
        }
        if (bundle === cachedBundle) {
            cachedEffectiveDmaDirectory = merged
        }
        return merged
    }

    fun entityToConfig(entity: MyTeamEntity): MyTeamConfig {
        val cacheKey = EntityConfigCacheKey(
            teamKey = entity.teamKey,
            displayName = entity.displayName,
            shortName = entity.shortName,
            primaryColor = entity.primaryColor,
            accentColor = entity.accentColor,
            badgeCode = entity.badgeCode,
            aliasesJson = entity.aliasesJson,
            homeDmaCitiesJson = entity.homeDmaCitiesJson,
            homeDmaCallSignsJson = entity.homeDmaCallSignsJson,
            rsnKeywordsJson = entity.rsnKeywordsJson,
            leaguesJson = entity.leaguesJson,
        )
        synchronized(entityConfigCacheLock) {
            entityConfigCache[cacheKey]?.let { return it }
        }
        val parsed = MyTeamConfig(
            key = entity.teamKey,
            displayName = entity.displayName,
            shortName = entity.shortName,
            primaryColor = entity.primaryColor,
            accentColor = entity.accentColor,
            badgeCode = entity.badgeCode,
            aliases = runCatching { json.decodeFromString<List<String>>(entity.aliasesJson) }.getOrDefault(emptyList()),
            homeDmaCities = runCatching { json.decodeFromString<List<String>>(entity.homeDmaCitiesJson) }.getOrDefault(emptyList()),
            homeDmaCallSigns = runCatching { json.decodeFromString<Map<String, List<String>>>(entity.homeDmaCallSignsJson) }.getOrDefault(emptyMap()),
            rsnKeywords = runCatching { json.decodeFromString<List<String>>(entity.rsnKeywordsJson) }.getOrDefault(emptyList()),
            leagues = runCatching { json.decodeFromString<List<TeamLeagueConfig>>(entity.leaguesJson) }.getOrDefault(emptyList()),
        )
        synchronized(entityConfigCacheLock) {
            if (cacheKey !in entityConfigCache && entityConfigCache.size >= MAX_ENTITY_CONFIG_CACHE_ENTRIES) {
                val oldest = entityConfigCache.keys.firstOrNull()
                if (oldest != null) entityConfigCache.remove(oldest)
            }
            entityConfigCache[cacheKey] = parsed
        }
        return parsed
    }

    private data class EntityConfigCacheKey(
        val teamKey: String,
        val displayName: String,
        val shortName: String,
        val primaryColor: String,
        val accentColor: String,
        val badgeCode: String,
        val aliasesJson: String,
        val homeDmaCitiesJson: String,
        val homeDmaCallSignsJson: String,
        val rsnKeywordsJson: String,
        val leaguesJson: String,
    )

    companion object {
        private const val PREF_TEAMS_SEEDED_VERSION = "sports_teams_seeded_version"
        internal const val MAX_ENTITY_CONFIG_CACHE_ENTRIES = 512

        /** File name of the bundled config: an Android asset, an Apple bundle resource and, on desktop, `/dialbird/<name>` on the classpath. */
        const val BUNDLED_CONFIG_FILE_NAME = "default_sports_config.json"

        private val entityConfigCacheLock = SynchronizedObject()
        private val entityConfigCache = LinkedHashMap<EntityConfigCacheKey, MyTeamConfig>(64)

        internal fun entityConfigCacheSizeForTests(): Int = synchronized(entityConfigCacheLock) {
            entityConfigCache.size
        }

        /** Test-only: drops shared parsed entity caches so loader edge cases can be exercised in isolation. */
        internal fun resetSharedCacheForTests() {
            synchronized(entityConfigCacheLock) {
                entityConfigCache.clear()
            }
        }
    }

    fun configToEntity(
        cfg: MyTeamConfig,
        sortOrder: Int = 0,
        defaultEnabled: Boolean = false,
    ): MyTeamEntity {
        return MyTeamEntity(
            teamKey = cfg.key,
            displayName = cfg.displayName,
            shortName = cfg.shortName,
            badgeCode = cfg.badgeCode,
            primaryColor = cfg.primaryColor,
            accentColor = cfg.accentColor,
            aliasesJson = json.encodeToString(cfg.aliases),
            homeDmaCitiesJson = json.encodeToString(cfg.homeDmaCities),
            homeDmaCallSignsJson = json.encodeToString(cfg.homeDmaCallSigns),
            rsnKeywordsJson = json.encodeToString(cfg.rsnKeywords),
            leaguesJson = json.encodeToString(cfg.leagues),
            enabled = defaultEnabled,
            sortOrder = sortOrder,
        )
    }
}
