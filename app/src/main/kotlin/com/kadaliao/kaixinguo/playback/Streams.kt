@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.kadaliao.kaixinguo.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.kadaliao.kaixinguo.cenc.Fetch
import com.kadaliao.kaixinguo.cenc.Layout
import com.kadaliao.kaixinguo.model.PlaybackLabConfig
import com.kadaliao.kaixinguo.model.PlaybackLabStats
import com.kadaliao.kaixinguo.model.Streams
import com.kadaliao.kaixinguo.model.debugLog
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID

/**
 * The same canonical source namespace and same key must map to one RAM namespace;
 * different sources or different keys must not be able to read each other's ciphertext.
 */
internal fun streamCacheIdentityDigest(cacheId: String, canonicalSources: List<String>, key: ByteArray?): String {
    val keyFingerprint = key?.let { bytes ->
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    } ?: "clear"
    val identity = "$cacheId|${canonicalSources.joinToString("\u0000")}|$keyFingerprint"
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/**
 * StreamRegistry keeps the episodes' files the player may read, by the URI
 * it plays each at. It keeps the last few: the one playing, and one the
 * player may still read.
 */
class StreamRegistry(
    private val http: DataSource.Factory,
    private val mediaCache: PlaybackMediaCache,
) : Streams {
    private val streams = LinkedHashMap<String, StreamSource>(16, 0.75f, true)

    override fun register(sources: List<String>, key: ByteArray?): String =
        register(sources, key, UUID.randomUUID().toString())

    override fun register(sources: List<String>, key: ByteArray?, cacheId: String): String {
        require(sources.isNotEmpty()) { "没有可用的视频地址" }
        val canonicalSources = sources.map(::canonicalMediaCacheKey)
        // A cacheId identifies the episode/quality, not the actual encrypted bytes by itself.
        // Include canonical source identity and the key fingerprint to prevent cross-key RAM reads.
        val digest = streamCacheIdentityDigest(cacheId, canonicalSources, key)
        val uri = "$SCHEME://episode/$digest.mp4"
        synchronized(this) {
            val current = streams[uri]
            if (current != null && current.canReuseCanonical(canonicalSources, key)) {
                current.updateSources(sources)
            } else {
                if (current != null) mediaCache.releaseMemory(uri)
                streams[uri] = StreamSource(
                    initialSources = sources.toList(),
                    canonicalSources = canonicalSources,
                    key = key?.copyOf(),
                    http = http,
                    mediaCache = mediaCache,
                    cacheKey = uri,
                )
            }
            while (streams.size > 64) {
                val oldest = streams.keys.firstOrNull { it != uri } ?: break
                streams.remove(oldest)
                mediaCache.forgetStream(oldest)
            }
        }
        return uri
    }

    override fun configure(config: PlaybackLabConfig) = mediaCache.configure(config)
    override fun shouldPrefetchMediaBody(): Boolean = mediaCache.shouldPrefetchMediaBody()
    override fun prefetchMedia(uri: String, maxBytes: Long, priority: Int, storeInRam: Boolean): Long =
        get(uri)?.prefetchBody(maxBytes, priority, storeInRam) ?: 0L
    override fun releaseMemory(uri: String) = mediaCache.releaseMemory(uri)
    override fun demoteMemory(uri: String) = mediaCache.demoteMemory(uri)
    override fun noteNetworkTrouble() = mediaCache.noteNetworkTrouble()
    override fun stats(): PlaybackLabStats = mediaCache.snapshot()

    override fun prepare(uri: String) {
        val source = get(uri) ?: throw IOException("下一集预读地址已失效")
        source.prepare()
    }

    override fun isRegistered(uri: String): Boolean = synchronized(this) { streams[uri] != null }

    operator fun get(uri: String): StreamSource? = synchronized(this) { streams[uri] }

    companion object {
        const val SCHEME = "kaixinguo-stream"
    }
}

/** One episode's raw bytes and CENC layout, keyed by its local playback URI in RAM. */
class StreamSource(
    initialSources: List<String>,
    private val canonicalSources: List<String>,
    private val key: ByteArray?,
    private val http: DataSource.Factory,
    private val mediaCache: PlaybackMediaCache,
    private val cacheKey: String,
) {
    class File(val size: Long?, val layout: Layout?)

    @Volatile
    var sources: List<String> = initialSources.toList()
        private set

    @Synchronized
    fun canReuseCanonical(nextCanonical: List<String>, nextKey: ByteArray?): Boolean {
        if (canonicalSources != nextCanonical) return false
        return when {
            key == null -> nextKey == null
            nextKey == null -> false
            else -> key.contentEquals(nextKey)
        }
    }

    /** Kept for direct callers/tests; signed URL rotation is compared canonically. */
    fun canReuse(nextSources: List<String>, nextKey: ByteArray?): Boolean =
        canReuseCanonical(nextSources.map(::canonicalMediaCacheKey), nextKey)

    @Synchronized
    fun updateSources(nextSources: List<String>) {
        if (nextSources.isEmpty()) return
        sources = nextSources.toList()
        good = good.coerceIn(0, sources.lastIndex)
    }

    @Volatile var good = 0
    private var file: File? = null

    fun hasMemoryAt(position: Long): Boolean = mediaCache.hasMemoryAt(cacheKey, position)
    fun readMemory(position: Long, target: ByteArray, offset: Int, length: Int): Int =
        mediaCache.readMemory(cacheKey, position, target, offset, length)
    fun storeMemory(position: Long, source: ByteArray, offset: Int, length: Int, priority: Int): Int =
        mediaCache.storeMemory(cacheKey, position, source, offset, length, priority)
    fun markActive(position: Long) = mediaCache.markActive(cacheKey, position)

    @Synchronized
    fun prepare(): File {
        file?.let { return it }
        var last = IOException("没有视频地址")
        val sourceList = sources
        for ((i, source) in sourceList.withIndex()) {
            try {
                val (head, total) = read(source, 0, 64L shl 10)
                val fetch = Fetch { off, n ->
                    if (off >= 0L && n >= 0L && off <= head.size.toLong() && n <= head.size.toLong() - off) {
                        head.copyOfRange(off.toInt(), (off + n).toInt())
                    } else {
                        read(source, off, n).first
                    }
                }
                val layout = key?.let { k ->
                    if (total != null) {
                        Layout.open(total, k, fetch)
                    } else {
                        debugLog { "stream: ${Uri.parse(source).host}: CDN 未提供总长度，改为按 MP4 box 尺寸扫描" }
                        Layout.openUnknownLength(k, fetch)
                    }
                }
                good = i
                return File(total, layout).also { file = it }
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                debugLog { "stream: ${Uri.parse(source).host}: $e" }
                last = e
            } catch (e: RuntimeException) {
                debugLog { "stream: ${Uri.parse(source).host}: $e" }
                last = IOException(e)
            }
        }
        throw last
    }

    /** Prefetch a bounded body prefix into RAM and/or the configured disk cache. */
    fun prefetchBody(maxBytes: Long, priority: Int, storeInRam: Boolean = true): Long {
        val fileInfo = prepare()
        val diskUsable = mediaCache.ensureDiskCacheReady()
        if (!storeInRam && !diskUsable) return 0L
        val allowance = if (maxBytes > 0L) maxBytes else fileInfo.size?.takeIf { diskUsable } ?: mediaCache.availableMemoryBytes()
        // When the CDN hides its total length, still permit a bounded prefetch rather than
        // turning an otherwise playable stream into a hard failure.
        val count = (fileInfo.size?.let { minOf(it, allowance) } ?: allowance).coerceAtLeast(0L)
        if (count <= 0L) return 0L
        val sourceList = sources
        if (sourceList.isEmpty()) return 0L
        val source = sourceList[good.coerceIn(0, sourceList.lastIndex)]
        val diskHasAll = diskUsable && mediaCache.isRangeFullyCachedOnDisk(source, 0L, count)
        val ramHasAll = !storeInRam || mediaCache.isRangeFullyCachedInMemory(cacheKey, 0L, count)
        if (diskHasAll && ramHasAll) return 0L
        if (!diskUsable && mediaCache.isRangeFullyCachedInMemory(cacheKey, 0L, count)) return 0L

        val startOffset = if (!diskUsable && storeInRam) {
            mediaCache.contiguousCachedBytesInMemory(cacheKey, 0L, count)
        } else 0L
        if (startOffset >= count) return 0L

        val ds = http.createDataSource()
        var offset = startOffset
        var fetched = 0L
        try {
            ds.open(DataSpec.Builder().setUri(source).setPosition(offset).setLength(count - offset).build())
            val buffer = ByteArray(64 shl 10)
            while (offset < count) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("媒体预取已取消")
                val n = ds.read(buffer, 0, minOf(buffer.size.toLong(), count - offset).toInt())
                if (n == C.RESULT_END_OF_INPUT) break
                if (n <= 0) continue
                val retained = if (storeInRam) mediaCache.storeMemory(cacheKey, offset, buffer, 0, n, priority) else n
                offset += n
                fetched += n
                if ((!storeInRam || retained < n) && !mediaCache.canUseDiskCache()) break
            }
            mediaCache.recordPrefetchedBytes(fetched)
            return fetched
        } catch (e: IOException) {
            if (e !is InterruptedIOException) mediaCache.noteNetworkTrouble()
            throw e
        } finally {
            runCatching { ds.close() }
        }
    }

    private fun read(source: String, offset: Long, count: Long): Pair<ByteArray, Long?> {
        if (count <= 0L) return ByteArray(0) to null
        if (offset < 0L) throw IOException("无效的视频字节偏移")
        val ds = http.createDataSource()
        try {
            ds.open(DataSpec.Builder().setUri(source).setPosition(offset).setLength(count).build())
            // Content-Length on a ranged response is often only the requested segment length.
            // Only Content-Range (or previously cached full-resource metadata) can establish total size.
            val total = totalSize(ds.responseHeaders) ?: mediaCache.cachedContentLength(source)
            val out = ByteArrayOutputStream(count.toInt().coerceAtMost(1 shl 20))
            val buf = ByteArray(32 shl 10)
            while (out.size() < count) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("文件结构读取已取消")
                val n = ds.read(buf, 0, minOf(buf.size.toLong(), count - out.size()).toInt())
                if (n == C.RESULT_END_OF_INPUT) break
                if (n > 0) out.write(buf, 0, n)
            }
            val bytes = out.toByteArray()
            // Header and CENC index ranges are part of resource prewarming. Keep the original
            // bytes in RAM so playback can reuse them at the same file offsets.
            if (bytes.isNotEmpty()) mediaCache.storeMemory(cacheKey, offset, bytes, 0, bytes.size, priority = 2)
            return bytes to total
        } catch (e: IOException) {
            if (e !is InterruptedIOException) mediaCache.noteNetworkTrouble()
            throw e
        } finally {
            runCatching { ds.close() }
        }
    }
}

