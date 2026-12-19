package com.kadaliao.kaixinguo.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Avoid handing off a position at/past EOF where the peer can immediately enter STATE_ENDED. */
internal fun clampHandoffPositionSeconds(positionSeconds: Double, durationSeconds: Double): Double {
    if (!positionSeconds.isFinite() || positionSeconds <= 0.0) return 0.0
    if (durationSeconds.isFinite() && durationSeconds > 2.0 && positionSeconds >= durationSeconds - 1.5) {
        return (durationSeconds - 2.0).coerceAtLeast(0.0)
    }
    return positionSeconds
}

internal fun sanitizeHandoffTransferId(raw: String): String =
    raw.filterNot { Character.isISOControl(it) }.trim().take(80)

data class TvDevice(
    val deviceId: String,
    val displayName: String,
    val manufacturer: String,
    val model: String,
    val shortCode: String,
    val serviceName: String,
    val host: String,
    val port: Int,
    val isPhone: Boolean = false,
    val deviceType: String = if (isPhone) "phone" else "tv",
    val platform: String = "",
    val appName: String = "",
    val infoHydrated: Boolean = false,
) {
    val key: String get() = "${normalizedDeviceType()}:" + deviceId.ifBlank { serviceName }
    val isTv: Boolean get() = normalizedDeviceType() == "tv"
    val kindLabel: String get() = RelayDeviceNames.deviceKindLabel(deviceType)
    val detail: String
        get() = RelayDeviceNames.detail(
            displayName = displayName,
            manufacturer = manufacturer,
            model = model,
            shortCode = shortCode,
            isPhone = !isTv,
            host = host,
            appName = appName,
        )

    private fun normalizedDeviceType(): String = when (deviceType.lowercase(Locale.ROOT)) {
        "tv" -> "tv"
        "tablet" -> "tablet"
        else -> "phone"
    }
}

internal data class PeerDeviceInfo(
    val deviceId: String,
    val displayName: String = "",
    val manufacturer: String = "",
    val model: String = "",
    val shortCode: String = "",
    val deviceType: String = "",
    val platform: String = "",
    val appName: String = "",
    val appVersion: String = "",
    val legacyReply: Boolean = false,
)

data class TvHandoffPayload(
    val seriesId: String,
    val episode: Int,
    val positionMs: Long,
    val seriesTitle: String = "",
    val senderName: String = "",
    val senderDeviceId: String = "",
    val senderDeviceType: String = "phone",
) {
    fun toJson(transferId: String, targetDeviceId: String): JSONObject = JSONObject()
        .put("protocol", PROTOCOL_VERSION)
        .put("type", "play")
        .put("transferId", transferId)
        .put("targetDeviceId", targetDeviceId)
        .put("seriesId", seriesId)
        .put("episode", episode)
        .put("positionMs", positionMs.coerceAtLeast(0L))
        .apply {
            if (seriesTitle.isNotBlank()) put("seriesTitle", seriesTitle.take(120))
            if (senderName.isNotBlank()) put("senderName", senderName.take(60))
            if (senderDeviceId.isNotBlank()) put("senderDeviceId", senderDeviceId.take(80))
            if (senderDeviceType.isNotBlank()) put("senderDeviceType", senderDeviceType.take(24))
            put("senderPlatform", "android")
        }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("series_id", seriesId)
            .putString("series_title", seriesTitle)
            .putInt("episode", episode)
            .putLong("position_ms", positionMs.coerceAtLeast(0L))
            .apply()
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        private const val PREFS = "tv_handoff_recent"

        fun load(context: Context): TvHandoffPayload? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val id = prefs.getString("series_id", null)?.takeIf { it.isNotBlank() } ?: return null
            val episode = prefs.getInt("episode", 0)
            if (episode < 1) return null
            return TvHandoffPayload(
                seriesId = id,
                episode = episode,
                positionMs = prefs.getLong("position_ms", 0L).coerceAtLeast(0L),
                seriesTitle = prefs.getString("series_title", "").orEmpty(),
            )
        }
    }
}

