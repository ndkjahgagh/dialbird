package com.dialbird.app.sports

import android.content.Context
import androidx.room.withTransaction
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MyTeamEntity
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
        val raw = context?.assets?.open("default_sports_config.json")?.bufferedReader()?.use { it.readText() }
            ?: return SportsConfigBundle()
        return runCatching { decodeConfigBundle(raw) }
            .onFailure { exc ->
                runCatching { android.util.Log.e("SportsConfigLoader", "Failed to decode default_sports_config.json", exc) }
            }
            .getOrDefault(SportsConfigBundle())
    }

    suspend fun ensureTeamsSeeded(db: DialbirdDatabase): SportsConfigBundle {
        val bundle = loadBundledConfig()
        val dao = db.myTeamDao()
        db.withTransaction {
            val existing = dao.getAll().associateBy { it.teamKey }
            val changes = bundle.myTeams.mapIndexedNotNull { index, team ->
                val previous = existing[team.key]
                configToEntity(team, previous?.sortOrder ?: index, previous?.enabled ?: false)
                    .takeUnless { it == previous }
            }
            changes.chunked(100).forEach { dao.upsertAll(it) }
        }
        return bundle
    }

    fun buildEffectiveDmaDirectory(bundle: SportsConfigBundle): Map<String, Map<String, List<String>>> {
        val merged = LinkedHashMap<String, Map<String, List<String>>>()
        merged.putAll(bundle.dmaDirectory)
        for (m in bundle.regions) {
            if (m.callSigns.isNotEmpty()) {
                merged[m.key.uppercase(Locale.US)] = m.callSigns
            }
        }
        return merged
    }

    fun entityToConfig(entity: MyTeamEntity): MyTeamConfig {
        return MyTeamConfig(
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