/** A partial response's Content-Length is segment length, not whole-file length. */
private val contentRangeRegex = Regex("""(?i)bytes\s+\d+-\d+/(\d+)""")

private fun totalSize(headers: Map<String, List<String>>): Long? {
    val contentRange = headers.entries
        .firstOrNull { entry -> (entry.key as String?)?.equals("Content-Range", ignoreCase = true) == true }
        ?.value?.firstOrNull()
        ?.trim()
        ?: return null
    // Accept only a satisfied byte range with a concrete total; "bytes */123456" is not enough.
    val match = contentRangeRegex.matchEntire(contentRange) ?: return null
    return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
}

/**
 * CencDataSource reads an episode registered with [StreamRegistry]: each
 * range the player asks for comes from the CDN, decrypted in place as it
 * streams, so playback starts at once and can seek anywhere. It is the
 * Android counterpart of the iOS app's StreamLoader. A download that breaks
 * off goes on from where it stopped, from the other source when there is
 * one, twice at most.
 */
class CencDataSource(private val registry: StreamRegistry, private val http: DataSource.Factory) : BaseDataSource(true) {
    class Factory(private val registry: StreamRegistry, private val http: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = CencDataSource(registry, http)
    }

    private var spec: DataSpec? = null
    private var stream: StreamSource? = null
    private var layout: Layout? = null
    private var upstream: DataSource? = null
    private var position = 0L // where the next byte read belongs in the file
    private var end = 0L // past the last byte wanted
    private var fileSize: Long? = null
    private var source = 0
    private var tries = 0 // consecutive failures since sustained progress
    private var lastRetryPosition = -1L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position < 0L) throw IOException("无效的视频字节偏移")
        spec = dataSpec
        transferInitializing(dataSpec)
        val s = registry[dataSpec.uri.toString()] ?: throw IOException("这一集的地址已经失效")
        val f = s.prepare()
        stream = s
        layout = f.layout
        fileSize = f.size
        position = dataSpec.position
        if (f.size != null && position > f.size) throw IOException("超出文件末尾")
        val requestedEnd = if (dataSpec.length > Long.MAX_VALUE - position) Long.MAX_VALUE
            else position + dataSpec.length.coerceAtLeast(0L)
        end = when {
            dataSpec.length == C.LENGTH_UNSET.toLong() -> f.size ?: Long.MAX_VALUE
            f.size != null -> minOf(f.size, requestedEnd)
            else -> requestedEnd
        }
        val currentSources = s.sources
        if (currentSources.isEmpty()) throw IOException("没有可用的视频地址")
        source = s.good.coerceIn(0, currentSources.lastIndex)
        tries = 0
        lastRetryPosition = -1L
        if (position < end && !s.hasMemoryAt(position)) connect()
        opened = true
        transferStarted(dataSpec)
        return if (f.size == null && dataSpec.length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong()
            else end - position
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= end) return C.RESULT_END_OF_INPUT
        val want = minOf(length.toLong(), end - position).toInt()
        val s = stream ?: throw IOException("播放资源已关闭")
        while (true) {
            val readPosition = position
            val cached = s.readMemory(readPosition, buffer, offset, want)
            if (cached > 0) {
                // A concurrent prefetch may fill bytes behind an open HTTP range. Close it so
                // a subsequent cache miss reconnects at the true current position.
                closeUpstream()
                layout?.decrypt(buffer, offset, cached, readPosition)
                position += cached
                if (tries > 0 && lastRetryPosition >= 0L && position - lastRetryPosition >= 64L * 1024L) {
                    tries = 0
                    lastRetryPosition = -1L
                }
                s.markActive(position)
                bytesTransferred(cached)
                return cached
            }
            if (upstream == null) connect()
            val n = try {
                upstream!!.read(buffer, offset, want)
            } catch (e: IOException) {
                if (e is InterruptedIOException || !again()) throw e
                connect()
                continue
            }
            if (n == C.RESULT_END_OF_INPUT) {
                // Without a reliable total length, EOF is the only end marker some CDNs expose.
                // Do not misreport a normal unknown-length stream end as a broken download.
                if (fileSize == null) return C.RESULT_END_OF_INPUT
                if (!again()) throw IOException("视频下载中断")
                connect()
                continue
            }
            if (n > 0) {
                // Store the original bytes before in-place CENC decryption.
                s.storeMemory(readPosition, buffer, offset, n, priority = 4)
                layout?.decrypt(buffer, offset, n, readPosition)
                position += n
                if (tries > 0 && lastRetryPosition >= 0L && position - lastRetryPosition >= 64L * 1024L) {
                    tries = 0
                    lastRetryPosition = -1L
                }
                s.markActive(position)
                stream?.good = source
                bytesTransferred(n)
            }
            return n
        }
    }

    /** Asks for the rest of the range, from the other source when there is one. */
    private fun connect() {
        val s = stream ?: throw IOException("播放资源已关闭")
        while (true) {
            closeUpstream()
            val currentSources = s.sources
            if (currentSources.isEmpty()) throw IOException("没有可用的视频地址")
            source = source.coerceIn(0, currentSources.lastIndex)
            val ds = http.createDataSource()
            try {
                val request = DataSpec.Builder().setUri(currentSources[source]).setPosition(position)
                // Leave length unset for an unknown-size stream. Sending a Range ending at
                // Long.MAX_VALUE is not portable across HTTP servers or cache implementations.
                if (fileSize != null || spec?.length != C.LENGTH_UNSET.toLong()) {
                    request.setLength(end - position)
                }
                ds.open(request.build())
                upstream = ds
                return
            } catch (e: IOException) {
                runCatching { ds.close() }
                if (e is InterruptedIOException || !again()) throw e
            }
        }
    }

    /** Whether to try the range once more, switching sources if there is another. */
    private fun again(): Boolean {
        val s = stream ?: return false
        val currentSources = s.sources
        if (currentSources.isEmpty() || tries >= 2 || Thread.currentThread().isInterrupted) return false
        registry.noteNetworkTrouble()
        tries++
        lastRetryPosition = position
        source = (source.coerceAtLeast(0) + 1) % currentSources.size
        return true
    }

    private fun closeUpstream() {
        val ds = upstream ?: return
        upstream = null
        runCatching { ds.close() }
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        spec = null
        try {
            closeUpstream()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
            stream = null
            layout = null
            fileSize = null
        }
    }
}
