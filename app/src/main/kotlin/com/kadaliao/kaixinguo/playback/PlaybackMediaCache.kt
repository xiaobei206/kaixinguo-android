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
import androidx.media3.database.StandaloneDatabaseProvider
import com.kadaliao.kaixinguo.model.DiskCacheMode
import com.kadaliao.kaixinguo.model.PlaybackLabConfig
import com.kadaliao.kaixinguo.model.PlaybackLabStats
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.Locale
import java.util.BitSet
import java.util.LinkedHashSet
import java.util.TreeSet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Count set bits in [from, to) without allocating a temporary BitSet. */
internal fun countSetBitsForRange(valid: BitSet, from: Int, to: Int): Int {
    if (from >= to) return 0
    val firstSet = valid.nextSetBit(from)
    if (firstSet < 0 || firstSet >= to) return 0
    if (firstSet == from && valid.nextClearBit(from) >= to) return to - from
    var count = 0
    var bit = firstSet
    while (bit >= 0 && bit < to) {
        val runEnd = minOf(valid.nextClearBit(bit), to)
        count += runEnd - bit
        if (runEnd >= to) break
        bit = valid.nextSetBit(runEnd)
    }
    return count
}

/** Returns null when Android's memory callback is informational rather than a trim request. */
@Suppress("DEPRECATION")
internal fun ramTrimTargetBytes(level: Int, allocatedBytes: Long): Long? = when (level) {
    ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
    ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> null
    ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
    ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> allocatedBytes.coerceAtLeast(0L) / 2L
    ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
    ComponentCallbacks2.TRIM_MEMORY_MODERATE -> allocatedBytes.coerceAtLeast(0L) / 4L
    ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> 0L
    else -> if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) 0L else null
}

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