data class TvHandoffResponse(
    val accepted: Boolean,
    val message: String,
    val state: String = if (accepted) "playing" else "rejected",
    val deviceId: String = "",
    val displayName: String = "",
    val deviceType: String = "",
    val seriesTitle: String = "",
    val episode: Int = 0,
    val positionMs: Long = 0L,
)

/** Latest handoff result (outbound or inbound), persisted so the user can verify it on MineScreen. */
data class TvHandoffResultRecord(
    val deviceName: String,
    val seriesId: String,
    val episode: Int,
    val success: Boolean,
    val outcomeUnknown: Boolean,
    val message: String,
    val completedAt: Long,
    val deviceType: String = "tv",
    val direction: String = "outbound",
    val seriesTitle: String = "",
    val positionMs: Long = 0L,
) {
    companion object {
        private const val PREFS = "tv_handoff_result"
        private val resultFlow = MutableStateFlow<TvHandoffResultRecord?>(null)
        private var resultFlowInitialized = false

        @Synchronized
        fun observe(context: Context): StateFlow<TvHandoffResultRecord?> {
            if (!resultFlowInitialized) {
                resultFlow.value = load(context)
                resultFlowInitialized = true
            }
            return resultFlow.asStateFlow()
        }

        @Synchronized
        fun save(
            context: Context,
            deviceName: String,
            payload: TvHandoffPayload,
            success: Boolean,
            outcomeUnknown: Boolean,
            message: String,
            deviceType: String = "tv",
            direction: String = "outbound",
            seriesTitle: String = payload.seriesTitle,
        ): TvHandoffResultRecord {
            val fallbackName = RelayDeviceNames.deviceKindLabel(deviceType)
            val record = TvHandoffResultRecord(
                deviceName = deviceName.ifBlank { fallbackName },
                seriesId = payload.seriesId,
                episode = payload.episode,
                success = success,
                outcomeUnknown = outcomeUnknown,
                message = message.ifBlank { if (success) "目标设备已确认开始播放" else "交接失败" },
                completedAt = System.currentTimeMillis(),
                deviceType = deviceType.ifBlank { "tv" },
                direction = direction,
                seriesTitle = seriesTitle.trim(),
                positionMs = payload.positionMs.coerceAtLeast(0L),
            )
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("device_name", record.deviceName)
                .putString("series_id", record.seriesId)
                .putString("series_title", record.seriesTitle)
                .putInt("episode", record.episode)
                .putLong("position_ms", record.positionMs)
                .putBoolean("success", record.success)
                .putBoolean("outcome_unknown", record.outcomeUnknown)
                .putString("message", record.message)
                .putLong("completed_at", record.completedAt)
                .putString("device_type", record.deviceType)
                .putString("direction", record.direction)
                .apply()
            resultFlow.value = record
            resultFlowInitialized = true
            return record
        }

        fun load(context: Context): TvHandoffResultRecord? {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val seriesId = prefs.getString("series_id", null)?.takeIf { it.isNotBlank() } ?: return null
            val episode = prefs.getInt("episode", 0).takeIf { it > 0 } ?: return null
            val completedAt = prefs.getLong("completed_at", 0L).takeIf { it > 0L } ?: return null
            return TvHandoffResultRecord(
                deviceName = prefs.getString("device_name", "设备").orEmpty().ifBlank { "设备" },
                seriesId = seriesId,
                episode = episode,
                success = prefs.getBoolean("success", false),
                outcomeUnknown = prefs.getBoolean("outcome_unknown", false),
                message = prefs.getString("message", "").orEmpty(),
                completedAt = completedAt,
                deviceType = prefs.getString("device_type", "tv").orEmpty().ifBlank { "tv" },
                direction = prefs.getString("direction", "outbound").orEmpty().ifBlank { "outbound" },
                seriesTitle = prefs.getString("series_title", "").orEmpty(),
                positionMs = prefs.getLong("position_ms", 0L).coerceAtLeast(0L),
            )
        }
    }
}

