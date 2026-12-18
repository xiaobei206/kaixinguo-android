package com.kadaliao.kaixinguo.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kadaliao.kaixinguo.model.AppModel
import com.kadaliao.kaixinguo.model.DiskCacheMode
import com.kadaliao.kaixinguo.model.EpisodeTransitionMode
import com.kadaliao.kaixinguo.model.PlaybackLabConfig
import com.kadaliao.kaixinguo.model.PlaybackLabPreset
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val LabGold = Color(0xFFE1BF72)
private val LabBackground = Color(0xFF101010)
private val LabPanel = Color(0xFF1B1B1B)
private val LabMuted = Color(0xFFB7B7B7)
private val LabText = Color(0xFFF4F0E7)

/** A full-height, black-and-gold controller for the playback settings that are already wired. */
@Composable
fun PlaybackLabDialog(model: AppModel, onDismiss: () -> Unit) {
    var editingWifi by remember(model) { mutableStateOf(model.playbackLab.isWifi) }
    var draft by remember(model) { mutableStateOf(model.playbackLab.configFor(model.playbackLab.isWifi)) }
    val active = model.playbackLab.configFor(editingWifi)
    val dirty = draft != active
    val player = model.player
    var stats by remember { mutableStateOf(model.playbackLabStats()) }
    LaunchedEffect(model) {
        while (true) {
            stats = model.playbackLabStats()
            delay(1_000)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.96f).padding(horizontal = 8.dp, vertical = 6.dp),
            shape = RoundedCornerShape(26.dp),
            color = LabBackground,
            contentColor = LabText,
        ) {
            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("播放实验室", style = MaterialTheme.typography.headlineSmall, color = LabGold, fontWeight = FontWeight.Bold)
                        Text("PLAYBACK LAB  ·  GEEK CONTROLS", style = MaterialTheme.typography.labelSmall, color = LabMuted)
                    }
                    TextButton(onClick = onDismiss, colors = ButtonDefaults.textButtonColors(contentColor = LabGold)) {
                        androidx.compose.material3.Icon(Icons.Filled.Close, contentDescription = "关闭")
                        Text("关闭")
                    }
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = Color(0xFF39332A))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(false, true).forEach { wifi ->
                        val selected = editingWifi == wifi
                        Surface(
                            modifier = Modifier.weight(1f).clickable {
                                editingWifi = wifi
                                draft = model.playbackLab.configFor(wifi)
                            },
                            shape = RoundedCornerShape(13.dp),
                            color = if (selected) Color(0xFF292315) else LabPanel,
                            border = BorderStroke(1.dp, if (selected) LabGold else Color(0xFF363636)),
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    if (wifi) "Wi-Fi 模式" else "移动数据模式",
                                    color = if (selected) LabGold else LabText,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    if (wifi) "可提前缓存更多集" else "控制流量与回看缓存",
                                    color = LabMuted,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
                Text(
                    if (editingWifi == model.playbackLab.isWifi) {
                        "当前网络：${if (model.playbackLab.isWifi) "Wi-Fi" else "非 Wi-Fi"} · 正在编辑生效配置"
                    } else {
                        "当前网络：${if (model.playbackLab.isWifi) "Wi-Fi" else "非 Wi-Fi"} · 修改只保存到另一种网络"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = LabMuted,
                )
                Spacer(Modifier.height(4.dp))
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("一键方案", style = MaterialTheme.typography.titleLarge, color = LabText, fontWeight = FontWeight.SemiBold)
                        Text("一键套用整套预热参数；更细的设置可在下方逐项调整。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                    }

                    PlaybackLabPreset.oneTap.forEach { preset ->
                        val selected = draft.profileId == preset.id && !dirty
                        Surface(
                            modifier = Modifier.fillMaxWidth().clickable {
                                model.applyPlaybackLabPreset(preset, editingWifi)
                                draft = model.playbackLab.configFor(editingWifi)
                            },
                            shape = RoundedCornerShape(18.dp),
                            color = if (selected) Color(0xFF292315) else LabPanel,
                            border = BorderStroke(1.dp, if (selected) LabGold else Color(0xFF363636)),
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Surface(shape = RoundedCornerShape(12.dp), color = if (selected) Color(0xFF40351C) else Color(0xFF282828)) {
                                    androidx.compose.material3.Icon(
                                        Icons.Filled.PlayArrow,
                                        contentDescription = null,
                                        tint = if (selected) LabGold else LabMuted,
                                        modifier = Modifier.padding(10.dp),
                                    )
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(preset.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = if (selected) LabGold else LabText)
                                        if (preset == PlaybackLabPreset.DEFAULT) {
                                            Text("普通设备推荐", style = MaterialTheme.typography.labelSmall, color = LabMuted)
                                        }
                                    }
                                    Text(preset.summary, style = MaterialTheme.typography.bodySmall, color = LabMuted)
                                    Text(
                                        "延时 ${preset.delaySeconds} 秒  ·  资源预热 ${preset.resourceDepth} 集",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) LabGold else LabText,
                                    )
                                    Text(
                                        "RAM ${preset.ramLimitMiB} MiB  ·  闪存：${DiskCacheMode.fromId(preset.diskModeId).title}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) LabGold else LabMuted,
                                    )
                                }
                                if (selected) Text("已选", color = LabGold, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    HorizontalDivider(color = Color(0xFF39332A))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("连播切集引擎", style = MaterialTheme.typography.titleLarge, color = LabGold, fontWeight = FontWeight.SemiBold)
                        Text("控制集与集之间的交接方式。默认保持原有经典切集；A/B 可在这里切换和调参，应用后立即生效。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        var engineMenuExpanded by remember { mutableStateOf(false) }
                        Surface(
                            modifier = Modifier.fillMaxWidth().clickable { engineMenuExpanded = true },
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0xFF292315),
                            border = BorderStroke(1.dp, LabGold),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(draft.transitionMode.title, color = LabGold, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(draft.transitionMode.summary, color = LabMuted, style = MaterialTheme.typography.bodySmall)
                                }
                                Text("⌄", color = LabGold, style = MaterialTheme.typography.titleLarge)
                            }
                        }
                        DropdownMenu(expanded = engineMenuExpanded, onDismissRequest = { engineMenuExpanded = false }, modifier = Modifier.background(LabPanel)) {
                            EpisodeTransitionMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(mode.title, color = if (draft.transitionMode == mode) LabGold else LabText)
                                            Text(mode.summary, color = LabMuted, style = MaterialTheme.typography.labelSmall)
                                        }
                                    },
                                    onClick = {
                                        draft = draft.copy(
                                            profileId = PlaybackLabPreset.CUSTOM.id,
                                            transitionModeId = mode.id,
                                            suppressControlsOnAutoNext = mode != EpisodeTransitionMode.CLASSIC,
                                        )
                                        engineMenuExpanded = false
                                    },
                                )
                            }
                        }
                        when (draft.transitionMode) {
                            EpisodeTransitionMode.CLASSIC -> Text("经典模式只在当前集结束后切换，不额外分配第二个播放器。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                            EpisodeTransitionMode.QUEUE -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("提前排队时机", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                                    Text(if (draft.queueLeadSeconds == 0) "资源就绪立即入队" else draft.queueLeadSeconds.toString() + " 秒", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                                }
                                Text("距片尾剩余的实际播放时间。0 表示下一集资源准备好后马上加入单播放器队列。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                                Slider(value = draft.queueLeadSeconds.toFloat(), onValueChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, queueLeadSeconds = it.roundToInt()) }, valueRange = 0f..120f, steps = 119, colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)))
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text("允许跨季队列衔接", style = MaterialTheme.typography.titleMedium, color = LabText)
                                        Text("本季最后一集也提前准备下一季第 1 集。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                                    }
                                    Switch(checked = draft.queueCrossSeason, onCheckedChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, queueCrossSeason = it) })
                                }
                            }
                            EpisodeTransitionMode.DUAL_RELAY -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("副核热启提前量", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                                    Text(draft.relayLeadSeconds.toString() + " 秒", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                                }
                                Text("距片尾剩余的实际播放时间。副播放器提前解析、缓冲并初始化解码器。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                                Slider(value = draft.relayLeadSeconds.toFloat(), onValueChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, relayLeadSeconds = it.roundToInt()) }, valueRange = 3f..60f, steps = 56, colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)))
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text("提前预渲染首帧", style = MaterialTheme.typography.titleMedium, color = LabText)
                                        Text("静音播放副核首帧后暂停回到片头。额外占用解码器；部分设备可能不支持并发解码。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                                    }
                                    Switch(checked = draft.relayPrerenderFirstFrame, onCheckedChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, relayPrerenderFirstFrame = it) })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("交接提前量", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                                    Text(if (draft.relayHandoffLeadMs == 0) "片尾触发" else draft.relayHandoffLeadMs.toString() + " ms", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                                }
                                Text("范围 0–300 ms，步进 10 ms。提前交接可减少音频轨唤醒感，但可能轻微压缩上一集尾部；0 则等到 STATE_ENDED 再接力。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                                Slider(value = draft.relayHandoffLeadMs.toFloat(), onValueChange = { val snapped = ((it / 10f).roundToInt() * 10).coerceIn(0, 300); draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, relayHandoffLeadMs = snapped) }, valueRange = 0f..300f, steps = 29, colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)))
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("自动连播不弹出控制栏", style = MaterialTheme.typography.titleMedium, color = LabText)
                                Text("开启后自动切入下一集时不强制显示顶部栏和进度条。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                            }
                            Switch(checked = draft.suppressControlsOnAutoNext, onCheckedChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, suppressControlsOnAutoNext = it) })
                        }
                    }

                    HorizontalDivider(color = Color(0xFF39332A))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Geek 参数", style = MaterialTheme.typography.titleLarge, color = LabGold, fontWeight = FontWeight.SemiBold)
                        Text("下列参数已直接控制播放器的真实预热任务。修改后点击底部“应用参数”。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("自动预热", style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("关闭后不再为后续剧集提前解析播放资源。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        }
                        Switch(
                            checked = draft.prewarmEnabled,
                            onCheckedChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, prewarmEnabled = it) },
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("稳定播放延时", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("${draft.delaySeconds} 秒", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        }
                        Text("范围 0–60 秒，步进 1 秒。越小越早开始准备下一集播放资源；0 表示立即进入预热。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Slider(
                            value = draft.delaySeconds.toFloat(),
                            onValueChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, delaySeconds = it.roundToInt()) },
                            valueRange = 0f..60f,
                            steps = 59,
                            colors = SliderDefaults.colors(
                                thumbColor = LabGold,
                                activeTrackColor = LabGold,
                                inactiveTrackColor = Color(0xFF484848),
                                activeTickColor = LabBackground,
                                inactiveTickColor = Color(0xFF686868),
                            ),
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("资源预热深度", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("${draft.resourceDepth} 集", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        }
                        Text("范围 1–5 集。准备后续剧集的播放地址、文件大小和必要的 CENC 文件布局；不代表下载视频正文。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Slider(
                            value = draft.resourceDepth.toFloat(),
                            onValueChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, resourceDepth = it.roundToInt()) },
                            valueRange = 1f..5f,
                            steps = 3,
                            colors = SliderDefaults.colors(
                                thumbColor = LabGold,
                                activeTrackColor = LabGold,
                                inactiveTrackColor = Color(0xFF484848),
                                activeTickColor = LabBackground,
                                inactiveTickColor = Color(0xFF686868),
                            ),
                        )
                    }

                    HorizontalDivider(color = Color(0xFF39332A))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("内存缓存", style = MaterialTheme.typography.titleLarge, color = LabGold, fontWeight = FontWeight.SemiBold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("内存目标上限", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("${draft.ramLimitMiB} MiB", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        }
                        Text("范围 64–4096 MiB。目标值不是启动时预留量；运行时额度根据应用堆空间和系统内存压力动态约束。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Slider(
                            value = draft.ramLimitMiB.coerceIn(64, 4096).toFloat(),
                            onValueChange = {
                                val value = ((it / 64f).roundToInt() * 64).coerceIn(64, 4096)
                                draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, ramLimitMiB = value)
                            },
                            valueRange = 64f..4096f,
                            colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)),
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("已播放缓存保留", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text(
                                if (draft.backCacheEpisodes == 0) "不限集数" else "${draft.backCacheEpisodes} 集",
                                style = MaterialTheme.typography.titleMedium,
                                color = LabGold,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Text(
                            "移动数据建议保留最近 2 集；Wi-Fi 可设为不限。不限并不等于无限占用内存：达到 RAM 上限后，最老的缓存块仍会按 LRU 淘汰。",
                            style = MaterialTheme.typography.bodySmall,
                            color = LabMuted,
                        )
                        Slider(
                            value = draft.backCacheEpisodes.toFloat(),
                            onValueChange = {
                                draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, backCacheEpisodes = it.roundToInt())
                            },
                            valueRange = 0f..50f,
                            steps = 49,
                            colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)),
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("内部存储缓存", style = MaterialTheme.typography.titleLarge, color = LabGold, fontWeight = FontWeight.SemiBold)
                        Text("闪存策略", style = MaterialTheme.typography.titleMedium, color = LabText)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                            DiskCacheMode.entries.forEach { mode ->
                                val selected = draft.diskModeId == mode.id
                                Surface(
                                    modifier = Modifier.weight(1f).clickable {
                                        draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, diskModeId = mode.id)
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) Color(0xFF292315) else LabPanel,
                                    border = BorderStroke(1.dp, if (selected) LabGold else Color(0xFF363636)),
                                ) {
                                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(mode.title, color = if (selected) LabGold else LabText, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                        Text(mode.summary, color = LabMuted, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("内部存储上限", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("${draft.diskLimitMiB} MiB", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        }
                        Text("范围 0–16384 MiB，步进约 256 MiB。0 表示容量为零。新上限将在后续缓存活动中触发 LRU 回收。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Slider(
                            value = draft.diskLimitMiB.toFloat(),
                            onValueChange = {
                                val value = ((it / 256f).roundToInt() * 256).coerceIn(0, 16 * 1024)
                                draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, diskLimitMiB = value)
                            },
                            valueRange = 0f..(16 * 1024).toFloat(),
                            colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)),
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("预热后续媒体正文", style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("开启后会预缓存后续集的实际视频正文，不只是播放地址。Wi-Fi 可提前下载 20–30 集；是否写入闪存取决于上面的闪存策略。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        }
                        Switch(
                            checked = draft.mediaPrefetchEnabled,
                            onCheckedChange = { draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, mediaPrefetchEnabled = it) },
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("额外正文缓存集数", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text("${draft.mediaPrefetchDepth} 集", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            "范围 0–50 集，表示在前面的资源预热集数之外，再额外缓存多少集正文。0 表示不额外延伸；若开启正文预取，资源预热范围内仍会预取。RAM 和闪存分别受各自上限控制。",
                            style = MaterialTheme.typography.bodySmall,
                            color = LabMuted,
                        )
                        Slider(
                            enabled = draft.mediaPrefetchEnabled,
                            value = draft.mediaPrefetchDepth.toFloat(),
                            onValueChange = {
                                draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, mediaPrefetchDepth = it.roundToInt())
                            },
                            valueRange = 0f..50f,
                            steps = 49,
                            colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)),
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("每集正文预取上限", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = LabText)
                            Text(if (draft.prefetchLimitMiB == 0) "尽量整集" else "${draft.prefetchLimitMiB} MiB", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        }
                        Text("范围 0–1024 MiB。0 表示闪存可用时尽量缓存整集；闪存关闭或不可用时，预取量仍受当前 RAM 预算限制。缓存保留原始字节，播放时才按 CENC 文件偏移解密。", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Slider(
                            enabled = draft.mediaPrefetchEnabled,
                            value = draft.prefetchLimitMiB.toFloat(),
                            onValueChange = {
                                val value = ((it / 16f).roundToInt() * 16).coerceIn(0, 1024)
                                draft = draft.copy(profileId = PlaybackLabPreset.CUSTOM.id, prefetchLimitMiB = value)
                            },
                            valueRange = 0f..1024f,
                            colors = SliderDefaults.colors(thumbColor = LabGold, activeTrackColor = LabGold, inactiveTrackColor = Color(0xFF484848)),
                        )
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth().background(LabPanel, RoundedCornerShape(18.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("实时预热状态", style = MaterialTheme.typography.titleMedium, color = LabGold, fontWeight = FontWeight.SemiBold)
                        Text("切集引擎：" + model.playbackLab.config.transitionMode.title, style = MaterialTheme.typography.bodySmall, color = LabText)
                        Text("接力状态：" + player.transitionStatus, style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Text("上次切集交接耗时：" + (player.video.lastSwitchLatencyMs?.let { it.toString() + " ms" } ?: "尚未测得"), style = MaterialTheme.typography.bodySmall, color = LabGold)
                        Text(player.prewarmStatus, style = MaterialTheme.typography.bodyMedium, color = LabText)
                        val episodes = player.prewarmEpisodes
                        Text(
                            if (episodes.isEmpty()) "本轮已准备：暂无" else "本轮已准备：" + episodes.joinToString("、") { "第 ${it} 集" },
                            style = MaterialTheme.typography.bodySmall,
                            color = LabMuted,
                        )
                        Text(
                            if (player.seriesID == null) "当前没有打开剧集播放器。" else "当前播放位置：第 ${player.number} 集",
                            style = MaterialTheme.typography.bodySmall,
                            color = LabMuted,
                        )
                        HorizontalDivider(color = Color(0xFF39332A))
                        Text("RAM 缓存：${labBytes(stats.memoryCachedBytes)} 有效数据 / ${labBytes(stats.memoryAllocatedBytes)} 实际占用", style = MaterialTheme.typography.bodySmall, color = LabText)
                        Text("RAM 预算：目标 ${labBytes(stats.memoryTargetBytes)} · 当前有效额度 ${labBytes(stats.memoryEffectiveBudgetBytes)}", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Text("RAM 命中：${labBytes(stats.memoryHitBytes)}", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Text(
                            "内部存储：${if (stats.diskCacheInitialized) labBytes(stats.diskUsedBytes) else "尚未初始化"} / ${if (stats.diskLimitBytes == 0L) "0 MiB" else labBytes(stats.diskLimitBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = LabText,
                        )
                        Text("闪存状态：${stats.diskStatus}", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Text("闪存命中：${labBytes(stats.diskHitBytes)} · 网络读取：${labBytes(stats.networkBytes)}", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        Text("正文预取累计：${labBytes(stats.prefetchedBytes)}", style = MaterialTheme.typography.bodySmall, color = LabMuted)
                        if (stats.diskError.isNotBlank()) {
                            Text("闪存缓存异常，已回退网络直读：${stats.diskError}", style = MaterialTheme.typography.bodySmall, color = Color(0xFFE5A190))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }

                HorizontalDivider(color = Color(0xFF39332A))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            model.applyPlaybackLabPreset(PlaybackLabPreset.DEFAULT, editingWifi)
                            draft = model.playbackLab.configFor(editingWifi)
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = LabMuted),
                    ) { Text("恢复默认") }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = {
                            model.updatePlaybackLabConfig(draft, editingWifi)
                            draft = model.playbackLab.configFor(editingWifi)
                        },
                        enabled = dirty,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = LabGold,
                            contentColor = LabBackground,
                            disabledContainerColor = Color(0xFF353535),
                            disabledContentColor = LabMuted,
                        ),
                    ) { Text("应用参数") }
                }
                if (dirty) {
                    Text("有尚未应用的修改", modifier = Modifier.align(Alignment.End).padding(top = 3.dp), style = MaterialTheme.typography.labelSmall, color = LabGold)
                }
            }
        }
    }
}

private fun labBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0L)
    return when {
        value >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f GiB", value.toDouble() / (1024.0 * 1024.0 * 1024.0))
        value >= 1024L * 1024L -> "${value / (1024L * 1024L)} MiB"
        value >= 1024L -> "${value / 1024L} KiB"
        else -> "${value} B"
    }
}