internal fun canonicalMediaCacheKey(raw: String): String {
    val withoutFragment = raw.substringBefore('#')
    val queryAt = withoutFragment.indexOf('?')
    if (queryAt < 0) return withoutFragment
    val base = withoutFragment.substring(0, queryAt)
    val query = withoutFragment.substring(queryAt + 1)
    if (query.isEmpty()) return base
    val parts = query.split('&').filter { it.isNotEmpty() }
    fun queryName(component: String): String {
        val encodedName = component.substringBefore('=')
        return runCatching { URLDecoder.decode(encodedName, "UTF-8") }.getOrDefault(encodedName)
    }
    val retained = parts.filterNot { queryName(it).lowercase(Locale.ROOT) in transientMediaQueryParameters }
    if (retained.isEmpty()) return base
    val stable = retained.sortedBy { queryName(it).lowercase(Locale.ROOT) }
    if (stable == parts && withoutFragment == raw) return raw
    return "${base}?${stable.joinToString("&")}"
}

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
    private val chunks = HashMap<ChunkKey, RamChunk>(32)
    private val priorityBuckets = Array(5) { LinkedHashSet<ChunkKey>() }
    private val chunkKeysByUri = HashMap<String, HashSet<ChunkKey>>()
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

    private val cacheMaintenanceExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kaixinguo-cache-maintenance").apply { isDaemon = true }
    }
    private val diskTrimRequestVersion = AtomicLong()
    private val diskTrimWorkerRunning = AtomicBoolean(false)
    private val evictor = AdaptiveCacheEvictor(config.diskLimitMiB.toLong() * MIB)
    private val diskCacheDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        diskDirectory.mkdirs()
        SimpleCache(diskDirectory, evictor, StandaloneDatabaseProvider(appContext))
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
        evictor.updateMaxBytes(config.diskLimitMiB.toLong() * MIB)
        diskError = ""
        if (config.diskMode == DiskCacheMode.OFF) diskWriteUntilElapsedMs = 0L
        scheduleMemoryTrim()
        if (diskCacheDelegate.isInitialized()) scheduleDiskTrim(diskCacheDelegate.value)
    }

    private fun scheduleMemoryTrim() {
        cacheMaintenanceExecutor.execute {
            synchronized(memoryLock) {
                trimMemoryLocked(effectiveMemoryBudgetLocked())
            }
        }
    }

    private fun scheduleDiskTrim(cache: Cache) {
        diskTrimRequestVersion.incrementAndGet()
        if (!diskTrimWorkerRunning.compareAndSet(false, true)) return
        cacheMaintenanceExecutor.execute {
            var processedVersion = -1L
            try {
                while (true) {
                    val version = diskTrimRequestVersion.get()
                    processedVersion = version
                    trimDiskCacheSnapshot(cache, evictor.limitBytes())
                    if (diskTrimRequestVersion.get() == version) break
                }
            } finally {
                diskTrimWorkerRunning.set(false)
                if (diskTrimRequestVersion.get() != processedVersion) scheduleDiskTrim(cache)
            }
        }
    }

    /** External trim owns only its local snapshot, never the callback-owned LRU set. */
    private fun trimDiskCacheSnapshot(cache: Cache, limitBytes: Long) {
        var space = runCatching { cache.cacheSpace }.getOrNull() ?: return
        if (space <= limitBytes) return
        val candidates = runCatching {
            cache.keys.toList()
                .flatMap { key -> cache.getCachedSpans(key).toList() }
                .sortedWith(compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it.key }.thenBy { it.position })
        }.getOrElse { return }
        trimSpanSnapshot(candidates, space, limitBytes) { span ->
            cache.removeSpan(span)
            cache.cacheSpace
        }
    }

    /** OFF bypasses cache; ON_DEMAND bypasses it until a network failure; ACTIVE reads and writes. */
    fun wrap(
        upstream: DataSource.Factory,
        diagnosticsEnabled: Boolean = true,
    ): DataSource.Factory {
        val measuredUpstream = object : DataSource.Factory {
            override fun createDataSource(): DataSource = upstream.createDataSource().apply {
                addTransferListener(networkTransferListener)
                if (diagnosticsEnabled) addTransferListener(PlaybackDiagnostics)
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

    /** Lazily initialize SimpleCache when a caller explicitly requests disk prefetch; call on IO. */
    fun ensureDiskCacheReady(): Boolean {
        if (!diskWritesActive() || diskError.isNotBlank()) return false
        if (diskCacheDelegate.isInitialized()) return true
        return runCatching { diskCacheDelegate.value }
            .onFailure { diskError = it.message ?: it.javaClass.simpleName }
            .isSuccess
    }

    /** True only when a usable cache instance exists; prevents reading extra data just to fail RAM admission. */
    fun canUseDiskCache(): Boolean =
        diskWritesActive() && diskCacheDelegate.isInitialized() && diskError.isBlank()

    /** True when [position, position + length) is completely present in SimpleCache. */
    fun isRangeFullyCachedOnDisk(source: String, position: Long, length: Long): Boolean {
        if (length <= 0L || position < 0L || length > Long.MAX_VALUE - position ||
            !diskCacheDelegate.isInitialized() || diskError.isNotBlank()
        ) return false
        val key = canonicalMediaCacheKey(source)
        return runCatching {
            diskCacheDelegate.value.getCachedBytes(key, position, length) >= length
        }.getOrDefault(false)
    }

    /** True when [position, position + length) is contiguously cached in RAM. */
    fun isRangeFullyCachedInMemory(uri: String, position: Long, length: Long): Boolean {
        if (length <= 0L || position < 0L || length > Long.MAX_VALUE - position) return false
        synchronized(memoryLock) {
            var at = position
            val end = position + length
            while (at < end) {
                val chunk = chunks[ChunkKey(uri, at / RAM_CHUNK_BYTES)] ?: return false
                val chunkOffset = (at % RAM_CHUNK_BYTES).toInt()
                val nextGap = chunk.valid.nextClearBit(chunkOffset)
                val contiguous = minOf(end - at, (nextGap - chunkOffset).toLong())
                if (contiguous <= 0L) return false
                at += contiguous
            }
            return true
        }
    }

    /** Returns the contiguous prefix in RAM without touching the eviction policy. */
    fun contiguousCachedBytesInMemory(uri: String, position: Long, maxBytes: Long): Long {
        if (maxBytes <= 0L || position < 0L || maxBytes > Long.MAX_VALUE - position) return 0L
        var copied = 0L
        synchronized(memoryLock) {
            var at = position
            while (copied < maxBytes) {
                val chunk = chunks[ChunkKey(uri, at / RAM_CHUNK_BYTES)] ?: break
                val chunkOffset = (at % RAM_CHUNK_BYTES).toInt()
                val nextGap = chunk.valid.nextClearBit(chunkOffset)
                val count = minOf(maxBytes - copied, (nextGap - chunkOffset).toLong())
                if (count <= 0L) break
                copied += count
                at += count
            }
        }
        return copied
    }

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
        val key = ChunkKey(uri, position / RAM_CHUNK_BYTES)
        val chunk = chunks[key] ?: return@synchronized false
        touchChunkLocked(key, chunk)
        chunk.valid.get((position % RAM_CHUNK_BYTES).toInt())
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
                touchChunkLocked(key, chunk)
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
                val oldValid = countSetBitsForRange(chunk.valid, inChunk, inChunk + count)
                System.arraycopy(source, offset + copied, chunk.bytes, inChunk, count)
                chunk.valid.set(inChunk, inChunk + count)
                val added = count - oldValid
                chunk.validBytes += added
                memoryCachedBytes += added.toLong()
                copied += count
                at += count
            }
        }
        return copied
    }

    private fun getOrCreateChunkLocked(key: ChunkKey, priority: Int): RamChunk? {
        val requestedPriority = priority.coerceIn(1, 4)
        chunks[key]?.let { existing ->
            val nextPriority = maxOf(existing.priority, requestedPriority)
            if (nextPriority != existing.priority) moveChunkPriorityLocked(key, existing, nextPriority)
            else touchChunkLocked(key, existing)
            return existing
        }
        val allocation = (RAM_CHUNK_BYTES + RAM_CHUNK_OVERHEAD_BYTES).toLong()
        val budget = effectiveMemoryBudgetLocked()
        if (allocation > budget) return null
        while (memoryAllocatedBytes + allocation > budget) {
            val minPriority = (1..4).firstOrNull { priorityBuckets[it].isNotEmpty() } ?: return null
            if (minPriority > requestedPriority) return null
            removeChunkLocked(priorityBuckets[minPriority].first())
        }
        val created = RamChunk(requestedPriority)
        chunks[key] = created
        priorityBuckets[requestedPriority].add(key)
        chunkKeysByUri.getOrPut(key.uri) { HashSet() }.add(key)
        memoryAllocatedBytes += created.allocatedBytes
        return created
    }

    private fun touchChunkLocked(key: ChunkKey, chunk: RamChunk) {
        val bucket = chunk.priority.coerceIn(1, 4)
        priorityBuckets[bucket].remove(key)
        priorityBuckets[bucket].add(key)
    }

    private fun moveChunkPriorityLocked(key: ChunkKey, chunk: RamChunk, priority: Int) {
        val next = priority.coerceIn(1, 4)
        priorityBuckets[chunk.priority.coerceIn(1, 4)].remove(key)
        chunk.priority = next
        priorityBuckets[next].remove(key)
        priorityBuckets[next].add(key)
    }

    fun markActive(uri: String, position: Long) {
        if (position < 0) return
        val band = position / HOT_WINDOW_BYTES
        synchronized(memoryLock) {
            if (activeBands[uri] == band) return
            activeBands[uri] = band
            val keys = chunkKeysByUri[uri] ?: return
            for (key in keys) {
                val chunk = chunks[key] ?: continue
                val chunkStart = key.index * RAM_CHUNK_BYTES
                val nextPriority = if (chunkStart + RAM_CHUNK_BYTES >= position - HOT_WINDOW_BYTES) 4 else 1
                if (nextPriority != chunk.priority) moveChunkPriorityLocked(key, chunk, nextPriority)
            }
        }
    }

    /** Older episodes become the first eviction candidates while the current stream stays hot. */
    fun demoteMemory(uri: String) {
        synchronized(memoryLock) {
            val keys = chunkKeysByUri[uri] ?: return
            for (key in keys) {
                val chunk = chunks[key] ?: continue
                if (chunk.priority != 1) moveChunkPriorityLocked(key, chunk, 1)
            }
        }
    }

    /** Forget stream activity metadata without deleting its reusable LRU bytes. */
    fun forgetStream(uri: String) {
        synchronized(memoryLock) { activeBands.remove(uri) }
    }

    fun releaseMemory(uri: String) {
        synchronized(memoryLock) {
            val keys = chunkKeysByUri[uri]?.toList().orEmpty()
            keys.forEach(::removeChunkLocked)
            activeBands.remove(uri)
        }
    }

    private fun removeChunkLocked(key: ChunkKey) {
        val removed = chunks.remove(key) ?: return
        priorityBuckets[removed.priority.coerceIn(1, 4)].remove(key)
        chunkKeysByUri[key.uri]?.let { keys ->
            keys.remove(key)
            if (keys.isEmpty()) chunkKeysByUri.remove(key.uri)
        }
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
        while (memoryAllocatedBytes > targetAllocatedBytes) {
            val minPriority = (1..4).firstOrNull { priorityBuckets[it].isNotEmpty() } ?: return
            removeChunkLocked(priorityBuckets[minPriority].first())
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
                chunkKeysByUri.size.toLong(),
            )
        }
        val initialized = diskCacheDelegate.isInitialized()
        val diskUsed = if (initialized) {
            runCatching { diskCacheDelegate.value.cacheSpace }.getOrElse { evictor.cachedBytes }
        } else {
            0L
        }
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
        synchronized(memoryLock) {
            val target = ramTrimTargetBytes(level, memoryAllocatedBytes) ?: return
            trimMemoryLocked(target)
        }
    }

    override fun onLowMemory() {
        synchronized(memoryLock) { trimMemoryLocked(0L) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    private inner class AdaptiveCacheEvictor(initialMaxBytes: Long) : CacheEvictor {
        @Volatile private var maxBytes = initialMaxBytes.coerceAtLeast(0L)
        @Volatile private var currentSize = 0L
        private var removingSpan: CacheSpan? = null
        private var removedCurrentSpan = false
        private val leastRecentlyUsed = TreeSet<CacheSpan> { left, right ->
            val timestampOrder = left.lastTouchTimestamp.compareTo(right.lastTouchTimestamp)
            if (timestampOrder != 0) timestampOrder else left.compareTo(right)
        }

        fun updateMaxBytes(bytes: Long) {
            maxBytes = bytes.coerceAtLeast(0L)
        }

        fun limitBytes(): Long = maxBytes

        val cachedBytes: Long
            get() = currentSize.coerceAtLeast(0L)

        // SimpleCache invokes span callbacks while holding its own monitor; initialization
        // populates the set through onSpanAdded, just like Media3's LRU evictor.
        override fun onCacheInitialized() = Unit

        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
            val requiredSpace = if (length > 0 && length != C.LENGTH_UNSET.toLong()) length else DISK_FRAGMENT_BYTES
            evictCache(cache, requiredSpace)
        }

        override fun onSpanAdded(cache: Cache, span: CacheSpan) {
            if (leastRecentlyUsed.add(span)) currentSize += span.length
            evictCache(cache, 0L)
        }

        override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
            if (span == removingSpan) removedCurrentSpan = true
            leastRecentlyUsed.remove(span)
            currentSize = (currentSize - span.length).coerceAtLeast(0L)
        }

        override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
            onSpanRemoved(cache, oldSpan)
            onSpanAdded(cache, newSpan)
        }

        override fun requiresCacheSpanTouches(): Boolean = true

        /** Called only from SimpleCache callbacks under its monitor; no second evictor lock. */
        private fun evictCache(cache: Cache, requiredSpace: Long) {
            val skipped = ArrayList<CacheSpan>()
            var attempts = leastRecentlyUsed.size
            while (currentSize + requiredSpace > maxBytes && attempts > 0) {
                val oldest = leastRecentlyUsed.pollFirst() ?: break
                removingSpan = oldest
                removedCurrentSpan = false
                try {
                    runCatching { cache.removeSpan(oldest) }
                } finally {
                    removingSpan = null
                }
                if (!removedCurrentSpan) skipped += oldest
                attempts--
            }
            leastRecentlyUsed.addAll(skipped)
        }
    }
}


/**
 * Applies removals to a finite snapshot. A span that is locked, stale, or otherwise
 * cannot be removed is attempted once and cannot trap the cache trimmer in a spin loop.
 */
internal fun <T> trimSpanSnapshot(
    candidates: List<T>,
    currentBytes: Long,
    limitBytes: Long,
    removeAndMeasure: (T) -> Long,
): Long {
    var remaining = currentBytes
    for (candidate in candidates) {
        if (remaining <= limitBytes) break
        val before = remaining
        remaining = runCatching { removeAndMeasure(candidate) }.getOrDefault(before)
    }
    return remaining
}
