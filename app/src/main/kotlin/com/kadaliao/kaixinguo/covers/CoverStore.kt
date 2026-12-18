package com.kadaliao.kaixinguo.covers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt

private const val MAX_COVER_DOWNLOAD_BYTES = 10 * 1024 * 1024

/**
 * Deduplicates concurrent loads owned by a single-threaded caller scope.
 * A cancelled waiter cannot strand the shared Deferred in the in-flight map.
 */
internal class InFlightDeduplicator<K, V>(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    private val loading = HashMap<K, Deferred<V?>>()
    val inFlightCount: Int get() = loading.size

    suspend fun getOrLoad(
        key: K,
        readCache: () -> V?,
        writeCache: (V) -> Unit,
        load: suspend () -> V?,
    ): V? {
        readCache()?.let { return it }
        val task = loading.getOrPut(key) {
            scope.async {
                try {
                    val value = withContext(io) { load() }
                    if (value != null) writeCache(value)
                    value
                } finally {
                    loading.remove(key)
                }
            }
        }
        return task.await()
    }
}

/**
 * CoverStore downloads posters once, keeps them on disk as JPEG, scaled
 * down, and in memory as bitmaps while there is room. The CDN serves HEIC,
 * which Android reads from 9 on.
 */
class CoverStore(private val dir: File) {
    companion object {
        /** The longest side covers are kept at, in pixels: a grid's poster on a dense screen, or the series page's. */
        const val MAX_PIXELS = 600
        private const val MAX_DISK_BYTES = 150L * 1024L * 1024L
        private const val PRUNE_DISK_TARGET_BYTES = 120L * 1024L * 1024L
        private const val PRUNE_EVERY_SAVES = 40

        private fun memoryCacheLimitBytes(): Int {
            val dynamic = (Runtime.getRuntime().maxMemory() / 6L)
                .coerceIn(16L shl 20, 96L shl 20)
            return dynamic.toInt()
        }
    }

    private val memory = object : LruCache<String, Bitmap>(memoryCacheLimitBytes()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val savesSincePrune = java.util.concurrent.atomic.AtomicInteger(0)

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        when (level) {
            android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> Unit
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ->
                memory.trimToSize(memory.size() / 2)
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ->
                memory.trimToSize(memory.size() / 4)
            else -> if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                memory.evictAll()
            }
        }
    }

    fun clearMemory() = memory.evictAll()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Dispatchers.IO.limitedParallelism(6)
    private val deduplicator = InFlightDeduplicator<String, Bitmap>(scope, io)

    init {
        dir.mkdirs()
    }

    /** The cover at `raw` if memory has it: views show it at once, without a fade. */
    fun cached(raw: String): Bitmap? = if (raw.isEmpty()) null else memory.get(key(raw))

    /** The cover at `raw`, from memory, the disk or the CDN. Call it on the main thread. */
    suspend fun image(raw: String): Bitmap? {
        if (raw.isEmpty()) return null
        val k = key(raw)
        return deduplicator.getOrLoad(
            key = k,
            readCache = { memory.get(k) },
            writeCache = { memory.put(k, it) },
            load = { load(k, raw) },
        )
    }

    /** The cover's JPEG, if the disk has it. */
    fun jpeg(raw: String): ByteArray? {
        if (raw.isEmpty()) return null
        val cached = file(key(raw)).takeIf { it.isFile } ?: return null
        if (cached.length() > MAX_COVER_DOWNLOAD_BYTES) {
            cached.delete()
            return null
        }
        val bytes = runCatching { cached.readBytes() }.getOrNull() ?: run {
            cached.delete()
            return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            cached.delete()
            return null
        }
        return bytes
    }

    /** Names a cover by its URL without the query, whose signature changes from one response to the next. */
    private fun key(raw: String): String {
        val u = runCatching { Uri.parse(raw) }.getOrNull()
        val name = if (u?.host != null) u.host + u.path.orEmpty() else raw
        return MessageDigest.getInstance("SHA-1").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun file(k: String) = File(dir, "$k.jpg")

    private fun load(k: String, raw: String): Bitmap? {
        val path = file(k)
        if (path.exists()) {
            if (path.length() > MAX_COVER_DOWNLOAD_BYTES) {
                path.delete()
            } else {
                decodeScaled(ImageDecoder.createSource(path))?.let { return it }
                path.delete()
            }
        }
        val bytes = download(raw) ?: return null
        val img = decodeScaled(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) ?: return null
        save(img, path)
        return img
    }

    private fun decodeScaled(source: ImageDecoder.Source): Bitmap? = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width.coerceAtLeast(1)
            val h = info.size.height.coerceAtLeast(1)
            val scale = MAX_PIXELS.toDouble() / max(w, h)
            if (scale < 1) {
                decoder.setTargetSize(
                    (w * scale).roundToInt().coerceAtLeast(1),
                    (h * scale).roundToInt().coerceAtLeast(1),
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (e: Exception) {
        null
    }

    private fun download(raw: String): ByteArray? {
        val conn = runCatching { URL(raw).openConnection() as HttpURLConnection }.getOrNull() ?: return null
        return try {
            conn.connectTimeout = 30_000
            conn.readTimeout = 30_000
            if (conn.responseCode != 200) return null
            val declaredLength = conn.getHeaderFieldLong("Content-Length", -1L)
            if (declaredLength > MAX_COVER_DOWNLOAD_BYTES) return null
            conn.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream(minOf(
                    declaredLength.takeIf { it > 0L }?.toInt() ?: 8 * 1024,
                    MAX_COVER_DOWNLOAD_BYTES,
                ))
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > MAX_COVER_DOWNLOAD_BYTES - total) return null
                    output.write(buffer, 0, count)
                    total += count
                }
                output.toByteArray()
            }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun save(img: Bitmap, path: File) {
        val tmp = File(path.parentFile, "${path.name}.${java.util.UUID.randomUUID()}.tmp")
        try {
            val compressed = FileOutputStream(tmp).use {
                img.compress(Bitmap.CompressFormat.JPEG, 85, it)
            }
            if (!compressed || !tmp.renameTo(path)) {
                tmp.delete()
                return
            }
            if (savesSincePrune.incrementAndGet() >= PRUNE_EVERY_SAVES) {
                savesSincePrune.set(0)
                pruneDiskCache()
            }
        } catch (_: Exception) {
            tmp.delete()
        }
    }

    private fun pruneDiskCache() {
        val now = System.currentTimeMillis()
        dir.listFiles { f ->
            f.isFile && f.extension == "tmp" && now - f.lastModified() > 10 * 60_000L
        }.orEmpty().forEach { it.delete() }
        val files = dir.listFiles { f -> f.isFile && f.extension == "jpg" }.orEmpty()
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= PRUNE_DISK_TARGET_BYTES) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }
}
