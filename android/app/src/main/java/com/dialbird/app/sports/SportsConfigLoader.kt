package com.dialbird.app.sports

import android.content.Context
import androidx.room.withTransaction
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MyTeamEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

class SportsConfigLoader(
    private val context: Context? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeConfigBundle(raw: String): SportsConfigBundle =
        json.decodeFromString<SportsConfigBundle>(raw)

    fun loadBundledConfig(): SportsConfigBundle {
        sharedCachedBundle?.let { return it }
        val raw = context?.assets?.open("default_sports_config.json")?.bufferedReader()?.use { it.readText() }
            ?: return SportsConfigBundle()
        return runCatching { decodeConfigBundle(raw) }
            .onSuccess { sharedCachedBundle = it }
            .onFailure { exc ->
                runCatching { android.util.Log.e("SportsConfigLoader", "Failed to decode default_sports_config.json", exc) }
            }
            .getOrDefault(SportsConfigBundle())
    }

    suspend fun ensureTeamsSeeded(db: DialbirdDatabase): SportsConfigBundle {
        val bundle = withContext(Dispatchers.IO) { loadBundledConfig() }
        val dao = db.myTeamDao()
        val appCtx = context?.applicationContext
        val seedVersion = com.dialbird.app.BuildConfig.VERSION_CODE
        val prefs = appCtx?.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val alreadySeeded = withContext(Dispatchers.IO) {
            prefs != null &&
                prefs.getInt(PREF_TEAMS_SEEDED_VERSION, 0) == seedVersion &&
                dao.count() >= bundle.myTeams.size
        }
        if (alreadySeeded) return bundle
        withContext(Dispatchers.IO) {
            db.withTransaction {
                val existing = dao.getAll().associateBy { it.teamKey }
                val changes = bundle.myTeams.mapIndexedNotNull { index, team ->
                    val previous = existing[team.key]
                    configToEntity(team, previous?.sortOrder ?: index, previous?.enabled ?: false)
                        .takeUnless { it == previous }
                }
                changes.chunked(100).forEach { dao.upsertAll(it) }
            }
            if (bundle.myTeams.isNotEmpty()) {
                prefs?.edit()?.putInt(PREF_TEAMS_SEEDED_VERSION, seedVersion)?.apply()
            }
        }
        return bundle
    }

    fun buildEffectiveDmaDirectory(bundle: SportsConfigBundle): Map<String, Map<String, List<String>>> {
        if (bundle === sharedCachedBundle) {
            sharedEffectiveDmaDirectory?.let { return it }
        }
        val merged = LinkedHashMap<String, Map<String, List<String>>>()
        merged.putAll(bundle.dmaDirectory)
        for (m in bundle.regions) {
            if (m.callSigns.isNotEmpty()) {
                merged[m.key.uppercase(Locale.US)] = m.callSigns
            }
        }
        if (bundle === sharedCachedBundle) {
            sharedEffectiveDmaDirectory = merged
        }
        return merged
    }

    fun entityToConfig(entity: MyTeamEntity): MyTeamConfig =
        entityConfigCache.getOrPut(entity) {
            MyTeamConfig(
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
        }

    companion object {
        private const val PREF_TEAMS_SEEDED_VERSION = "sports_teams_seeded_version"

        @Volatile
        private var sharedCachedBundle: SportsConfigBundle? = null

        @Volatile
        private var sharedEffectiveDmaDirectory: Map<String, Map<String, List<String>>>? = null

        private val entityConfigCache = java.util.concurrent.ConcurrentHashMap<MyTeamEntity, MyTeamConfig>()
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
