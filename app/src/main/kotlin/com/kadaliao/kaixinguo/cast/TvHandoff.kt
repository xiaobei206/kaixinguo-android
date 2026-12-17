package com.kadaliao.kaixinguo.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
) {
    val key: String get() = deviceId.ifBlank { serviceName }
    val detail: String
        get() = RelayDeviceNames.detail(displayName, manufacturer, model, shortCode, isPhone)
}

data class TvHandoffPayload(
    val seriesId: String,
    val episode: Int,
    val positionMs: Long,
) {
    fun toJson(transferId: String, targetDeviceId: String) = JSONObject()
        .put("protocol", PROTOCOL_VERSION)
        .put("type", "play")
        .put("transferId", transferId)
        .put("targetDeviceId", targetDeviceId)
        .put("seriesId", seriesId)
        .put("episode", episode)
        .put("positionMs", positionMs.coerceAtLeast(0L))

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("series_id", seriesId)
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
            return TvHandoffPayload(id, episode, prefs.getLong("position_ms", 0L).coerceAtLeast(0L))
        }
    }
}

data class TvHandoffResponse(val accepted: Boolean, val message: String)

/** Latest TV handoff result, persisted so the user can verify it after the chooser closes. */
data class TvHandoffResultRecord(
    val deviceName: String,
    val seriesId: String,
    val episode: Int,
    val success: Boolean,
    val outcomeUnknown: Boolean,
    val message: String,
    val completedAt: Long,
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
        ): TvHandoffResultRecord {
            val record = TvHandoffResultRecord(
                deviceName = deviceName.ifBlank { "电视" },
                seriesId = payload.seriesId,
                episode = payload.episode,
                success = success,
                outcomeUnknown = outcomeUnknown,
                message = message.ifBlank { if (success) "电视已确认开始播放" else "交接失败" },
                completedAt = System.currentTimeMillis(),
            )
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("device_name", record.deviceName)
                .putString("series_id", record.seriesId)
                .putInt("episode", record.episode)
                .putBoolean("success", record.success)
                .putBoolean("outcome_unknown", record.outcomeUnknown)
                .putString("message", record.message)
                .putLong("completed_at", record.completedAt)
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
                deviceName = prefs.getString("device_name", "电视").orEmpty().ifBlank { "电视" },
                seriesId = seriesId,
                episode = episode,
                success = prefs.getBoolean("success", false),
                outcomeUnknown = prefs.getBoolean("outcome_unknown", false),
                message = prefs.getString("message", "").orEmpty(),
                completedAt = completedAt,
            )
        }
    }
}

class TvHandoffException(
    message: String,
    val outcomeUnknown: Boolean,
    cause: Throwable? = null,
) : Exception(message, cause)

