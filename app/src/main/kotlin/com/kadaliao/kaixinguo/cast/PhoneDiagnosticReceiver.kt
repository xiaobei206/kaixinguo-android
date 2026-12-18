package com.kadaliao.kaixinguo.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class PhoneDiagnosticReport(
    val reportId: String,
    val sourceName: String,
    val sourceVersion: String,
    val receivedAt: String,
    val report: String,
)

class PhoneDiagnosticReceiver(context: Context) {
    companion object {
        const val SERVICE_TYPE = "_kaixinguo-diagnostic._tcp."
        private const val TAG = "KxgDiagnosticRx"
        private const val PROTOCOL_VERSION = 1
        private const val MAX_REQUEST_BYTES = 256 * 1024
        private const val MAX_REPORT_CHARS = 220 * 1024
        private const val MAX_INBOX_ITEMS = 30
        private val inboxLock = Any()

        fun readInbox(context: Context): List<PhoneDiagnosticReport> =
            synchronized(inboxLock) {
                val folder = File(context.applicationContext.filesDir, "diagnostic-inbox")
                folder.listFiles { file -> file.isFile && file.extension == "json" }
                    .orEmpty()
                    .mapNotNull { file ->
                        runCatching {
                            val json = JSONObject(file.readText(Charsets.UTF_8))
                            PhoneDiagnosticReport(
                                reportId = json.getString("reportId"),
                                sourceName = json.optString("sourceName", "hongguoTV"),
                                sourceVersion = json.optString("sourceVersion"),
                                receivedAt = json.optString("receivedAt")
                                    .ifBlank { Instant.ofEpochMilli(file.lastModified()).toString() },
                                report = json.getString("report"),
                            )
                        }.getOrNull()
                    }
                    .sortedByDescending { it.receivedAt }
            }

        fun deleteInboxReport(context: Context, reportId: String): Boolean =
            synchronized(inboxLock) {
                val safeId = safeReportFileId(reportId)
                if (safeId.isBlank()) return@synchronized false
                val folder = File(context.applicationContext.filesDir, "diagnostic-inbox")
                val target = File(folder, "$safeId.json")
                target.isFile && target.delete()
            }

        fun clearInbox(context: Context): Int =
            synchronized(inboxLock) {
                val folder = File(context.applicationContext.filesDir, "diagnostic-inbox")
                folder.listFiles { file -> file.isFile && file.extension == "json" }
                    .orEmpty()
                    .count { it.delete() }
            }

        private fun safeReportFileId(reportId: String): String =
            reportId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val acceptExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kaixinguo-diagnostic-accept").apply { isDaemon = true }
    }
    private val clientExecutor = ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { task -> Thread(task, "kaixinguo-diagnostic-client").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val started = AtomicBoolean(false)
    private val lifecycleLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var onReceived: ((PhoneDiagnosticReport) -> Unit)? = null

    fun start(received: (PhoneDiagnosticReport) -> Unit) {
        if (!started.compareAndSet(false, true)) return
        onReceived = received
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
                if (started.get()) Log.e(TAG, "diagnostic receiver stopped", e)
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
        onReceived = null
        acceptExecutor.shutdownNow()
        clientExecutor.shutdown()
    }

    private fun registerService(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = "kaixinguo-diag-" + UUID.randomUUID().toString().take(8)
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("label", "开心果")
            setAttribute("protocol", PROTOCOL_VERSION.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                if (!started.get()) {
                    runCatching { nsd.unregisterService(this) }
                } else {
                    Log.i(TAG, "diagnostic receiver advertised: ${serviceInfo.serviceName}")
                }
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "NSD registration failed: $errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "diagnostic receiver stopped")
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregister failed: $errorCode")
            }
        }
        val shouldRegister = synchronized(lifecycleLock) {
            if (!started.get()) false else {
                registration = listener
                true
            }
        }
        if (!shouldRegister) return
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure {
                synchronized(lifecycleLock) { if (registration === listener) registration = null }
                Log.e(TAG, "unable to advertise diagnostics", it)
            }
    }

    private fun handleClient(socket: java.net.Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 8_000
                val text = readLineLimited(client) ?: run {
                    writeReply(client, "", false, "诊断请求为空")
                    return
                }
                val json = JSONObject(text)
                val reportId = json.optString("reportId")
                val report = json.optString("report")
                if (json.optInt("protocol") != PROTOCOL_VERSION ||
                    json.optString("type") != "diagnostic" ||
                    reportId.isBlank() || reportId.length > 80 ||
                    report.isBlank() || report.length > MAX_REPORT_CHARS
                ) {
                    writeReply(client, reportId, false, "诊断格式无效或超出大小限制")
                    return
                }
                val item = PhoneDiagnosticReport(
                    reportId = reportId,
                    sourceName = json.optString("sourceName", "hongguoTV").take(60),
                    sourceVersion = json.optString("sourceVersion").take(40),
                    receivedAt = Instant.now().toString(),
                    report = report,
                )
                if (!persist(item)) {
                    writeReply(client, reportId, false, "这份诊断已经收到")
                    return
                }
                writeReply(client, reportId, true, "诊断已保存")
                onReceived?.invoke(item)
            } catch (e: Exception) {
                Log.w(TAG, "diagnostic transfer rejected", e)
                runCatching { writeReply(client, "", false, "接收诊断失败") }
            }
        }
    }

    private fun persist(item: PhoneDiagnosticReport): Boolean =
        synchronized(inboxLock) {
            val folder = File(app.filesDir, "diagnostic-inbox")
            if (!folder.exists() && !folder.mkdirs()) return@synchronized false
            val safeId = safeReportFileId(item.reportId)
            val target = File(folder, "$safeId.json")
            if (target.exists()) return@synchronized false
            val json = JSONObject()
                .put("reportId", item.reportId)
                .put("sourceName", item.sourceName)
                .put("sourceVersion", item.sourceVersion)
                .put("receivedAt", item.receivedAt)
                .put("report", item.report)
            val temporary = File(folder, "$safeId.${UUID.randomUUID()}.tmp")
            temporary.writeText(json.toString(), Charsets.UTF_8)
            if (!temporary.renameTo(target)) {
                if (target.exists()) {
                    temporary.delete()
                    return@synchronized false
                }
                try {
                    temporary.copyTo(target, overwrite = false)
                } catch (error: Exception) {
                    temporary.delete()
                    if (target.exists()) return@synchronized false
                    throw error
                } finally {
                    temporary.delete()
                }
            }
            folder.listFiles { file -> file.isFile && file.extension == "json" }
                .orEmpty()
                .sortedByDescending { it.lastModified() }
                .drop(MAX_INBOX_ITEMS)
                .forEach { it.delete() }
            target.exists()
        }

    private fun readLineLimited(socket: java.net.Socket): String? {
        val output = ByteArrayOutputStream()
        val input = java.io.BufferedInputStream(socket.getInputStream())
        while (output.size() <= MAX_REQUEST_BYTES) {
            val value = input.read()
            if (value < 0) break
            if (value == 10) return output.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
            output.write(value)
        }
        if (output.size() > MAX_REQUEST_BYTES) throw IllegalArgumentException("diagnostic request too large")
        return output.toByteArray().toString(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }

    private fun writeReply(socket: java.net.Socket, reportId: String, accepted: Boolean, message: String) {
        val json = JSONObject()
            .put("protocol", PROTOCOL_VERSION)
            .put("type", "diagnostic_ack")
            .put("reportId", reportId)
            .put("accepted", accepted)
            .put("message", message)
        socket.getOutputStream().write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }
}