class TvHandoffException(
    message: String,
    val outcomeUnknown: Boolean,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun parsePlayAckResponse(
    line: String,
    expectedTransferId: String,
    expectedDeviceId: String,
    fallbackDisplayName: String,
    fallbackDeviceType: String,
    payload: TvHandoffPayload,
    peerLabel: String,
): TvHandoffResponse {
    val reply = try {
        JSONObject(line)
    } catch (e: Exception) {
        throw TvHandoffException("目标" + peerLabel + "返回了无效回执", true, e)
    }
    if (reply.optInt("protocol", -1) != TvHandoffPayload.PROTOCOL_VERSION) {
        throw TvHandoffException("目标" + peerLabel + "返回了不兼容的协议版本", true)
    }
    if (reply.optString("type").trim() != "play_ack") {
        throw TvHandoffException("目标" + peerLabel + "返回了非预期回执类型", true)
    }
    if (reply.optString("transferId") != expectedTransferId) {
        throw TvHandoffException("目标" + peerLabel + "返回的交接编号不匹配", true)
    }
    val respondingDevice = reply.optString("deviceId").trim()
    if (expectedDeviceId.isNotBlank() && respondingDevice.isNotBlank() && respondingDevice != expectedDeviceId) {
        throw TvHandoffException("响应来自另一台设备，播放结果未知", true)
    }
    val rawState = reply.optString("state").trim()
    val accepted = reply.optBoolean("accepted", false) && rawState == "playing"
    val replyState = rawState.ifBlank { if (accepted) "playing" else "rejected" }
    val replyDisplayName = reply.optString("displayName").trim().ifBlank { fallbackDisplayName }
    val replyDeviceType = reply.optString("deviceType").trim().ifBlank { fallbackDeviceType }
    val replyTitle = reply.optString("seriesTitle").trim().ifBlank { payload.seriesTitle }
    val replyEpisode = reply.optInt("episode", 0).takeIf { it > 0 } ?: payload.episode
    val replyPositionMs = reply.optLong("positionMs", -1L).takeIf { it >= 0L } ?: payload.positionMs
    val message = reply.optString("message").trim().ifBlank {
        if (accepted) {
            val titlePart = replyTitle.takeIf { it.isNotBlank() }?.let { "《" + it + "》" }.orEmpty()
            val positionPart = if (replyPositionMs > 0L) " (" + RelayDeviceNames.formatPositionMs(replyPositionMs) + ")" else ""
            replyDisplayName + " 已开始播放" + titlePart + "第 " + replyEpisode + " 集" + positionPart
        } else {
            "目标" + peerLabel + "无法播放该内容或尚未确认起播"
        }
    }
    return TvHandoffResponse(
        accepted = accepted,
        message = message,
        state = replyState,
        deviceId = respondingDevice.ifBlank { expectedDeviceId },
        displayName = replyDisplayName,
        deviceType = replyDeviceType,
        seriesTitle = replyTitle,
        episode = replyEpisode,
        positionMs = replyPositionMs,
    )
}

internal fun parseDeviceInfoReply(line: String, expectedProbeId: String): PeerDeviceInfo {
    val reply = JSONObject(line)
    if (reply.optInt("protocol", -1) != TvHandoffPayload.PROTOCOL_VERSION) {
        throw IOException("设备信息探测返回了不兼容的协议版本")
    }
    val type = reply.optString("type").trim()
    val replyTransferId = reply.optString("transferId").trim()
    val deviceId = reply.optString("deviceId").trim()

    if (type == "device_info_ack") {
        if (replyTransferId != expectedProbeId) throw IOException("设备信息探测回执编号不匹配")
        if (deviceId.isBlank()) throw IOException("设备信息探测回执未包含设备身份")
        return PeerDeviceInfo(
            deviceId = deviceId,
            displayName = reply.optString("displayName").trim(),
            manufacturer = reply.optString("manufacturer").trim(),
            model = reply.optString("model").trim(),
            shortCode = reply.optString("shortCode").trim(),
            deviceType = reply.optString("deviceType").trim(),
            platform = reply.optString("platform").trim(),
            appName = reply.optString("appName").trim(),
            appVersion = reply.optString("appVersion").trim(),
            legacyReply = false,
        )
    }
    if (type == "play_ack") {
        if (replyTransferId != expectedProbeId) throw IOException("身份探测回执编号不匹配")
        if (deviceId.isBlank()) throw IOException("身份探测回执未包含设备身份")
        return PeerDeviceInfo(deviceId = deviceId, legacyReply = true)
    }
    if (type.isEmpty() && replyTransferId.isEmpty() && deviceId.isNotBlank()) {
        return PeerDeviceInfo(deviceId = deviceId, deviceType = "tv", legacyReply = true)
    }
    throw IOException("设备信息探测返回了无法识别的回执")
}

internal fun queryPeerDeviceInfo(host: String, port: Int, probeId: String = UUID.randomUUID().toString()): PeerDeviceInfo {
    val socket = Socket()
    try {
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), 2_000)
        socket.soTimeout = 2_000
        val request = JSONObject()
            .put("protocol", TvHandoffPayload.PROTOCOL_VERSION)
            .put("type", "device_info")
            .put("transferId", probeId)
            .toString() + "\n"
        socket.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
        val reply = readLineLimited(socket.getInputStream(), 8_192)
            ?: throw IOException("设备信息探测没有收到回执")
        return parseDeviceInfoReply(reply, probeId)
    } finally {
        runCatching { socket.close() }
    }
}

