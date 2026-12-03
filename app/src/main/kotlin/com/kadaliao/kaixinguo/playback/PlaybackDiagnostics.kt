@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.kadaliao.kaixinguo.playback

import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.kadaliao.kaixinguo.model.sanitizeDiagnosticText
import java.time.Instant
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.TreeMap

/** Network graphs and bounded request history sampled beneath CencDataSource. */
object PlaybackDiagnostics : TransferListener {
    data class Snapshot(
        val connectionSpeedBps: Long, val networkSamples: List<Long>,
        val networkBytesLast20Seconds: Long, val networkActive: Boolean,
        val videoCodec: String, val audioCodec: String, val decoderName: String,
        val decoderHardware: Boolean?, val width: Int, val height: Int,
        val frameRate: Float, val bitrate: Int, val droppedFrames: Long,
        val totalNetworkBytes: Long, val transferEvents: List<String>, val sessionEvents: List<String>,
    )

    private data class TransferRecord(
        val startedAtMs: Long,
        val request: String,
        val sourceName: String,
        val isNetwork: Boolean,
        var bytes: Long = 0L,
    )

    // 80 fixed columns at 250 ms each form a 20-second history.
    private const val BUCKET_MS = 250L
    private const val BUCKETS = 80
    private const val SPEED_HOLD_MS = 8_000L
    private const val MAX_EVENTS = 160
    private const val MAX_TRANSFERS = 160
    private val lock = Any()
    private val bytesByBucket = TreeMap<Long, Long>()
    private val inFlight = IdentityHashMap<DataSource, TransferRecord>()
    private val transferLog = ArrayDeque<String>()
    private val sessionLog = ArrayDeque<String>()
    private var activeTransfers = 0
    private var activeEpisodeId = ""
    private var totalNetworkBytes = 0L
    @Volatile private var bandwidthEstimateBps = 0L
    @Volatile private var bandwidthEstimateAt = 0L
    @Volatile private var lastValidSpeedBps = 0L
    @Volatile private var lastValidSpeedAt = 0L
    @Volatile private var videoCodec = ""
    @Volatile private var audioCodec = ""
    @Volatile private var decoderName = ""
    @Volatile private var decoderHardware: Boolean? = null
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile private var frameRate = 0f
    @Volatile private var bitrate = 0
    @Volatile private var droppedFrames = 0L

