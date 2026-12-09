@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.kadaliao.kaixinguo.playback

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import com.kadaliao.kaixinguo.model.DiskCacheMode
import com.kadaliao.kaixinguo.model.PlaybackLabConfig
import com.kadaliao.kaixinguo.model.PlaybackLabStats
import java.io.File
import java.io.IOException
import java.util.BitSet
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Signed CDN URLs often rotate their query credentials while the underlying MP4 path remains stable.
 * Remove only known authorization/expiry parameters from the disk-cache key; actual network URLs are untouched.
 */
private val transientMediaQueryParameters = setOf(
    "token", "access_token", "refresh_token", "signature", "sign", "sig",
    "expires", "expire", "auth", "auth_key", "authorization", "credential",
    "security-token", "hdnea", "__gda__",
    "x-amz-signature", "x-amz-expires", "x-amz-credential", "x-amz-date", "x-amz-security-token",
    "x-oss-signature", "x-oss-expires", "x-oss-credential", "x-oss-date", "x-oss-security-token",
    "x-tos-signature", "x-tos-expires", "x-tos-credential", "x-tos-date", "x-tos-security-token",
    "x-goog-signature", "x-goog-expires", "x-goog-credential", "x-goog-date", "x-goog-security-token",
)

private fun canonicalMediaCacheKey(raw: String): String = runCatching {
    val uri = Uri.parse(raw)
    val names = uri.queryParameterNames
    if (names.none { it.lowercase() in transientMediaQueryParameters }) {
        uri.buildUpon().encodedFragment(null).build().toString()
    } else {
        val builder = uri.buildUpon().clearQuery().encodedFragment(null)
        names
            .filterNot { it.lowercase() in transientMediaQueryParameters }
            .sorted()
            .forEach { name ->
                uri.getQueryParameters(name).forEach { value -> builder.appendQueryParameter(name, value) }
            }
        builder.build().toString()
    }
}.getOrDefault(raw.substringBefore('#'))

/**
 * Shared cache for raw media bytes, placed before CENC decryption.
 *
 * RAM is a bounded, chunked LRU with priority tiers. Internal-storage cache is opt-in by
 * policy: DEFAULT does not open the disk cache until a network retry/transfer failure
 * activates its five-minute on-demand window. Cache entries always use the upstream URL
 * and original byte offsets, so CencDataSource decrypts the same bytes it would receive directly.
 */
class PlaybackMediaCache(context: Context) : ComponentCallbacks2 {
    companion object {
        private const val MIB = 1024L * 1024L
        private const val RAM_CHUNK_BYTES = 256 * 1024
        private const val RAM_CHUNK_OVERHEAD_BYTES = RAM_CHUNK_BYTES / 8
        private const val HOT_WINDOW_BYTES = 4L * MIB
        private const val ON_DEMAND_WINDOW_MS = 5 * 60 * 1000L
        private const val DISK_FRAGMENT_BYTES = 4L * MIB
    }

    private data class ChunkKey(val uri: String, val index: Long)

    private class RamChunk(priority: Int) {
        val bytes = ByteArray(RAM_CHUNK_BYTES)
        val valid = BitSet(RAM_CHUNK_BYTES)
        var priority: Int = priority
        var validBytes: Int = 0
        val allocatedBytes: Long = (RAM_CHUNK_BYTES + RAM_CHUNK_OVERHEAD_BYTES).toLong()
    }

    private val appContext = context.applicationContext
    private val diskDirectory = File(appContext.cacheDir, "playback-media")
    private val memoryLock = Any()
    private val chunks = LinkedHashMap<ChunkKey, RamChunk>(32, 0.75f, true)
    private val activeBands = HashMap<String, Long>()
    private var memoryAllocatedBytes = 0L
    private var memoryCachedBytes = 0L

    @Volatile private var config = PlaybackLabConfig()
    @Volatile private var diskWriteUntilElapsedMs = 0L
    @Volatile private var diskError = ""

    private val memoryHitBytes = AtomicLong()
    private val diskHitBytes = AtomicLong()
    private val networkBytes = AtomicLong()
    private val prefetchedBytes = AtomicLong()

