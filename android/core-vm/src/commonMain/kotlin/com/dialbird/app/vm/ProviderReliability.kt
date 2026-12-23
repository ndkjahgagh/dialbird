package com.dialbird.app.vm

import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.api.SlotErrorEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class StreamOutcome { PICTURE, AUDIO, INTERRUPTED, STALLED, REFUSED, BUSY, UNAVAILABLE }

data class ProviderSample(
    val outcome: StreamOutcome,
    val atMs: Long,
    val firstPictureMs: Long? = null,
    val backend: String? = null,
    val bytesRead: Long? = null,
)

data class ProviderHealth(
    val samples: List<ProviderSample> = emptyList(),
    val check: ProviderCheck? = null,
) {
    val pictures = samples.count { it.outcome == StreamOutcome.PICTURE }
    val successes = pictures + samples.count { it.outcome == StreamOutcome.AUDIO }
    val reliability = if (samples.isEmpty()) null else (100 * successes + samples.size / 2) / samples.size
    val medianStartMs: Long? = samples.mapNotNull { it.firstPictureMs }.sorted().let { times ->
        if (times.isEmpty()) null else (times[(times.size - 1) / 2] + times[times.size / 2]) / 2
    }

    // A small amount of evidence is useful to display but insufficient to demote a provider.
    // Never let an untested provider outrank a stable provider just because it has no failures.
    internal val penalty: Int
        get() = if (samples.size < 3) 0 else when (reliability ?: 100) {
            in 0..49 -> 2
            in 50..79 -> 1
            else -> 0
        }
}

/**
 * Main-dispatcher state. A generation contributes at most one observation. A failure after
 * startup replaces that generation's success, even when other tiles used the same provider.
 * Only the active-slot lookup retains channel IDs. The public, process-local history contains
 * no links, titles, profile information, or exception messages.
 */
internal class ProviderReliability(private val clockMs: () -> Long) {
    private data class Attempt(
        val channelId: String,
        val generation: Long,
        val sourceId: String,
        val startMs: Long?,
        var sample: ProviderSample? = null,
    )

    private val active = mutableMapOf<Int, Attempt>()
    private val state = MutableStateFlow<Map<String, ProviderHealth>>(emptyMap())
    val snapshots = state.asStateFlow()

    fun begin(slot: Int, generation: Long, channelId: String, sourceId: String) {
        attempt(slot, generation, channelId, sourceId, clockMs())
    }

    private fun attempt(slot: Int, generation: Long, channelId: String, sourceId: String, start: Long?): Attempt {
        val previous = active[slot]
        if (previous != null && previous.generation == generation && previous.channelId == channelId &&
            previous.sourceId == sourceId
        ) return previous
        return Attempt(channelId, generation, sourceId, start).also { active[slot] = it }
    }

    fun observe(
        slot: Int,
        generation: Long,
        channelId: String,
        sourceId: String,
        outcome: StreamOutcome,
        backend: String = "",
        bytesRead: Long? = null,
    ) {
        val session = attempt(slot, generation, channelId, sourceId, null)
        val last = session.sample
        if (last != null && ((last.outcome != StreamOutcome.PICTURE && last.outcome != StreamOutcome.AUDIO) ||
                outcome == StreamOutcome.PICTURE || outcome == StreamOutcome.AUDIO)
        ) return
        val now = clockMs()
        val firstPicture = if (outcome == StreamOutcome.PICTURE) {
            session.startMs?.let { (now - it).coerceAtLeast(0L) }
        } else last?.firstPictureMs
        // Engine identifiers are deliberately allowlisted. Never store free-form native diagnostics.
        val engine = backend.takeIf { it == "Media3" || it == "libmpv" } ?: last?.backend
        val bytes = bytesRead?.takeIf { it >= 0L } ?: last?.bytesRead
        val next = ProviderSample(outcome, now, firstPicture, engine, bytes)
        val provider = state.value[sourceId] ?: ProviderHealth()
        val retained = provider.samples.filterNot { it === last }.takeLast(WINDOW - 1)
        session.sample = next
        update(sourceId, provider.copy(samples = retained + next))
    }

    fun check(sourceId: String, result: ProviderCheck) {
        update(sourceId, (state.value[sourceId] ?: ProviderHealth()).copy(check = result))
    }

    private fun update(sourceId: String, next: ProviderHealth) {
        state.value = state.value + (sourceId to next)
    }

    fun clear() {
        active.clear()
        state.value = emptyMap()
    }

    fun retainSources(ids: Set<String>) {
        active.keys.removeAll { active[it]?.sourceId !in ids }
        if (state.value.keys.any { it !in ids }) state.value = state.value.filterKeys { it in ids }
    }

    fun penalty(sourceId: String): Int = state.value[sourceId]?.penalty ?: 0

    companion object {
        const val WINDOW = 32

        fun classify(event: SlotErrorEvent): StreamOutcome? = when {
            event.isBlockedByNetworkPolicy || event.isDecoderFailure || event.isAudioDecoderError ||
                event.isDrmUnsupported || event.isEngineUnavailable || event.isCodecResourceExhausted ||
                event.isBehindLiveWindow || event.errorCode != PlaybackErrorCode.UNAVAILABLE -> null
            event.httpStatusCode == 401 || event.httpStatusCode == 403 -> StreamOutcome.REFUSED
            event.httpStatusCode == 429 || PlaybackRecoveryPolicy.isAccountRefusal(event.httpStatusCode) -> StreamOutcome.BUSY
            event.emptyHttpResponse || event.isTransientTransportError ||
                event.httpStatusCode != null || event.transportErrorMessage != null -> StreamOutcome.UNAVAILABLE
            else -> null
        }
    }
}

/** Watched history belongs to a confirmed live selection, not an engine retry or a preview. */
internal class LiveHistoryGate {
    private var committed: Selection? = null
    private data class Selection(val sequence: Long, val channel: String, val profile: String)

    fun confirm(sequence: Long, channelId: String, owner: String?, currentProfile: String): Boolean {
        if (owner.isNullOrBlank() || owner == ProfileController.LOCKED_PROFILE_ID ||
            owner != currentProfile || channelId.isBlank()
        ) return false
        val selection = Selection(sequence, channelId, owner)
        if (selection == committed) return false
        committed = selection
        return true
    }
}
