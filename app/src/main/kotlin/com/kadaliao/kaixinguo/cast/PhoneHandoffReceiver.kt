package com.kadaliao.kaixinguo.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class PhoneHandoffRequest(
    val transferId: String,
    val payload: TvHandoffPayload,
)

private const val PHONE_HANDOFF_PROTOCOL = 1
private const val PHONE_HANDOFF_MAX_REQUEST_BYTES = 8 * 1024
private const val PHONE_HANDOFF_MAX_POSITION_MS = 7L * 24L * 60L * 60L * 1000L

/** Strictly parses the shared, line-oriented play command before it reaches the player. */
internal fun parsePhoneHandoffRequest(raw: String, expectedDeviceId: String): PhoneHandoffRequest? {
    if (expectedDeviceId.isBlank() || raw.toByteArray(Charsets.UTF_8).size > PHONE_HANDOFF_MAX_REQUEST_BYTES) {
        return null
    }
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    val transferId = json.optString("transferId").trim()
    val targetDeviceId = json.optString("targetDeviceId").trim()
    val seriesId = json.optString("seriesId").trim()
    val episode = json.optInt("episode", -1)
    val positionMs = json.optLong("positionMs", -1L)
    if (json.optInt("protocol", -1) != PHONE_HANDOFF_PROTOCOL ||
        json.optString("type") != "play" ||
        transferId.isEmpty() || transferId.length > 80 ||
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
        payload = TvHandoffPayload(seriesId, episode, positionMs),
    )
}

/**
 * Advertises this foreground app as a receiver for the same handoff JSON
 * command that the phone already sends to hongguoTV. It transfers identifiers
 * and progress only; the receiving app resolves the stream locally.
 */
class PhoneHandoffReceiver(context: Context) {
    companion object {
        const val SERVICE_TYPE = "_kaixinguo-handoff._tcp."
        private const val TAG = "KxgPhoneHandoffRx"
        private const val PREFS = "phone_handoff_receiver"
        private const val MAX_HANDLED_TRANSFERS = 128
        private const val TRANSFER_TTL_MS = 5 * 60 * 1000L

        private fun normalizeDeviceId(value: String): String = value.trim()
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val deviceId = getOrCreateDeviceId()
    private val acceptExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kaixinguo-handoff-accept").apply { isDaemon = true }
    }
    private val clientExecutor = ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { task -> Thread(task, "kaixinguo-handoff-client").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val handledTransfers = LinkedHashMap<String, Long>()
    private val transferLock = Any()

    private val started = AtomicBoolean(false)
    private val lifecycleLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var onPlay: ((PhoneHandoffRequest) -> Unit)? = null
    @Volatile private var onFailure: ((String) -> Unit)? = null

    fun start(
        onPlay: (PhoneHandoffRequest) -> Unit,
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
                registerService(socket.localPort)
                while (started.get() && !socket.isClosed) {
                    val client = socket.accept()
                    try {
                        clientExecutor.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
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

    fun stop() {
        val (oldRegistration, oldServer) = synchronized(lifecycleLock) {
            started.set(false)
            val current = registration to server
            registration = null
            server = null
            current
        }
        oldRegistration?.let { listener -> runCatching { nsd.unregisterService(listener) } }
        runCatching { oldServer?.close() }
        onPlay = null
        onFailure = null
        acceptExecutor.shutdownNow()
        clientExecutor.shutdownNow()
    }

    private fun getOrCreateDeviceId(): String {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString("device_id", null)?.let(::normalizeDeviceId)
            ?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString("device_id", created).apply()
        return created
    }

    private fun registerService(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = "kaixinguo-" + deviceId.replace("-", "").take(8)
            serviceType = SERVICE_TYPE
            this.port = port
            val marketModel = RelayDeviceNames.currentPhoneModel().take(60)
            setAttribute("label", marketModel)
            setAttribute("deviceid", deviceId)
            setAttribute("manufacturer", Build.MANUFACTURER.take(60))
            setAttribute("model", marketModel)
            setAttribute("code", deviceId.takeLast(6))
            setAttribute("protocol", PHONE_HANDOFF_PROTOCOL.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                if (!started.get()) {
                    runCatching { nsd.unregisterService(this) }
                } else {
                    Log.i(TAG, "handoff receiver advertised: ${serviceInfo.serviceName}")
                }
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "handoff registration failed: $errorCode")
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
            try {
                client.soTimeout = 8_000
                val line = readRequestLine(client) ?: run {
                    writeReply(client, transferId, false, "接力请求为空")
                    return
                }
                transferId = runCatching { JSONObject(line).optString("transferId").take(80) }.getOrDefault("")
                val request = parsePhoneHandoffRequest(line, deviceId)
                if (request == null) {
                    writeReply(client, transferId, false, "接力请求无效或目标设备不匹配")
                    return
                }
                val handler = onPlay
                if (!started.get() || handler == null) {
                    writeReply(client, request.transferId, false, "接力接收已关闭")
                    return
                }
                if (claimTransfer(request.transferId)) {
                    writeReply(client, request.transferId, true, "接力请求已接收（重复请求未重复启动）")
                    return
                }
                writeReply(client, request.transferId, true, "已接受接力请求，正在加载剧集")
                runCatching { handler(request) }
                    .onFailure { Log.e(TAG, "unable to dispatch handoff to player", it) }
            } catch (e: Exception) {
                Log.w(TAG, "handoff request rejected", e)
                runCatching { writeReply(client, transferId, false, "接力请求处理失败") }
            }
        }
    }

    /** Returns true for a recently handled transfer ID and bounds the in-memory dedupe table. */
    private fun claimTransfer(transferId: String): Boolean = synchronized(transferLock) {
        val now = System.currentTimeMillis()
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
            if (byte < 0) return null
            if (byte == '\n'.code) return output.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
            if (output.size() >= PHONE_HANDOFF_MAX_REQUEST_BYTES) {
                throw IllegalArgumentException("handoff request too large")
            }
            output.write(byte)
        }
    }

    private fun writeReply(socket: Socket, transferId: String, accepted: Boolean, message: String) {
        val json = JSONObject()
            .put("protocol", PHONE_HANDOFF_PROTOCOL)
            .put("type", "play_ack")
            .put("transferId", transferId)
            .put("deviceId", deviceId)
            .put("accepted", accepted)
            .put("message", message)
        socket.getOutputStream().write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }

    private fun postFailure(message: String) {
        mainHandler.post {
            if (started.get()) onFailure?.invoke(message)
        }
    }
}
