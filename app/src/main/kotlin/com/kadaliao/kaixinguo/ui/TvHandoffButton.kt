package com.kadaliao.kaixinguo.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kadaliao.kaixinguo.KaixinguoApplication
import com.kadaliao.kaixinguo.cast.TvDevice
import com.kadaliao.kaixinguo.cast.TvDiscovery
import com.kadaliao.kaixinguo.cast.TvHandoffClient
import com.kadaliao.kaixinguo.cast.clampHandoffPositionSeconds
import com.kadaliao.kaixinguo.cast.TvHandoffException
import com.kadaliao.kaixinguo.cast.TvHandoffPayload
import com.kadaliao.kaixinguo.cast.TvHandoffResultRecord
import com.kadaliao.kaixinguo.cast.RelayDeviceNames
import com.kadaliao.kaixinguo.cast.PhoneHandoffReceiver
import androidx.compose.material.icons.filled.Tablet
import com.kadaliao.kaixinguo.model.AppModel
import com.kadaliao.kaixinguo.model.PlayerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun TvHandoffButton(
    model: AppModel,
    modifier: Modifier = Modifier,
    onDialogVisibilityChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val application = context.applicationContext as KaixinguoApplication
    val discovery = remember(context) { TvDiscovery(context) }
    var showDialog by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf(emptyList<TvDevice>()) }
    var error by remember { mutableStateOf("") }
    var recent by remember { mutableStateOf(TvHandoffPayload.load(context)) }

    DisposableEffect(discovery) {
        onDispose {
            discovery.stop()
            onDialogVisibilityChanged(false)
        }
    }

    LaunchedEffect(showDialog, scanning) {
        if (showDialog && scanning) {
            delay(7_000)
            scanning = false
            if (devices.isEmpty()) {
                error = "暂时没有发现接力设备。请确认目标设备已打开接收功能，并连接同一个 Wi-Fi。"
            }
        }
    }

    fun search() {
        discovery.stop()
        devices = emptyList()
        error = ""
        scanning = true
        discovery.start(
            changed = { devices = it },
            failed = { error = it; scanning = false },
        )
    }

    fun dismissDialog() {
        onDialogVisibilityChanged(false)
        showDialog = false
        scanning = false
        discovery.stop()
    }

    fun currentPayload(): TvHandoffPayload? {
        val player = model.player
        val id = player.seriesID
        val selfName = RelayDeviceNames.currentPhoneModel()
        val selfDeviceId = PhoneHandoffReceiver.getOrCreateDeviceId(context)
        val selfType = RelayDeviceNames.currentDeviceType(context)
        if (player.isPresented && !id.isNullOrBlank() && player.number > 0) {
            val raw = player.video.position
            val fallback = model.history.get(id)
                ?.takeIf { it.episode == player.number && !it.finished }
                ?.position
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?: 0.0
            val rawSeconds = when {
                raw.isFinite() && raw > 0.0 -> raw
                raw.isFinite() && raw == 0.0 && player.video.hasItem && player.state == PlayerState.Playing -> 0.0
                else -> fallback
            }
            val seconds = clampHandoffPositionSeconds(rawSeconds, player.video.duration)
            val title = player.page?.series?.title.orEmpty()
                .ifBlank { model.history.get(id)?.title.orEmpty() }
            val snapshot = TvHandoffPayload(
                seriesId = id,
                episode = player.number,
                positionMs = (seconds * 1000.0).toLong().coerceAtLeast(0L),
                seriesTitle = title,
                senderName = selfName,
                senderDeviceId = selfDeviceId,
                senderDeviceType = selfType,
            )
            recent = snapshot
            snapshot.save(context)
            return snapshot
        }
        return (recent ?: TvHandoffPayload.load(context))?.copy(
            senderName = selfName,
            senderDeviceId = selfDeviceId,
            senderDeviceType = selfType,
        )
    }


    IconButton(
        onClick = {
            currentPayload()
            onDialogVisibilityChanged(true)
            showDialog = true
            search()
        },
        enabled = !sending,
        modifier = modifier,
    ) {
        Icon(Icons.Filled.Cast, contentDescription = "接力播放", tint = MaterialTheme.colorScheme.onSurface)
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = {
                if (!sending) dismissDialog()
            },
            title = { Text("接力播放") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "搜索同一局域网内的红果 TV、开心果 Android 和贝小果 iOS。选择设备后交接剧集与播放进度。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (sending) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator()
                            Spacer(Modifier.width(12.dp))
                            Text("正在交接播放任务…")
                        }
                    } else if (scanning && devices.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator()
                            Spacer(Modifier.width(12.dp))
                            Text("正在搜索局域网接力设备…")
                        }
                    } else if (devices.isEmpty()) {
                        Text(error.ifBlank { "没有发现设备。请在电视上打开 hongguoTV，或在开心果 Android 的“我的”菜单开启“接力播放”。" })
                    }
                    if (devices.isNotEmpty()) {
                        LazyColumn(modifier = Modifier.height(260.dp)) {
                            items(devices, key = { it.key }) { device ->
                                TextButton(
                                    onClick = {
                                        if (sending) return@TextButton
                                        val payload = currentPayload()
                                        if (payload == null) {
                                            Toast.makeText(context, "请先播放一集，再发起接力", Toast.LENGTH_LONG).show()
                                        } else {
                                            error = ""
                                            sending = true
                                            scanning = false
                                            discovery.stop()
                                            payload.save(context)
                                            recent = payload
                                            val player = model.player
                                            fun isSameActiveEpisode(): Boolean =
                                                player.isPresented &&
                                                    player.seriesID == payload.seriesId &&
                                                    player.number == payload.episode
                                            val active = isSameActiveEpisode()
                                            val resumeOnFailure = active && player.playing
                                            if (active) player.video.pause()
                                            model.scope.launch {
                                                try {
                                                    val response = TvHandoffClient.send(device, payload)
                                                    if (response.accepted) {
                                                        val peerName = response.displayName.ifBlank { device.displayName }
                                                        val confirmedTitle = response.seriesTitle.ifBlank {
                                                            payload.seriesTitle.ifBlank { model.history.get(payload.seriesId)?.title.orEmpty() }
                                                        }
                                                        TvHandoffResultRecord.save(
                                                            context = application,
                                                            deviceName = peerName,
                                                            payload = payload.copy(seriesTitle = confirmedTitle),
                                                            success = true,
                                                            outcomeUnknown = false,
                                                            message = response.message,
                                                            deviceType = response.deviceType.ifBlank { device.deviceType },
                                                            direction = "outbound",
                                                            seriesTitle = confirmedTitle,
                                                        )
                                                        if (isSameActiveEpisode()) {
                                                            player.leave()
                                                            application.saveSession()
                                                        }
                                                        Toast.makeText(
                                                            application,
                                                            "接力成功：${response.message}",
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                        dismissDialog()
                                                    } else {
                                                        TvHandoffResultRecord.save(
                                                            context = application,
                                                            deviceName = response.displayName.ifBlank { device.displayName },
                                                            payload = payload,
                                                            success = false,
                                                            outcomeUnknown = false,
                                                            message = response.message,
                                                            deviceType = response.deviceType.ifBlank { device.deviceType },
                                                            direction = "outbound",
                                                            seriesTitle = payload.seriesTitle,
                                                        )
                                                        if (resumeOnFailure && isSameActiveEpisode()) player.video.play()
                                                        error = response.message
                                                    }
                                                } catch (e: kotlinx.coroutines.CancellationException) {
                                                    throw e
                                                } catch (e: TvHandoffException) {
                                                    val message = e.message ?: "交接失败"
                                                    TvHandoffResultRecord.save(
                                                        context = application,
                                                        deviceName = device.displayName,
                                                        payload = payload,
                                                        success = false,
                                                        outcomeUnknown = e.outcomeUnknown,
                                                        message = message,
                                                        deviceType = device.deviceType,
                                                        direction = "outbound",
                                                        seriesTitle = payload.seriesTitle,
                                                    )
                                                    if (!e.outcomeUnknown && resumeOnFailure && isSameActiveEpisode()) player.video.play()
                                                    error = message
                                                } catch (e: Exception) {
                                                    val message = e.message ?: "交接失败"
                                                    TvHandoffResultRecord.save(
                                                        context = application,
                                                        deviceName = device.displayName,
                                                        payload = payload,
                                                        success = false,
                                                        outcomeUnknown = false,
                                                        message = message,
                                                        deviceType = device.deviceType,
                                                        direction = "outbound",
                                                        seriesTitle = payload.seriesTitle,
                                                    )
                                                    if (resumeOnFailure && isSameActiveEpisode()) player.video.play()
                                                    error = message
                                                } finally {
                                                    sending = false
                                                }
                                            }
                                        }
                                    },
                                    enabled = !sending,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Icon(
                                            when (device.deviceType.lowercase()) {
                                                "tv" -> Icons.Filled.Tv
                                                "tablet" -> Icons.Filled.Tablet
                                                else -> Icons.Filled.Smartphone
                                            },
                                            contentDescription = null,
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(device.displayName, style = MaterialTheme.typography.titleSmall)
                                            Text(
                                                device.detail.ifBlank { device.serviceName },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                    if (error.isNotBlank() && devices.isNotEmpty() && !sending) {
                        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { search() }, enabled = !sending) { Text("重新搜索") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (!sending) dismissDialog()
                    },
                    enabled = !sending,
                ) { Text("关闭") }
            },
        )
    }
}