class TvDiscovery(context: Context) {
    companion object {
        const val SERVICE_TYPE = "_hongguotv._tcp."
        const val PHONE_SERVICE_TYPE = "_kaixinguo-handoff._tcp."
        private val SERVICE_TYPES = listOf(SERVICE_TYPE, PHONE_SERVICE_TYPE)
        private const val TAG = "KxgTvDiscovery"

        private val infoProbeExecutor = ThreadPoolExecutor(
            2,
            4,
            15L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(16),
            { task -> Thread(task, "kaixinguo-device-info-probe").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardPolicy(),
        ).apply { allowCoreThreadTimeOut(true) }

        private fun normalizeType(value: String): String =
            value.trimEnd('.').lowercase(Locale.ROOT)
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val localPhoneDeviceId: String
        get() = appContext.getSharedPreferences("phone_handoff_receiver", Context.MODE_PRIVATE)
            .getString("device_id", null).orEmpty().trim()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val devices = ConcurrentHashMap<String, TvDevice>()
    private val discoveryListeners = ConcurrentHashMap<String, NsdManager.DiscoveryListener>()
    private val failedServiceTypes = ConcurrentHashMap.newKeySet<String>()
    private val resolveLock = Any()
    private val pendingResolve = ArrayDeque<NsdServiceInfo>()
    private val queuedNames = HashSet<String>()
    private val discoveredNames = HashSet<String>()
    private var resolvingActive = false
    private var activeResolveName: String? = null
    private var resolveTimeoutTask: Runnable? = null
    private var generation = 0L
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile private var onChanged: ((List<TvDevice>) -> Unit)? = null
    @Volatile private var onError: ((String) -> Unit)? = null

    fun start(changed: (List<TvDevice>) -> Unit, failed: (String) -> Unit) {
        stop()
        val runGen = synchronized(resolveLock) { ++generation }
        devices.clear()
        failedServiceTypes.clear()
        onChanged = changed
        onError = failed
        acquireMulticastLock()

        SERVICE_TYPES.forEach { serviceType ->
            val typeKey = normalizeType(serviceType)
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (normalizeType(serviceInfo.serviceType) != typeKey) return
                    enqueueResolve(serviceInfo, runGen)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    if (!isCurrent(runGen)) return
                    val lostKey = serviceKey(serviceInfo)
                    val isPhone = isPhoneService(serviceInfo.serviceType)
                    synchronized(resolveLock) {
                        discoveredNames.remove(lostKey)
                        pendingResolve.removeIf { serviceKey(it) == lostKey }
                        if (activeResolveName != lostKey) queuedNames.remove(lostKey)
                        removeByServiceNameLocked(serviceInfo.serviceName, isPhone)
                    }
                    publish(runGen)
                }

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (!isCurrent(runGen)) return
                    Log.w(TAG, "Discovery failed for $serviceType ($errorCode)")
                    failedServiceTypes.add(typeKey)
                    runCatching { manager.stopServiceDiscovery(this) }
                    discoveryListeners.remove(typeKey, this)
                    if (failedServiceTypes.size >= SERVICE_TYPES.size) {
                        postError(runGen, "无法搜索局域网接力设备（错误 $errorCode）")
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    runCatching { manager.stopServiceDiscovery(this) }
                    discoveryListeners.remove(typeKey, this)
                }
            }
            discoveryListeners[typeKey] = listener
            try {
                manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to discover $serviceType", e)
                failedServiceTypes.add(typeKey)
                discoveryListeners.remove(typeKey, listener)
                if (failedServiceTypes.size >= SERVICE_TYPES.size) {
                    postError(runGen, e.message ?: "无法启动局域网接力搜索")
                }
            }
        }
    }