    /** Starts a new episode's diagnostic session; quality retries remain in the same timeline. */
    fun beginMedia(
        episodeId: String,
        uri: String,
        quality: Int,
        codec: String,
        sourceWidth: Int,
        sourceHeight: Int,
        sourceBitrate: Long,
    ) {
        val isNewEpisode = synchronized(lock) {
            val changed = activeEpisodeId != episodeId
            if (changed) {
                activeEpisodeId = episodeId
                bytesByBucket.clear()
                inFlight.clear()
                transferLog.clear()
                sessionLog.clear()
                activeTransfers = 0
                totalNetworkBytes = 0L
            }
            addSessionLocked(
                "媒体载入：episode=${sanitizeDiagnosticText(episodeId)}；quality=${quality}p；codec=${sanitizeDiagnosticText(codec)}；" +
                    "source=${sanitizeUri(Uri.parse(uri))}；sourceFormat=${sourceWidth}x${sourceHeight}@${sourceBitrate}bps"
            )
            changed
        }
        if (isNewEpisode) {
            bandwidthEstimateBps = 0L
            bandwidthEstimateAt = 0L
            lastValidSpeedBps = 0L
            lastValidSpeedAt = 0L
            audioCodec = ""
            decoderName = ""
            decoderHardware = null
            droppedFrames = 0L
        }
        videoCodec = codec
        width = sourceWidth
        height = sourceHeight
        bitrate = sourceBitrate.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    fun recordEvent(message: String) {
        synchronized(lock) { addSessionLocked(message) }
    }

    private fun addSessionLocked(message: String) {
        sessionLog.addLast("${Instant.now()} | ${sanitizeDiagnosticText(message)}")
        while (sessionLog.size > MAX_EVENTS) sessionLog.removeFirst()
    }

    private fun addTransferLocked(message: String) {
        transferLog.addLast("${Instant.now()} | ${sanitizeDiagnosticText(message)}")
        while (transferLog.size > MAX_TRANSFERS) transferLog.removeFirst()
    }

    fun onBandwidthEstimate(bitsPerSecond: Long) {
        if (bitsPerSecond > 0) {
            bandwidthEstimateBps = bitsPerSecond
            bandwidthEstimateAt = SystemClock.elapsedRealtime()
            recordEvent("Media3 带宽估算更新：${bitsPerSecond} bit/s")
        }
    }

    fun onVideoFormat(format: Format) {
        videoCodec = codecLabel(format)
        width = format.width.takeIf { it > 0 } ?: 0
        height = format.height.takeIf { it > 0 } ?: 0
        frameRate = format.frameRate.takeIf { it > 0f && it.isFinite() } ?: 0f
        bitrate = format.bitrate.takeIf { it > 0 } ?: 0
        recordEvent("视频输入格式：codec=${videoCodec}；size=${width}x${height}；fps=${frameRate}；bitrate=${bitrate}")
    }

    fun onAudioFormat(format: Format) {
        audioCodec = codecLabel(format)
        recordEvent("音频输入格式：codec=${audioCodec}；sampleRate=${format.sampleRate}；channels=${format.channelCount}")
    }

    fun onDecoderInitialized(name: String) {
        decoderName = name
        decoderHardware = isHardwareDecoder(name)
        recordEvent("视频解码器初始化：${name}；hardware=${decoderHardware}")
    }

    fun onDroppedVideoFrames(count: Int) {
        if (count > 0) {
            droppedFrames += count.toLong()
            recordEvent("Media3 droppedFrames += ${count}；total=${droppedFrames}")
        }
    }

    fun snapshot(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        val bucket = now / BUCKET_MS
        val samples = synchronized(lock) {
            val oldest = bucket - BUCKETS + 1
            while (bytesByBucket.isNotEmpty() && bytesByBucket.firstKey() < oldest) bytesByBucket.pollFirstEntry()
            (0 until BUCKETS).map { bytesByBucket[bucket - BUCKETS + 1 + it] ?: 0L }
        }

        // Four 250 ms buckets make a rolling one-second throughput sample.
        // Keep the last useful estimate briefly through short-drama request gaps.
        val recentBytes = samples.takeLast(4).sum()
        val measuredBps = recentBytes * 8L
        val estimateFresh = bandwidthEstimateAt > 0L && now - bandwidthEstimateAt < SPEED_HOLD_MS
        val hasRecentNetworkBytes = recentBytes > 0L
        val candidateSpeed = when {
            hasRecentNetworkBytes && estimateFresh -> maxOf(measuredBps, bandwidthEstimateBps)
            hasRecentNetworkBytes -> measuredBps
            estimateFresh && bandwidthEstimateBps > 0L -> bandwidthEstimateBps
            else -> 0L
        }
        val candidateSampleAt = if (hasRecentNetworkBytes) now else bandwidthEstimateAt
        if (candidateSpeed > 0L && candidateSampleAt > lastValidSpeedAt) {
            lastValidSpeedBps = candidateSpeed
            lastValidSpeedAt = candidateSampleAt
        }
        val speed = if (lastValidSpeedBps > 0L && now - lastValidSpeedAt < SPEED_HOLD_MS) lastValidSpeedBps else 0L

        val active: Boolean
        val total: Long
        val transfers: List<String>
        val events: List<String>
        synchronized(lock) {
            active = activeTransfers > 0
            total = totalNetworkBytes
            transfers = transferLog.toList()
            events = sessionLog.toList()
        }
        return Snapshot(
            speed, samples, samples.sum(), active, videoCodec, audioCodec, decoderName,
            decoderHardware, width, height, frameRate, bitrate, droppedFrames,
            total, transfers, events,
        )
    }

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        val request = requestDescription(dataSpec)
        synchronized(lock) {
            inFlight[source] = TransferRecord(
                startedAtMs = SystemClock.elapsedRealtime(),
                request = request,
                sourceName = source.javaClass.simpleName,
                isNetwork = isNetwork,
            )
        }
        recordEvent("DataSource initializing：${source.javaClass.simpleName}；network=${isNetwork}；${request}")
    }

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        synchronized(lock) {
            if (isNetwork) activeTransfers++
            if (!inFlight.containsKey(source)) {
                inFlight[source] = TransferRecord(
                    SystemClock.elapsedRealtime(), requestDescription(dataSpec), source.javaClass.simpleName, isNetwork,
                )
            }
            addSessionLocked("DataSource start：network=${isNetwork}；${requestDescription(dataSpec)}")
        }
    }

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (bytesTransferred <= 0) return
        val bucket = SystemClock.elapsedRealtime() / BUCKET_MS
        synchronized(lock) {
            if (isNetwork) {
                bytesByBucket[bucket] = (bytesByBucket[bucket] ?: 0L) + bytesTransferred
                totalNetworkBytes += bytesTransferred.toLong()
                inFlight[source]?.bytes = (inFlight[source]?.bytes ?: 0L) + bytesTransferred
            }
            val oldest = bucket - BUCKETS + 1
            while (bytesByBucket.isNotEmpty() && bytesByBucket.firstKey() < oldest) bytesByBucket.pollFirstEntry()
        }
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val record = inFlight.remove(source)
            if (isNetwork) activeTransfers = (activeTransfers - 1).coerceAtLeast(0)
            if (record != null) {
                val duration = (now - record.startedAtMs).coerceAtLeast(0L)
                addTransferLocked(
                    "${record.sourceName}；network=${record.isNetwork}；${record.request}；received=${record.bytes} bytes；duration=${duration} ms"
                )
            } else {
                addTransferLocked("${source.javaClass.simpleName}；network=${isNetwork}；${requestDescription(dataSpec)}；传输记录未匹配")
            }
        }
    }

    private fun requestDescription(spec: DataSpec): String {
        val methodValue = readProperty(spec, "httpMethod")
        val method = when ((methodValue as? Number)?.toInt()) {
            1 -> "GET"
            2 -> "POST"
            3 -> "HEAD"
            else -> readProperty(spec, "httpMethodString")?.toString() ?: "HTTP"
        }
        return "${method} ${sanitizeUri(spec.uri)} range=${spec.position}+${spec.length}"
    }

    private fun readProperty(target: Any, name: String): Any? = runCatching {
        val suffix = name.replaceFirstChar { it.uppercase() }
        target.javaClass.methods.firstOrNull { it.name == "get$suffix" && it.parameterCount == 0 }?.invoke(target)
            ?: target.javaClass.fields.firstOrNull { it.name == name }?.get(target)
    }.getOrNull()

    private fun sanitizeUri(uri: Uri): String {
        val scheme = uri.scheme ?: "unknown"
        val host = uri.host.orEmpty()
        val path = uri.encodedPath.orEmpty().take(300)
        return sanitizeDiagnosticText(if (host.isNotBlank()) "$scheme://$host$path" else "$scheme:$path")
    }

    private fun codecLabel(format: Format): String {
        format.codecs?.takeIf { it.isNotBlank() }?.let { return it }
        return format.sampleMimeType?.substringAfterLast('/')?.uppercase() ?: "未知"
    }

    @Suppress("DEPRECATION")
    private fun isHardwareDecoder(name: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == name }?.isHardwareAccelerated
                ?: legacyHardwareGuess(name)
        } else legacyHardwareGuess(name)
    } catch (_: Exception) { legacyHardwareGuess(name) }

    private fun legacyHardwareGuess(name: String): Boolean =
        !name.startsWith("OMX.google.", true) && !name.startsWith("c2.android.", true)
}
