package com.kadaliao.kaixinguo.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class PhoneHandoffRequest(
    val transferId: String,
    val payload: TvHandoffPayload,
    val remoteHost: String = "",
)

data class PhoneHandoffDeviceInfoRequest(
    val transferId: String,
)

data class PhoneHandoffReply(
    val transferId: String,
    val accepted: Boolean,
    val message: String,
    val state: String = if (accepted) "playing" else "rejected",
    val seriesId: String = "",
    val seriesTitle: String = "",
    val episode: Int = 0,
    val positionMs: Long = 0L,
)

private const val PHONE_HANDOFF_PROTOCOL = 1
private const val PHONE_HANDOFF_MAX_REQUEST_BYTES = 8 * 1024
private const val PHONE_HANDOFF_MAX_POSITION_MS = 7L * 24L * 60L * 60L * 1000L

internal fun parsePhoneDeviceInfoRequest(raw: String): PhoneHandoffDeviceInfoRequest? {
    if (raw.toByteArray(Charsets.UTF_8).size > PHONE_HANDOFF_MAX_REQUEST_BYTES) return null
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    if (json.optInt("protocol", -1) != PHONE_HANDOFF_PROTOCOL || json.optString("type") != "device_info") {
        return null
    }
    val rawTransferId = json.optString("transferId")
    if (rawTransferId.isEmpty() || rawTransferId.length > 80 ||
        rawTransferId.any { Character.isISOControl(it) }
    ) return null
    val transferId = rawTransferId.trim()
    if (transferId.isEmpty()) return null
    return PhoneHandoffDeviceInfoRequest(transferId)
}

/** Strictly parses the shared, line-oriented play command before it reaches the player. */
internal fun parsePhoneHandoffRequest(raw: String, expectedDeviceId: String): PhoneHandoffRequest? {
    if (expectedDeviceId.isBlank() || raw.toByteArray(Charsets.UTF_8).size > PHONE_HANDOFF_MAX_REQUEST_BYTES) {
        return null
    }
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    val rawTransferId = json.optString("transferId")
    if (rawTransferId.isEmpty() || rawTransferId.length > 80 ||
        rawTransferId.any { Character.isISOControl(it) }
    ) return null
    val transferId = rawTransferId.trim()
    val targetDeviceId = json.optString("targetDeviceId").trim()
    val seriesId = json.optString("seriesId").trim()
    val episode = json.optInt("episode", -1)
    val positionMs = json.optLong("positionMs", -1L)
    if (json.optInt("protocol", -1) != PHONE_HANDOFF_PROTOCOL ||
        json.optString("type") != "play" ||
        transferId.isEmpty() ||
        targetDeviceId != expectedDeviceId ||
        seriesId.isEmpty() || seriesId.length > 256 ||
        seriesId.any { Character.isISOControl(it) } ||
        episode !in 1..100_000 ||
        positionMs !in 0L..PHONE_HANDOFF_MAX_POSITION_MS
    ) {
        return null
    }
    return PhoneHandoffRequest(
        transferId = transferId,
        payload = TvHandoffPayload(
            seriesId = seriesId,
            episode = episode,
            positionMs = positionMs,
            seriesTitle = cleanOptional(json.optString("seriesTitle"), 120),
            senderName = cleanOptional(json.optString("senderName"), 60),
            senderDeviceId = cleanOptional(json.optString("senderDeviceId"), 80),
            senderDeviceType = cleanOptional(json.optString("senderDeviceType"), 24),
        ),
    )
}

private fun cleanOptional(raw: String, maxLength: Int): String =
    raw.replace('\r', ' ').replace('\n', ' ').trim().take(maxLength)

/**
 * Advertises this foreground app as a receiver for the unified cross-device handoff protocol.
 * Responds to side-effect-free `device_info` probes and waits for real playback confirmation
 * before replying to `play` commands.
 */