    fun stop() {
        val listeners = discoveryListeners.values.toList()
        discoveryListeners.clear()
        synchronized(resolveLock) {
            generation++
            resolveTimeoutTask?.let(mainHandler::removeCallbacks)
            resolveTimeoutTask = null
            pendingResolve.clear()
            queuedNames.clear()
            discoveredNames.clear()
            resolvingActive = false
            activeResolveName = null
        }
        onChanged = null
        onError = null
        listeners.forEach { listener -> runCatching { manager.stopServiceDiscovery(listener) } }
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifi.createMulticastLock(TAG).apply { setReferenceCounted(false) }
            multicastLock = lock
            lock.acquire()
        }.onFailure {
            multicastLock = null
            Log.w(TAG, "Unable to acquire multicast lock", it)
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        multicastLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo, runGen: Long) {
        val key = serviceKey(serviceInfo)
        val next = synchronized(resolveLock) {
            if (generation != runGen) return
            discoveredNames.add(key)
            if (!queuedNames.add(key)) return
            pendingResolve.addLast(serviceInfo)
            if (resolvingActive) null
            else {
                resolvingActive = true
                pendingResolve.removeFirst().also { activeResolveName = serviceKey(it) }
            }
        }
        if (next != null) resolveNext(next, runGen)
    }

    private fun resolveNext(serviceInfo: NsdServiceInfo, runGen: Long) {
        val sourceKey = serviceKey(serviceInfo)
        val completed = AtomicBoolean(false)
        var timeoutTask: Runnable? = null
        val task = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            synchronized(resolveLock) {
                if (resolveTimeoutTask === timeoutTask) resolveTimeoutTask = null
            }
            Log.w(TAG, "Resolve timed out: ${serviceInfo.serviceName}")
            finishAndPump(sourceKey, runGen)
        }
        timeoutTask = task
        synchronized(resolveLock) {
            if (generation != runGen || activeResolveName != sourceKey) return
            resolveTimeoutTask?.let(mainHandler::removeCallbacks)
            resolveTimeoutTask = task
        }
        mainHandler.postDelayed(task, 4_000L)

        fun completeResolution() {
            mainHandler.removeCallbacks(task)
            synchronized(resolveLock) {
                if (resolveTimeoutTask === task) resolveTimeoutTask = null
            }
        }

