package com.kadaliao.kaixinguo.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import com.kadaliao.kaixinguo.DebugPreset
import com.kadaliao.kaixinguo.DebugVerbosity
import com.kadaliao.kaixinguo.MainActivity
import com.kadaliao.kaixinguo.cast.TvHandoffResultRecord
import com.kadaliao.kaixinguo.model.AppModel
import com.kadaliao.kaixinguo.model.SdkDiagnostics
import com.kadaliao.kaixinguo.playback.PlaybackDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun DiagnosticsDialog(model: AppModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? MainActivity
    val scope = rememberCoroutineScope()
    var verbosity by remember { mutableStateOf(DebugCenter.verbosity()) }
    var enabledSet by remember { mutableStateOf(DebugCenter.enabledCategories()) }
    var selectedFilter by remember { mutableStateOf<DebugCategory?>(null) }
    var lines by remember { mutableStateOf(emptyList<String>()) }
    var counts by remember { mutableStateOf(emptyMap<DebugCategory, Int>()) }
    var storageBytes by remember { mutableLongStateOf(0L) }

    fun refresh() {
        scope.launch {
            val overview = withContext(Dispatchers.IO) { DebugCenter.readOverview() }
            lines = overview.lines
            counts = overview.counts
            storageBytes = overview.storageBytes
        }
    }
    LaunchedEffect(Unit) { refresh() }

    val visibleLines = remember(lines, selectedFilter) {
        val filtered = selectedFilter?.let { category -> lines.filter { it.contains("[" + category.title + "]") } } ?: lines
        filtered.takeLast(120)
    }

    fun liveSnapshot(): String {
        val player = model.player
        val lab = model.playbackLab.config.normalized()
        val media = runCatching { PlaybackDiagnostics.snapshot() }.getOrNull()
        val lastHandoff = TvHandoffResultRecord.load(context)
        return buildString {
            appendLine("应用版本：" + SdkDiagnostics.appVersionSummary())
            appendLine("设备环境：" + SdkDiagnostics.environmentSummary())
            appendLine("网络状态：" + SdkDiagnostics.networkSummary() + " · Wi-Fi 播放配置=" + model.playbackLab.isWifi)
            appendLine("接力接收开关：" + (activity?.isHandoffReceiverEnabled() == true) + " · 诊断接收开关=" + (activity?.isDiagnosticReceiverEnabled() == true))
            appendLine("最近接力记录：" + (lastHandoff?.let {
                it.direction + " success=" + it.success + " unknown=" + it.outcomeUnknown + " peer=" + it.deviceType + "/" + it.deviceName +
                    " " + it.seriesId + "#" + it.episode + " " + it.message
            } ?: "无"))
            appendLine("播放状态：state=" + player.state + " series=" + (player.seriesID ?: "none") + " ep=" + player.number +
                " quality=" + player.quality + "p codec=" + player.selectedCodec.ifBlank { "none" } + " engine=" + lab.transitionMode.id +
                " switchMs=" + (player.video.lastSwitchLatencyMs ?: -1L) + " transition=" + player.transitionStatus)
            if (media != null) appendLine("媒体解码快照：video=" + media.videoCodec + " audio=" + media.audioCodec +
                " decoder=" + media.decoderName + " hw=" + media.decoderHardware + " size=" + media.width + "x" + media.height +
                " fps=" + media.frameRate + " dropped=" + media.droppedFrames)
            appendLine("缓存快照：" + runCatching { model.playbackLabStats().toString() }.getOrDefault("unavailable"))
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.92f).padding(horizontal = 10.dp, vertical = 8.dp),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("诊断与日志", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            "已开启 " + enabledSet.size + "/" + DebugCategory.entries.size + " 类 · " + verbosity.title + " · " +
                                String.format(Locale.US, "%.1f", storageBytes / 1024.0) + " KiB",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                HorizontalDivider()
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DebugVerbosity.entries.forEach { mode ->
                            if (verbosity == mode) Button(onClick = {}) { Text(mode.title) }
                            else OutlinedButton(onClick = { DebugCenter.setVerbosity(mode); verbosity = mode }) { Text(mode.title) }
                        }
                    }
                    Text(verbosity.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DebugPreset.entries.forEach { preset ->
                            OutlinedButton(onClick = {
                                DebugCenter.applyPreset(preset)
                                verbosity = DebugCenter.verbosity()
                                enabledSet = DebugCenter.enabledCategories()
                                refresh()
                            }) { Text(preset.title) }
                        }
                    }
                    DebugCategory.entries.forEach { category ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(category.title + "（" + (counts[category] ?: 0) + " 条）", fontWeight = FontWeight.SemiBold)
                                    Text(category.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked = category in enabledSet, onCheckedChange = { checked ->
                                    DebugCenter.setEnabled(category, checked)
                                    enabledSet = DebugCenter.enabledCategories()
                                    refresh()
                                })
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { selectedFilter = null }) { Text("全部") }
                        DebugCategory.entries.forEach { category ->
                            OutlinedButton(onClick = { selectedFilter = if (selectedFilter == category) null else category }) {
                                Text((if (selectedFilter == category) "✓ " else "") + category.title)
                            }
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = 120.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (visibleLines.isEmpty()) Text(
                            "暂无已采集事件（默认关闭以低开销运行，可点上方预设开启）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        ) else visibleLines.forEach { line ->
                            Text(line, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { DebugCenter.clearAll() }
                            refresh()
                            Toast.makeText(context, "日志已清空", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("清空日志") }
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = { refresh() }) { Text("刷新") }
                    Button(onClick = {
                        val snapshot = liveSnapshot()
                        val categories = enabledSet.toSet()
                        scope.launch {
                            val report = withContext(Dispatchers.IO) { DebugCenter.buildReport(snapshot, categories) }
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("kaixinguo-diagnostics", report))
                            Toast.makeText(context, "诊断报告已复制", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("复制报告") }
                }
            }
        }
    }
}