class TvDiscovery(context: Context) {
    companion object {
        const val SERVICE_TYPE = "_hongguotv._tcp."
        const val PHONE_SERVICE_TYPE = "_kaixinguo-handoff._tcp."
        private val SERVICE_TYPES = listOf(SERVICE_TYPE, PHONE_SERVICE_TYPE)
        private const val TAG = "KxgTvDiscovery"

        private fun normalizeType(value: String): String =
            value.trimEnd('.').lowercase()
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

    @Volatile private var onChanged: ((List<TvDevice>) -> Unit)? = null
    @Volatile private var onError: ((String) -> Unit)? = null

    fun start(changed: (List<TvDevice>) -> Unit, failed: (String) -> Unit) {
        stop()
        val runGen = synchronized(resolveLock) { ++generation }
        devices.clear()
        failedServiceTypes.clear()
        onChanged = changed
        onError = failed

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
                    devices.entries.removeIf {
                        it.value.serviceName == serviceInfo.serviceName && it.value.isPhone == isPhone
                    }
                    synchronized(resolveLock) {
                        discoveredNames.remove(lostKey)
                        pendingResolve.removeIf { serviceKey(it) == lostKey }
                        if (activeResolveName != lostKey) queuedNames.remove(lostKey)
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
        listeners.forEach { listener -> runCatching { manager.stopServiceDiscovery(listener) } }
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
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var timeoutTask: Runnable
        timeoutTask = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            synchronized(resolveLock) {
                if (resolveTimeoutTask === timeoutTask) resolveTimeoutTask = null
            }
            Log.w(TAG, "Resolve timed out: ${serviceInfo.serviceName}")
            finishAndPump(sourceKey, runGen)
        }
        synchronized(resolveLock) {
            if (generation != runGen || activeResolveName != sourceKey) return
            resolveTimeoutTask?.let(mainHandler::removeCallbacks)
            resolveTimeoutTask = timeoutTask
        }
        mainHandler.postDelayed(timeoutTask, 4_000L)

        fun completeResolution() {
            mainHandler.removeCallbacks(timeoutTask)
            synchronized(resolveLock) {
                if (resolveTimeoutTask === timeoutTask) resolveTimeoutTask = null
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
                    val host = info.host?.hostAddress
                    val shouldPublish = synchronized(resolveLock) {
                        generation == runGen && sourceKey in discoveredNames
                    }
                    if (host != null && shouldPublish) {
                        val phone = isPhoneService(info.serviceType)
                        val deviceId = attribute(info, "deviceid").ifBlank { info.serviceName }
                        if (phone && localPhoneDeviceId.isNotEmpty() && deviceId == localPhoneDeviceId) {
                            finishAndPump(sourceKey, runGen)
                            return
                        }
                        val device = TvDevice(
                            deviceId = deviceId,
                            displayName = RelayDeviceNames.discoveredDisplayName(
                                attribute(info, "label"), attribute(info, "manufacturer"),
                                attribute(info, "model"), phone, info.serviceName,
                            ),
                            manufacturer = attribute(info, "manufacturer"),
                            model = attribute(info, "model"),
                            shortCode = attribute(info, "code"),
                            serviceName = info.serviceName,
                            host = host,
                            port = info.port,
                            isPhone = phone,
                        )
                        devices[device.key] = device
                        publish(runGen)
                    }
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
        val snapshot = devices.values.sortedBy { it.displayName.lowercase() }
        mainHandler.post { if (isCurrent(runGen)) onChanged?.invoke(snapshot) }
    }

    private fun postError(runGen: Long, message: String) {
        mainHandler.post { if (isCurrent(runGen)) onError?.invoke(message) }
    }

    private fun attribute(info: NsdServiceInfo, key: String): String =
        runCatching { info.attributes[key]?.toString(Charsets.UTF_8).orEmpty() }.getOrDefault("").trim()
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
            val socket = Socket()
            var requestSent = false
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(device.host, device.port), 4_000)
                socket.soTimeout = 42_000
                val body = payload.toJson(transferId, device.deviceId).toString() + "\n"
                socket.getOutputStream().write(body.toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                requestSent = true

                val line = readLineLimited(socket.getInputStream(), 8_192)
                    ?: throw TvHandoffException("接力设备没有返回交接结果", true)
                val reply = JSONObject(line)
                if (reply.optString("transferId") != transferId) {
                    throw TvHandoffException("电视返回的交接编号不匹配", true)
                }
                val respondingDevice = reply.optString("deviceId")
                if (respondingDevice.isNotBlank() && respondingDevice != device.deviceId) {
                    throw TvHandoffException("响应来自另一台设备，播放结果未知", true)
                }
                TvHandoffResponse(
                    accepted = reply.optBoolean("accepted", false),
                    message = reply.optString("message").ifBlank {
                        if (reply.optBoolean("accepted")) "电视已开始播放" else "电视无法播放该内容"
                    },
                )
            } catch (e: TvHandoffException) {
                throw e
            } catch (e: SocketTimeoutException) {
                throw TvHandoffException(
                    if (requestSent) "接力设备可能已经开始播放，但回执超时；请检查目标设备" else "连接接力设备超时",
                    outcomeUnknown = requestSent,
                    cause = e,
                )
            } catch (e: Exception) {
                throw TvHandoffException(
                    if (requestSent) "连接中断，目标设备是否开始播放暂时无法确认" else (e.message ?: "无法连接接力设备"),
                    outcomeUnknown = requestSent,
                    cause = e,
                )
            } finally {
                runCatching { socket.close() }
            }
        }
}