    private val evictor = AdaptiveCacheEvictor { config.diskLimitMiB.toLong() * MIB }
    private val diskCacheDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        diskDirectory.mkdirs()
        SimpleCache(diskDirectory, evictor).also {
            evictor.bind(it)
            evictor.trim(it)
        }
    }

    private val networkTransferListener = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork && bytesTransferred > 0) networkBytes.addAndGet(bytesTransferred.toLong())
        }
    }

    init {
        appContext.registerComponentCallbacks(this)
    }

    fun configure(next: PlaybackLabConfig) {
        config = next.normalized()
        diskError = ""
        if (config.diskMode == DiskCacheMode.OFF) diskWriteUntilElapsedMs = 0L
        synchronized(memoryLock) {
            trimMemoryLocked(effectiveMemoryBudgetLocked())
        }
        if (diskCacheDelegate.isInitialized()) {
            runCatching { evictor.trim(diskCacheDelegate.value) }
        }
    }

    /** OFF bypasses cache; ON_DEMAND bypasses it until a network failure; ACTIVE reads and writes. */
    fun wrap(upstream: DataSource.Factory): DataSource.Factory {
        val measuredUpstream = object : DataSource.Factory {
            override fun createDataSource(): DataSource = upstream.createDataSource().apply {
                addTransferListener(networkTransferListener)
                addTransferListener(PlaybackDiagnostics)
            }
        }
        return object : DataSource.Factory {
            override fun createDataSource(): DataSource {
                val mode = config.diskMode
                if (!shouldUseDisk(mode)) return measuredUpstream.createDataSource()
                return try {
                    val cache = diskCacheDelegate.value
                    CacheDataSource.Factory()
                        .setCache(cache)
                        .setCacheKeyFactory(CacheKeyFactory { dataSpec ->
                            dataSpec.key ?: canonicalMediaCacheKey(dataSpec.uri.toString())
                        })
                        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                        .setUpstreamDataSourceFactory(measuredUpstream)
                        .setCacheWriteDataSinkFactory(
                            CacheDataSink.Factory()
                                .setCache(cache)
                                .setFragmentSize(DISK_FRAGMENT_BYTES),
                        )
                        .setEventListener(object : CacheDataSource.EventListener {
                            override fun onCacheIgnored(reason: Int) {
                                if (reason == CacheDataSource.CACHE_IGNORED_REASON_ERROR) {
                                    diskError = "内部存储缓存发生错误，已停止使用缓存并回退网络"
                                }
                            }
                            override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                                if (cachedBytesRead > 0) diskHitBytes.addAndGet(cachedBytesRead)
                            }
                        })
                        .createDataSource()
                } catch (e: Exception) {
                    diskError = e.message ?: e.javaClass.simpleName
                    measuredUpstream.createDataSource()
                }
            }
        }
    }

    fun shouldPrefetchMediaBody(): Boolean = config.mediaPrefetchEnabled

    fun diskWritesActive(): Boolean {
        if (config.diskLimitMiB <= 0) return false
        return when (config.diskMode) {
            DiskCacheMode.OFF -> false
            DiskCacheMode.ACTIVE -> true
            DiskCacheMode.ON_DEMAND -> SystemClock.elapsedRealtime() < diskWriteUntilElapsedMs
        }
    }

    /** True only when a usable cache instance exists; prevents reading extra data just to fail RAM admission. */
    fun canUseDiskCache(): Boolean =
        diskWritesActive() && diskCacheDelegate.isInitialized() && diskError.isBlank()

    fun noteNetworkTrouble() {
        if (config.diskMode == DiskCacheMode.ON_DEMAND && config.diskLimitMiB > 0) {
            diskWriteUntilElapsedMs = SystemClock.elapsedRealtime() + ON_DEMAND_WINDOW_MS
        }
    }

    private fun shouldUseDisk(mode: DiskCacheMode): Boolean =
        diskError.isBlank() && config.diskLimitMiB > 0 && when (mode) {
            DiskCacheMode.OFF -> false
            DiskCacheMode.ACTIVE -> true
            DiskCacheMode.ON_DEMAND -> diskWritesActive()
        }

    fun cachedContentLength(key: String): Long? {
        if (!diskCacheDelegate.isInitialized()) return null
        return runCatching {
            ContentMetadata.getContentLength(diskCacheDelegate.value.getContentMetadata(canonicalMediaCacheKey(key)))
        }.getOrNull()?.takeIf { it > 0 }
    }

    fun availableMemoryBytes(): Long = synchronized(memoryLock) {
        (effectiveMemoryBudgetLocked() - memoryAllocatedBytes).coerceAtLeast(0L)
    }

    fun hasMemoryAt(uri: String, position: Long): Boolean = synchronized(memoryLock) {
        if (position < 0) return@synchronized false
        chunks[ChunkKey(uri, position / RAM_CHUNK_BYTES)]?.valid?.get((position % RAM_CHUNK_BYTES).toInt()) == true
    }

    /** Reads only a contiguous cached range; cache gaps are never filled with zeroes. */
    fun readMemory(uri: String, position: Long, target: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0 || position < 0) return 0
        var copied = 0
        synchronized(memoryLock) {
            var at = position
            while (copied < length) {
                val key = ChunkKey(uri, at / RAM_CHUNK_BYTES)
                val chunk = chunks[key] ?: break
                val chunkOffset = (at % RAM_CHUNK_BYTES).toInt()
                val nextGap = chunk.valid.nextClearBit(chunkOffset)
                val n = minOf(length - copied, nextGap - chunkOffset)
                if (n <= 0) break
                System.arraycopy(chunk.bytes, chunkOffset, target, offset + copied, n)
                copied += n
                at += n
            }
        }
        if (copied > 0) memoryHitBytes.addAndGet(copied.toLong())
        return copied
    }

    /** Stores original encrypted bytes at the exact source offsets; returns bytes retained. */
    fun storeMemory(uri: String, position: Long, source: ByteArray, offset: Int, length: Int, priority: Int): Int {
        if (length <= 0 || position < 0) return 0
        var copied = 0
        synchronized(memoryLock) {
            trimMemoryLocked(effectiveMemoryBudgetLocked())
            var at = position
            while (copied < length) {
                val key = ChunkKey(uri, at / RAM_CHUNK_BYTES)
                val chunk = getOrCreateChunkLocked(key, priority) ?: break
                val inChunk = (at % RAM_CHUNK_BYTES).toInt()
                val count = minOf(length - copied, RAM_CHUNK_BYTES - inChunk)
                val oldValid = chunk.valid.get(inChunk, inChunk + count).cardinality()
                System.arraycopy(source, offset + copied, chunk.bytes, inChunk, count)
                chunk.valid.set(inChunk, inChunk + count)
                val added = count - oldValid
                chunk.validBytes += added
                memoryCachedBytes += added.toLong()
                chunk.priority = maxOf(chunk.priority, priority)
                copied += count
                at += count
            }
        }
        return copied
    }

    private fun getOrCreateChunkLocked(key: ChunkKey, priority: Int): RamChunk? {
        chunks[key]?.let {
            it.priority = maxOf(it.priority, priority)
            return it
        }
        val allocation = (RAM_CHUNK_BYTES + RAM_CHUNK_OVERHEAD_BYTES).toLong()
        val budget = effectiveMemoryBudgetLocked()
        if (allocation > budget) return null
        while (memoryAllocatedBytes + allocation > budget) {
            val minPriority = chunks.values.minOfOrNull { it.priority } ?: return null
            if (minPriority > priority) return null
            val victim = chunks.entries.firstOrNull { it.value.priority == minPriority } ?: return null
            removeChunkLocked(victim.key)
        }
        val created = RamChunk(priority)
        chunks[key] = created
        memoryAllocatedBytes += created.allocatedBytes
        return created
    }

    fun markActive(uri: String, position: Long) {
        if (position < 0) return
        val band = position / HOT_WINDOW_BYTES
        synchronized(memoryLock) {
            if (activeBands[uri] == band) return
            activeBands[uri] = band
            for ((key, chunk) in chunks) {
                if (key.uri != uri) continue
                val chunkStart = key.index * RAM_CHUNK_BYTES
                chunk.priority = if (chunkStart + RAM_CHUNK_BYTES >= position - HOT_WINDOW_BYTES) 4 else 1
            }
        }
    }

    /** Older episodes become the first eviction candidates while the current stream stays hot. */
    fun demoteMemory(uri: String) {
        synchronized(memoryLock) {
            chunks.forEach { (key, chunk) ->
                if (key.uri == uri) chunk.priority = 1
            }
        }
    }

    /** Forget stream activity metadata without deleting its reusable LRU bytes. */
    fun forgetStream(uri: String) {
        synchronized(memoryLock) { activeBands.remove(uri) }
    }

    fun releaseMemory(uri: String) {
        synchronized(memoryLock) {
            val keys = chunks.keys.filter { it.uri == uri }
            keys.forEach(::removeChunkLocked)
            activeBands.remove(uri)
        }
    }

    private fun removeChunkLocked(key: ChunkKey) {
        val removed = chunks.remove(key) ?: return
        memoryAllocatedBytes = (memoryAllocatedBytes - removed.allocatedBytes).coerceAtLeast(0L)
        memoryCachedBytes = (memoryCachedBytes - removed.validBytes).coerceAtLeast(0L)
    }

    private fun effectiveMemoryBudgetLocked(): Long {
        val target = config.ramLimitMiB.toLong() * MIB
        val runtime = Runtime.getRuntime()
        val maxHeap = runtime.maxMemory().coerceAtLeast(0L)
        val usedHeap = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val nonCacheHeap = (usedHeap - memoryAllocatedBytes).coerceAtLeast(0L)
        val reserve = maxOf(128L * MIB, maxHeap / 5)
        val available = (maxHeap - nonCacheHeap - reserve).coerceAtLeast(0L)
        return minOf(target, available)
    }

    private fun trimMemoryLocked(targetAllocatedBytes: Long) {
        while (memoryAllocatedBytes > targetAllocatedBytes && chunks.isNotEmpty()) {
            val minPriority = chunks.values.minOfOrNull { it.priority } ?: return
            val victim = chunks.entries.firstOrNull { it.value.priority == minPriority } ?: return
            removeChunkLocked(victim.key)
        }
    }

    fun recordPrefetchedBytes(bytes: Long) {
        if (bytes > 0) prefetchedBytes.addAndGet(bytes)
    }

    fun snapshot(): PlaybackLabStats {
        val ram = synchronized(memoryLock) {
            longArrayOf(
                config.ramLimitMiB.toLong() * MIB,
                effectiveMemoryBudgetLocked(),
                memoryAllocatedBytes,
                memoryCachedBytes,
                chunks.keys.asSequence().map { it.uri }.distinct().count().toLong(),
            )
        }
        val initialized = diskCacheDelegate.isInitialized()
        val diskUsed = if (initialized) runCatching { diskCacheDelegate.value.cacheSpace }.getOrDefault(0L) else 0L
        val status = when {
            diskError.isNotBlank() -> "缓存异常：已旁路闪存，继续网络读取"
            config.diskLimitMiB <= 0 -> "磁盘容量为 0，闪存缓存停用"
            config.diskMode == DiskCacheMode.OFF -> "已关闭：不读写视频闪存缓存"
            config.diskMode == DiskCacheMode.ACTIVE -> "主动缓存：播放数据可读写内部存储"
            diskWritesActive() -> "按需介入：网络异常后临时允许写入（5 分钟窗口）"
            else -> "按需待命：当前不读取、不写入视频闪存缓存"
        }
        return PlaybackLabStats(
            memoryTargetBytes = ram[0],
            memoryEffectiveBudgetBytes = ram[1],
            memoryAllocatedBytes = ram[2],
            memoryCachedBytes = ram[3],
            memoryCachedEpisodes = ram[4].toInt(),
            memoryHitBytes = memoryHitBytes.get(),
            diskCacheInitialized = initialized,
            diskUsedBytes = diskUsed,
            diskLimitBytes = config.diskLimitMiB.toLong() * MIB,
            diskHitBytes = diskHitBytes.get(),
            networkBytes = networkBytes.get(),
            prefetchedBytes = prefetchedBytes.get(),
            diskStatus = status,
            diskError = diskError,
        )
    }

    override fun onTrimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        synchronized(memoryLock) {
            val target = if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) 0L else memoryAllocatedBytes / 2
            trimMemoryLocked(target)
        }
    }

    override fun onLowMemory() {
        synchronized(memoryLock) { trimMemoryLocked(0L) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    private inner class AdaptiveCacheEvictor(private val maxBytes: () -> Long) : CacheEvictor {
        @Volatile private var bound: Cache? = null

        fun bind(cache: Cache) {
            bound = cache
        }

        override fun onCacheInitialized() {
            bound?.let { trim(it) }
        }

        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
            val limit = maxBytes().coerceAtLeast(0L)
            val reserve = if (length > 0 && length != C.LENGTH_UNSET.toLong()) length else DISK_FRAGMENT_BYTES
            trim(cache, (limit - minOf(limit, reserve)).coerceAtLeast(0L))
        }

        override fun onSpanAdded(cache: Cache, span: CacheSpan) {
            trim(cache)
        }

        override fun onSpanRemoved(cache: Cache, span: CacheSpan) = Unit

        override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
            trim(cache)
        }

        override fun requiresCacheSpanTouches(): Boolean = true

        @Synchronized
        fun trim(cache: Cache, limitBytes: Long = maxBytes().coerceAtLeast(0L)) {
            val limit = limitBytes.coerceAtLeast(0L)
            while (runCatching { cache.cacheSpace }.getOrDefault(0L) > limit) {
                val oldest = runCatching {
                    cache.keys.toList().flatMap { cache.getCachedSpans(it).toList() }
                        .minByOrNull { it.lastTouchTimestamp }
                }.getOrNull() ?: return
                if (runCatching { cache.removeSpan(oldest) }.isFailure) return
            }
        }
    }
}