class PhoneHandoffReceiver(context: Context) {
    companion object {
        const val SERVICE_TYPE = "_kaixinguo-handoff._tcp."
        private const val TAG = "KxgPhoneHandoffRx"
        private const val PREFS = "phone_handoff_receiver"
        private const val MAX_HANDLED_TRANSFERS = 128
        private const val TRANSFER_TTL_MS = 5 * 60 * 1000L

        private fun normalizeDeviceId(value: String): String = value.trim()

        fun getOrCreateDeviceId(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existing = prefs.getString("device_id", null)?.let(::normalizeDeviceId)
                ?.takeIf { it.isNotBlank() }
            if (existing != null) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString("device_id", created).apply()
            return created
        }
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val mainHandler = Handler(Looper.getMainLooper())
    val deviceId: String = getOrCreateDeviceId(app)
    val shortCode: String = deviceId.replace("-", "").takeLast(6)
    val displayName: String = RelayDeviceNames.currentPhoneModel().take(60)
    val deviceType: String = RelayDeviceNames.currentDeviceType(app)
    private val appVersion: String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private val acceptExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kaixinguo-handoff-accept").apply { isDaemon = true }
    }
    private val clientExecutor = ThreadPoolExecutor(
        2,
        6,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { task -> Thread(task, "kaixinguo-handoff-client").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val handledTransfers = LinkedHashMap<String, Long>()
    private val transferLock = Any()

    private val started = AtomicBoolean(false)
    private val lifecycleLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var onPlay: ((PhoneHandoffRequest, (PhoneHandoffReply) -> Unit) -> Unit)? = null
    @Volatile private var onFailure: ((String) -> Unit)? = null
    private val pendingReplies = ConcurrentHashMap<String, (PhoneHandoffReply) -> Unit>()

    fun start(
        onPlay: (PhoneHandoffRequest, (PhoneHandoffReply) -> Unit) -> Unit,
        onFailure: (String) -> Unit = {},
    ) {
        if (!started.compareAndSet(false, true)) return
        this.onPlay = onPlay
        this.onFailure = onFailure
        acceptExecutor.execute {
            var bound: ServerSocket? = null
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(0))
                }
                val mayRun = synchronized(lifecycleLock) {
                    if (!started.get()) false else {
                        server = socket
                        true
                    }
                }
                if (!mayRun) {
                    runCatching { socket.close() }
                    return@execute
                }
                bound = socket
                DebugCenter.record(DebugCategory.HANDOFF, "receiver_bound port=" + socket.localPort + " label=" + displayName + " self_fp=" + DebugCenter.shortFingerprint(deviceId))
                registerService(socket.localPort)
                while (started.get() && !socket.isClosed) {
                    val client = socket.accept()
                    try {
                        clientExecutor.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        runCatching {
                            writePlayReply(
                                client,
                                PhoneHandoffReply("", false, "当前设备接力请求过多，请稍后重试", state = "busy"),
                            )
                        }
                        runCatching { client.close() }
                    }
                }
            } catch (e: Exception) {
                if (started.get()) {
                    Log.e(TAG, "handoff receiver stopped", e)
                    postFailure(e.message ?: "无法启动接力接收")
                }
            } finally {
                bound?.let { socket ->
                    synchronized(lifecycleLock) { if (server === socket) server = null }
                    runCatching { socket.close() }
                }
            }
        }
    }

    fun stop(cancelReason: String = "$displayName 已退到后台，接力已中止") {
        val (oldRegistration, oldServer, waiting) = synchronized(lifecycleLock) {
            started.set(false)
            val currentRegistration = registration
            val currentServer = server
            registration = null
            server = null
            onPlay = null
            onFailure = null
            // Admission and draining share this lock, so no callback can be inserted behind the drain.
            val drained = pendingReplies.entries.mapNotNull { (transferId, replyCallback) ->
                if (pendingReplies.remove(transferId, replyCallback)) transferId to replyCallback else null
            }
            Triple(currentRegistration, currentServer, drained)
        }
        oldRegistration?.let { listener -> runCatching { nsd.unregisterService(listener) } }
        runCatching { oldServer?.close() }
        waiting.forEach { (transferId, replyCallback) ->
            runCatching {
                replyCallback(PhoneHandoffReply(transferId, false, cancelReason, state = "cancelled"))
            }
        }
        acceptExecutor.shutdownNow()
        // Keep handleClient workers alive long enough to write a cancelled acknowledgement.
        clientExecutor.shutdown()
    }

    private fun registerService(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = "kaixinguo-" + deviceId.replace("-", "").take(8)
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("label", displayName)
            setAttribute("deviceid", deviceId)
            setAttribute("manufacturer", Build.MANUFACTURER.take(60))
            setAttribute("model", displayName)
            setAttribute("code", shortCode)
            setAttribute("devicetype", deviceType)
            setAttribute("platform", "android")
            setAttribute("app", "开心果")
            if (appVersion.isNotBlank()) setAttribute("version", appVersion)
            setAttribute("protocol", PHONE_HANDOFF_PROTOCOL.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                if (!started.get()) {
                    runCatching { nsd.unregisterService(this) }
                } else {
                    Log.i(TAG, "handoff receiver advertised: ${serviceInfo.serviceName} as $displayName")
                }
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "handoff registration failed: $errorCode")
                DebugCenter.record(DebugCategory.HANDOFF, "receiver_register_failed code=" + errorCode)
                postFailure("无法发布接力设备（错误 $errorCode）")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "handoff receiver stopped")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "handoff unregister failed: $errorCode")
            }
        }
        val shouldRegister = synchronized(lifecycleLock) {
            if (!started.get()) false else {
                registration = listener
                true
            }
        }
        if (!shouldRegister) return
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            synchronized(lifecycleLock) { if (registration === listener) registration = null }
            Log.e(TAG, "unable to advertise handoff receiver", e)
            postFailure(e.message ?: "无法发布接力设备")
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            var transferId = ""
            val remoteHost = client.inetAddress?.hostAddress?.substringBefore('%')?.trim().orEmpty()
            try {
                client.soTimeout = 5_000
                val line = readRequestLine(client) ?: run {
                    writePlayReply(client, PhoneHandoffReply(transferId, false, "接力请求为空", state = "rejected"))
                    return
                }

                // 1. Handle side-effect-free `device_info` probes immediately.
                val infoRequest = parsePhoneDeviceInfoRequest(line)
                if (infoRequest != null) {
                    DebugCenter.record(DebugCategory.HANDOFF, "receiver_device_info remote=" + remoteHost + " probe_fp=" + DebugCenter.shortFingerprint(infoRequest.transferId))
                    writeDeviceInfoReply(client, infoRequest.transferId)
                    return
                }

                // 2. Parse `play` command.
                transferId = runCatching { sanitizeHandoffTransferId(JSONObject(line).optString("transferId")) }.getOrDefault("")
                val parsed = parsePhoneHandoffRequest(line, deviceId)
                if (parsed == null) {
                    writePlayReply(
                        client,
                        PhoneHandoffReply(transferId, false, "接力请求无效或目标设备不匹配", state = "rejected"),
                    )
                    return
                }
                val request = parsed.copy(remoteHost = remoteHost)
                if (claimTransfer(request.transferId)) {
                    DebugCenter.record(DebugCategory.HANDOFF, "receiver_duplicate remote=" + remoteHost + " transfer_fp=" + DebugCenter.shortFingerprint(request.transferId))
                    writePlayReply(
                        client,
                        PhoneHandoffReply(
                            transferId = request.transferId,
                            accepted = false,
                            message = "已抑制重复接力请求；为避免假回执，不会把重复请求标记为播放成功",
                            state = "duplicate",
                            seriesId = request.payload.seriesId,
                            seriesTitle = request.payload.seriesTitle,
                            episode = request.payload.episode,
                            positionMs = request.payload.positionMs,
                        ),
                    )
                    return
                }

                // 3. Wait for actual player confirmation before sending `play_ack`.
                client.soTimeout = 40_000
                val latch = CountDownLatch(1)
                val completed = AtomicBoolean(false)
                val replyRef = AtomicReference<PhoneHandoffReply?>(null)
                val callback: (PhoneHandoffReply) -> Unit = { reply ->
                    pendingReplies.remove(request.transferId)
                    if (completed.compareAndSet(false, true)) {
                        replyRef.set(reply)
                        latch.countDown()
                    }
                }
                try {
                    // Serialize admission and pending registration with stop().
                    val activeHandler = synchronized(lifecycleLock) {
                        val currentHandler = onPlay
                        if (!started.get() || currentHandler == null) {
                            null
                        } else {
                            pendingReplies[request.transferId] = callback
                            currentHandler
                        }
                    }
                    if (activeHandler == null) {
                        callback(PhoneHandoffReply(
                            request.transferId, false, "$displayName 接力接收已关闭", state = "cancelled",
                        ))
                    } else {
                        activeHandler(request, callback)
                    }
                    val finished = latch.await(37, TimeUnit.SECONDS)
                    val finalReply = if (finished) {
                        replyRef.get() ?: PhoneHandoffReply(
                            request.transferId, false, "$displayName 未完成播放确认", state = "failed",
                        )
                    } else {
                        PhoneHandoffReply(
                            request.transferId, false, "$displayName 加载视频超时，请检查网络或重试", state = "timeout",
                        )
                    }
                    DebugCenter.record(DebugCategory.HANDOFF, "receiver_replied remote=" + remoteHost + " transfer_fp=" + DebugCenter.shortFingerprint(request.transferId) + " accepted=" + finalReply.accepted + " state=" + finalReply.state)
                    writePlayReply(
                        client,
                        finalReply.copy(
                            seriesId = finalReply.seriesId.ifBlank { request.payload.seriesId },
                            seriesTitle = finalReply.seriesTitle.ifBlank { request.payload.seriesTitle },
                            episode = if (finalReply.episode > 0) finalReply.episode else request.payload.episode,
                            positionMs = if (finalReply.positionMs > 0L) finalReply.positionMs else request.payload.positionMs,
                        ),
                    )
                } finally {
                    pendingReplies.remove(request.transferId, callback)
                }
            } catch (e: Exception) {
                Log.w(TAG, "handoff request rejected", e)
                runCatching {
                    writePlayReply(client, PhoneHandoffReply(transferId, false, "接力请求处理失败", state = "failed"))
                }
            }
        }
    }

    /** Returns true for a recently handled transfer ID and bounds the in-memory dedupe table. */
    private fun claimTransfer(transferId: String): Boolean = synchronized(transferLock) {
        val now = SystemClock.elapsedRealtime()
        val iterator = handledTransfers.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > TRANSFER_TTL_MS) iterator.remove()
        }
        if (handledTransfers.containsKey(transferId)) return@synchronized true
        handledTransfers[transferId] = now
        while (handledTransfers.size > MAX_HANDLED_TRANSFERS) {
            val oldest = handledTransfers.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
        false
    }

    private fun readRequestLine(socket: Socket): String? {
        val output = ByteArrayOutputStream(512)
        val input = BufferedInputStream(socket.getInputStream(), 2048)
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (output.size() == 0) null else output.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
            if (byte == '\n'.code) return output.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
            if (output.size() >= PHONE_HANDOFF_MAX_REQUEST_BYTES) {
                throw IllegalArgumentException("handoff request too large")
            }
            output.write(byte)
        }
    }

    private fun writeDeviceInfoReply(socket: Socket, transferId: String) {
        val json = JSONObject()
            .put("protocol", PHONE_HANDOFF_PROTOCOL)
            .put("type", "device_info_ack")
            .put("transferId", transferId)
            .put("accepted", started.get())
            .put("deviceId", deviceId)
            .put("displayName", displayName)
            .put("manufacturer", Build.MANUFACTURER.orEmpty().take(60))
            .put("model", displayName)
            .put("shortCode", shortCode)
            .put("deviceType", deviceType)
            .put("platform", "android")
            .put("appName", "开心果")
            .put("appVersion", appVersion)
            .put("capabilities", JSONArray(listOf("device_info", "play_ack_v2")))
        socket.getOutputStream().write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }

    private fun writePlayReply(socket: Socket, reply: PhoneHandoffReply) {
        val json = JSONObject()
            .put("protocol", PHONE_HANDOFF_PROTOCOL)
            .put("type", "play_ack")
            .put("transferId", reply.transferId)
            .put("deviceId", deviceId)
            .put("displayName", displayName)
            .put("deviceType", deviceType)
            .put("accepted", reply.accepted)
            .put("state", reply.state)
            .put("message", reply.message)
            .apply {
                if (reply.seriesId.isNotBlank()) put("seriesId", reply.seriesId)
                if (reply.seriesTitle.isNotBlank()) put("seriesTitle", reply.seriesTitle)
                if (reply.episode > 0) put("episode", reply.episode)
                if (reply.positionMs > 0L) put("positionMs", reply.positionMs)
            }
        socket.getOutputStream().write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }

    private fun postFailure(message: String) {
        mainHandler.post {
            if (started.get()) onFailure?.invoke(message)
        }
    }
}
