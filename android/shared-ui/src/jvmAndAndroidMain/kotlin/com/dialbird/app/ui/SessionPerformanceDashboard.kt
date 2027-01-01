package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.player.LatencyMetric
import com.dialbird.app.player.SessionPerformance
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.isActive
import org.jetbrains.compose.resources.stringResource

internal object PerformanceDisplay {
    var enabled by mutableStateOf(false)
}

internal data class UiCadence(val fps: Int, val missed: Int)

/** Estimate missed UI frames against the median cadence. Ignore lifecycle gaps and clock resets. */
internal class UiFrameMeter {
    private val intervals = LongArray(256)
    private var count = 0
    private var elapsed = 0L
    private var previous = -1L

    fun accept(now: Long): UiCadence? {
        val delta = now - previous
        val first = previous < 0
        previous = now
        if (first || delta !in 1L..1_000_000_000L) {
            elapsed = 0
            count = 0
            return null
        }
        intervals[count++] = delta
        elapsed += delta
        if (elapsed < 1_000_000_000L && count < intervals.size) return null
        val period = intervals.copyOf(count).sortedArray()[count / 2]
        val missed = (0 until count).sumOf { ((intervals[it] + period / 2) / period - 1).coerceAtLeast(0) }
        val sample = UiCadence(((count * 1_000_000_000L + elapsed / 2) / elapsed).toInt(), missed.toInt())
        elapsed = 0
        count = 0
        return sample
    }
}

@Composable
internal fun SessionPerformanceOverlay(channels: Int, modifier: Modifier) {
    if (!PerformanceDisplay.enabled) return
    val metrics = SessionPerformance.local
    var snapshot by remember { mutableStateOf(metrics.snapshot()) }
    var cadence by remember { mutableStateOf<UiCadence?>(null) }
    fun usedHeap() = Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1_048_576 }
    var heap by remember { mutableLongStateOf(usedHeap()) }
    LaunchedEffect(metrics) {
        val meter = UiFrameMeter()
        while (isActive) {
            val frame = withFrameNanos { it }
            val sample = meter.accept(frame) ?: continue
            cadence = sample
            heap = usedHeap()
            snapshot = metrics.snapshot()
        }
    }
    Column(modifier.padding(8.dp).background(Color.Black.copy(alpha = 0.86f), RoundedCornerShape(8.dp)).padding(10.dp)) {
        Text(
            stringResource(Res.string.perf_ui, cadence?.fps?.toString() ?: "–", cadence?.missed?.toString() ?: "–", heap.toString(), channels.toString()),
            color = Color.White, fontSize = 12.sp,
        )
        Text(stringResource(Res.string.perf_timing), color = Color.LightGray, fontSize = 11.sp)
        for (metric in LatencyMetric.entries) {
            val label = when (metric) {
                LatencyMetric.COLD_OPEN -> Res.string.perf_cold
                LatencyMetric.WARM_OPEN -> Res.string.perf_warm
                LatencyMetric.ZAP -> Res.string.perf_zap
                LatencyMetric.RAPID_ZAP -> Res.string.perf_rapid
                LatencyMetric.SEARCH -> Res.string.perf_query
                LatencyMetric.RESULTS -> Res.string.perf_visible
                LatencyMetric.HIGHLIGHT -> Res.string.perf_highlight
                LatencyMetric.REBUFFER -> Res.string.perf_stall
            }
            val values = snapshot.timings[metric]?.run { "$latest / $median / $p95  (n=$count)" } ?: "–"
            Text("${stringResource(label)}   $values", color = Color.White, fontSize = 12.sp)
        }
        Text(
            stringResource(Res.string.perf_errors, snapshot.openFailures.toString(), snapshot.playbackErrors.toString()),
            color = Color.LightGray, fontSize = 12.sp,
        )
    }
}