        try {
            @Suppress("DEPRECATION")
            manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    if (!completed.compareAndSet(false, true)) return
                    completeResolution()
                    Log.d(TAG, "Resolve failed: ${info.serviceName} ($errorCode)")
                    finishAndPump(sourceKey, runGen)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    if (!completed.compareAndSet(false, true)) return
                    completeResolution()
                    val host = preferredHostAddress(info)
                    val port = info.port
                    var deviceToHydrate: TvDevice? = null
                    var published = false
                    if (!host.isNullOrBlank() && port in 1..65535) {
                        val txtCount = runCatching { info.attributes.size }.getOrDefault(-1)
                        val phone = isPhoneService(info.serviceType)
                        val txtDeviceType = attribute(info, "devicetype").ifBlank { if (phone) "phone" else "tv" }
                        val rawDeviceId = attribute(info, "deviceid")
                        val selfPrefix = localPhoneDeviceId.replace("-", "").take(8)
                        val isSelf = phone && (
                            (localPhoneDeviceId.isNotEmpty() && rawDeviceId == localPhoneDeviceId) ||
                                (selfPrefix.isNotEmpty() && info.serviceName.equals("kaixinguo-$selfPrefix", ignoreCase = true))
                            )
                        if (!isSelf) {
                            val appName = attribute(info, "app").ifBlank {
                                RelayDeviceNames.inferAppNameFromService(info.serviceName, txtDeviceType)
                            }
                            val device = TvDevice(
                                deviceId = rawDeviceId,
                                displayName = RelayDeviceNames.discoveredDisplayName(
                                    attribute(info, "label"), attribute(info, "manufacturer"),
                                    attribute(info, "model"), txtDeviceType != "tv", info.serviceName,
                                ),
                                manufacturer = attribute(info, "manufacturer"),
                                model = attribute(info, "model"),
                                shortCode = attribute(info, "code"),
                                serviceName = info.serviceName,
                                host = host,
                                port = port,
                                isPhone = txtDeviceType != "tv",
                                deviceType = txtDeviceType,
                                platform = attribute(info, "platform"),
                                appName = appName,
                                infoHydrated = txtCount > 0 && rawDeviceId.isNotBlank(),
                            )
                            synchronized(resolveLock) {
                                if (generation == runGen && sourceKey in discoveredNames) {
                                    removeByServiceNameLocked(device.serviceName, phone)
                                    devices[device.key] = device
                                    published = true
                                    if (shouldHydrateViaTcp(device, txtCount)) {
                                        deviceToHydrate = device
                                    }
                                    if (DebugCenter.isEnabled(DebugCategory.HANDOFF)) {
                                        DebugCenter.record(
                                            DebugCategory.HANDOFF,
                                            "nsd_resolved type=" + device.deviceType + " service=" + device.serviceName +
                                                " host=" + device.host + ":" + device.port + " label=" + device.displayName +
                                                " txt=" + txtCount + " fp=" + DebugCenter.shortFingerprint(device.deviceId),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (published) publish(runGen)
                    deviceToHydrate?.let { hydrateViaTcp(it, sourceKey, isPhoneService(info.serviceType), runGen) }
                    finishAndPump(sourceKey, runGen)
                }
            })
        } catch (e: Exception) {
            if (!completed.compareAndSet(false, true)) return
            completeResolution()
            Log.w(TAG, "Unable to resolve ${serviceInfo.serviceName}", e)
            finishAndPump(sourceKey, runGen)
        }
    }

    private fun preferredHostAddress(info: NsdServiceInfo): String? {
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { info.hostAddresses }.getOrNull().orEmpty()
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        val selected = candidates.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?: candidates.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?: candidates.firstOrNull { !it.isLoopbackAddress }
            ?: candidates.firstOrNull()
        // Keep an IPv6 scope ID if IPv4 is unavailable; link-local IPv6 needs it.
        return selected?.hostAddress?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun shouldHydrateViaTcp(device: TvDevice, txtCount: Int): Boolean =
        txtCount <= 0 ||
            device.deviceId.isBlank() ||
            device.shortCode.isBlank() ||
            device.model.isBlank() ||
            device.appName.isBlank()

    private fun hydrateViaTcp(initial: TvDevice, sourceKey: String, discoveredAsPhone: Boolean, runGen: Long) {
        infoProbeExecutor.execute {
            if (!isCurrent(runGen)) return@execute
            val probed = runCatching { queryPeerDeviceInfo(initial.host, initial.port) }.getOrNull() ?: return@execute
            var changed = false
            synchronized(resolveLock) {
                if (generation != runGen || sourceKey !in discoveredNames) return@execute
                val mergedId = probed.deviceId.ifBlank { initial.deviceId }
                val mergedType = probed.deviceType.ifBlank { initial.deviceType }
                if (discoveredAsPhone && localPhoneDeviceId.isNotEmpty() && mergedId == localPhoneDeviceId) {
                    removeByServiceNameLocked(initial.serviceName, true)
                    changed = true
                } else {
                    val mergedManufacturer = probed.manufacturer.ifBlank { initial.manufacturer }
                    val mergedModel = probed.model.ifBlank { initial.model }
                    val mergedShortCode = probed.shortCode.ifBlank { initial.shortCode }
                    val mergedAppName = probed.appName.ifBlank { initial.appName }
                    val initialWasFallbackServiceName =
                        initial.model.isBlank() && !initial.infoHydrated &&
                            (initial.displayName == initial.serviceName ||
                                initial.displayName.startsWith("开心果 (") ||
                                initial.displayName.startsWith("贝小果 ("))
                    val fallbackLabel = if (initialWasFallbackServiceName && mergedModel.isNotBlank()) {
                        ""
                    } else {
                        initial.displayName
                    }
                    val mergedDisplayName = RelayDeviceNames.discoveredDisplayName(
                        label = probed.displayName.ifBlank { fallbackLabel },
                        manufacturer = mergedManufacturer,
                        model = mergedModel,
                        isPhone = mergedType != "tv",
                        serviceName = initial.serviceName,
                    )
                    val enriched = initial.copy(
                        deviceId = mergedId,
                        displayName = mergedDisplayName,
                        manufacturer = mergedManufacturer,
                        model = mergedModel,
                        shortCode = mergedShortCode,
                        isPhone = mergedType != "tv",
                        deviceType = mergedType,
                        platform = probed.platform.ifBlank { initial.platform },
                        appName = mergedAppName,
                        infoHydrated = true,
                    )
                    removeByServiceNameLocked(initial.serviceName, discoveredAsPhone)
                    devices[enriched.key] = enriched
                    changed = true
                }
            }
            if (changed) publish(runGen)
        }
    }

    private fun removeByServiceNameLocked(serviceName: String, discoveredAsPhone: Boolean) {
        devices.entries.removeIf {
            it.value.serviceName == serviceName && (if (discoveredAsPhone) !it.value.isTv else it.value.isTv)
        }
    }

    private fun finishAndPump(finishedName: String, runGen: Long) {
        val next = synchronized(resolveLock) {
            if (generation != runGen) return
            queuedNames.remove(finishedName)
            if (activeResolveName == finishedName) activeResolveName = null
            if (pendingResolve.isEmpty()) {
                resolvingActive = false
                null
            } else {
                pendingResolve.removeFirst().also { activeResolveName = serviceKey(it) }
            }
        }
        if (next != null) resolveNext(next, runGen)
    }

    private fun serviceKey(info: NsdServiceInfo): String =
        "${normalizeType(info.serviceType)}|${info.serviceName}"

    private fun isPhoneService(serviceType: String): Boolean =
        normalizeType(serviceType) == normalizeType(PHONE_SERVICE_TYPE)

    private fun isCurrent(runGen: Long): Boolean = synchronized(resolveLock) { generation == runGen }

    private fun publish(runGen: Long) {
        val snapshot = devices.values.sortedBy {
            (if (it.isTv) "0" else "1") + it.displayName.lowercase(Locale.ROOT)
        }
        mainHandler.post { if (isCurrent(runGen)) onChanged?.invoke(snapshot) }
    }

    private fun postError(runGen: Long, message: String) {
        mainHandler.post { if (isCurrent(runGen)) onError?.invoke(message) }
    }

    private fun attribute(info: NsdServiceInfo, key: String): String = runCatching {
        val raw = info.attributes[key]
            ?: info.attributes.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        raw?.toString(Charsets.UTF_8).orEmpty()
    }.getOrDefault("").trim()
}

/** Reads one newline-terminated reply without unbounded readLine allocation. */
internal fun readLineLimited(input: InputStream, maxBytes: Int): String? {
    require(maxBytes >= 0)
    val buffered = BufferedInputStream(input, 4096)
    val output = ByteArrayOutputStream(minOf(maxBytes, 4096))
    while (true) {
        val value = buffered.read()
        if (value < 0) return output.toByteArray().takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8)
        if (value == '\n'.code) return output.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
        if (output.size() >= maxBytes) throw TvHandoffException("接力设备返回的数据过长", true)
        output.write(value)
    }
}

object TvHandoffClient {
    suspend fun send(device: TvDevice, payload: TvHandoffPayload): TvHandoffResponse =
        withContext(Dispatchers.IO) {
            val transferId = UUID.randomUUID().toString()
            var targetDeviceId = device.deviceId.trim()
            var targetDisplayName = device.displayName
            var targetDeviceType = device.deviceType
            val peerLabel = device.kindLabel
            val transferFp = DebugCenter.shortFingerprint(transferId)
            val socket = Socket()
            var requestSent = false
            try {
                if (targetDeviceId.isBlank()) {
                    val probed = try {
                        queryPeerDeviceInfo(device.host, device.port)
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (!device.isTv) {
                            throw TvHandoffException("无法读取${peerLabel}接力身份，尚未发送播放任务", false, error)
                        } else {
                            null
                        }
                    }
                    if (probed != null) {
                        targetDeviceId = probed.deviceId
                        if (probed.displayName.isNotBlank()) targetDisplayName = probed.displayName
                        if (probed.deviceType.isNotBlank()) targetDeviceType = probed.deviceType
                    }
                }

                DebugCenter.record(
                    DebugCategory.HANDOFF,
                    "send_start type=" + device.deviceType + " host=" + device.host + ":" + device.port +
                        " target_fp=" + DebugCenter.shortFingerprint(targetDeviceId) + " transfer_fp=" + transferFp +
                        " series=" + payload.seriesId + " ep=" + payload.episode + " pos_ms=" + payload.positionMs,
                )
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(device.host, device.port), 4_000)
                socket.soTimeout = 42_000
                val body = payload.toJson(transferId, targetDeviceId).toString() + "\n"
                socket.getOutputStream().write(body.toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                requestSent = true

                val line = readLineLimited(socket.getInputStream(), 8_192)
                    ?: throw TvHandoffException("目标${peerLabel}没有返回交接结果", true)
                val parsed = parsePlayAckResponse(
                    line = line,
                    expectedTransferId = transferId,
                    expectedDeviceId = targetDeviceId,
                    fallbackDisplayName = targetDisplayName,
                    fallbackDeviceType = targetDeviceType,
                    payload = payload,
                    peerLabel = peerLabel,
                )
                DebugCenter.record(
                    DebugCategory.HANDOFF,
                    "send_ack transfer_fp=" + transferFp + " accepted=" + parsed.accepted + " state=" + parsed.state +
                        " resp_fp=" + DebugCenter.shortFingerprint(parsed.deviceId) + " message=" + parsed.message,
                )
                parsed
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: TvHandoffException) {
                DebugCenter.record(
                    DebugCategory.HANDOFF,
                    "send_failed transfer_fp=" + transferFp + " outcome_unknown=" + e.outcomeUnknown +
                        " error=" + DebugCenter.errorTypeChain(e.cause ?: e),
                )
                throw e
            } catch (e: SocketTimeoutException) {
                DebugCenter.record(
                    DebugCategory.HANDOFF,
                    "send_timeout transfer_fp=" + transferFp + " request_sent=" + requestSent +
                        " error=" + DebugCenter.errorTypeChain(e),
                )
                throw TvHandoffException(
                    if (requestSent) "目标${peerLabel}可能已经开始播放，但回执超时；请检查目标设备" else "连接${peerLabel}超时",
                    outcomeUnknown = requestSent,
                    cause = e,
                )
            } catch (e: Exception) {
                DebugCenter.record(
                    DebugCategory.HANDOFF,
                    "send_error transfer_fp=" + transferFp + " request_sent=" + requestSent +
                        " error=" + DebugCenter.errorTypeChain(e),
                )
                throw TvHandoffException(
                    if (requestSent) "连接中断，目标${peerLabel}是否开始播放暂时无法确认" else (e.message ?: "无法连接$peerLabel"),
                    outcomeUnknown = requestSent,
                    cause = e,
                )
            } finally {
                runCatching { socket.close() }
            }
        }
}
