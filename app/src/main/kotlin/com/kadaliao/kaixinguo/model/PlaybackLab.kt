package com.kadaliao.kaixinguo.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File

enum class DiskCacheMode(
    val id: String,
    val title: String,
    val summary: String,
) {
    OFF("off", "关闭", "不读写内部存储媒体缓存，只使用内存缓存和正常网络读取。"),
    ON_DEMAND("on_demand", "按需介入", "网络读取反复失败时才临时启用闪存缓存；平时不扫描、不读取、不写入媒体缓存。"),
    ACTIVE("active", "主动缓存", "播放数据会读写内部存储缓存，允许对后续集进行正文预取。");

    companion object {
        fun fromId(id: String): DiskCacheMode = entries.firstOrNull { it.id == id } ?: ON_DEMAND
    }
}

/** One-tap profiles configure actual scheduler and media-byte cache behavior. */
enum class PlaybackLabPreset(
    val id: String,
    val title: String,
    val summary: String,
    val delaySeconds: Int,
    val resourceDepth: Int,
    val ramLimitMiB: Int,
    val diskModeId: String,
    val diskLimitMiB: Int,
    val mediaPrefetchEnabled: Boolean,
    val prefetchLimitMiB: Int,
) {
    DEFAULT(
        id = "default",
        title = "默认方案",
        summary = "兼容优先。内存缓存有限；网络稳定时不读写视频闪存缓存，异常时才按需介入。",
        delaySeconds = 9,
        resourceDepth = 1,
        ramLimitMiB = 128,
        diskModeId = DiskCacheMode.ON_DEMAND.id,
        diskLimitMiB = 1024,
        mediaPrefetchEnabled = false,
        prefetchLimitMiB = 128,
    ),
    OPTIMIZED(
        id = "optimized",
        title = "流畅优化",
        summary = "内存与内部存储协作，提前准备两集，适合希望切集更从容的手机。",
        delaySeconds = 5,
        resourceDepth = 2,
        ramLimitMiB = 512,
        diskModeId = DiskCacheMode.ACTIVE.id,
        diskLimitMiB = 2048,
        mediaPrefetchEnabled = true,
        prefetchLimitMiB = 128,
    ),
    FLAGSHIP(
        id = "flagship",
        title = "旗舰性能",
        summary = "内存优先，尽量整集预取后续两集；视频正文默认不写入闪存。",
        delaySeconds = 3,
        resourceDepth = 2,
        ramLimitMiB = 2048,
        diskModeId = DiskCacheMode.OFF.id,
        diskLimitMiB = 0,
        mediaPrefetchEnabled = true,
        prefetchLimitMiB = 0,
    ),
    CUSTOM(
        id = "custom",
        title = "自定义",
        summary = "手动设置的播放实验室参数。",
        delaySeconds = 9,
        resourceDepth = 1,
        ramLimitMiB = 128,
        diskModeId = DiskCacheMode.ON_DEMAND.id,
        diskLimitMiB = 1024,
        mediaPrefetchEnabled = false,
        prefetchLimitMiB = 128,
    );

    companion object {
        fun fromId(id: String): PlaybackLabPreset = entries.firstOrNull { it.id == id } ?: DEFAULT
        val oneTap: List<PlaybackLabPreset> = listOf(DEFAULT, OPTIMIZED, FLAGSHIP)
    }
}

enum class EpisodeTransitionMode(
    val id: String,
    val title: String,
    val shortTitle: String,
    val summary: String,
) {
    CLASSIC("classic", "经典切集（默认）", "经典切集", "播完当前集再加载下一集；兼容性最好，资源占用最低。"),
    QUEUE("queue", "队列预排（方案 A）", "队列预排", "单播放器提前排入下一集，尝试复用解码管线；资源占用接近默认方案。"),
    DUAL_RELAY("dual_relay", "双核接力（方案 B）", "双核接力", "第二个播放器提前准备下一集；支持静音预渲染首帧，额外占用解码器资源。");

    companion object {
        fun fromId(id: String): EpisodeTransitionMode = entries.firstOrNull { it.id == id } ?: CLASSIC
    }
}

data class PlaybackLabConfig(
    val profileId: String = PlaybackLabPreset.DEFAULT.id,
    val prewarmEnabled: Boolean = true,
    val delaySeconds: Int = 9,
    val resourceDepth: Int = 1,
    val ramLimitMiB: Int = 128,
    val diskModeId: String = DiskCacheMode.ON_DEMAND.id,
    val diskLimitMiB: Int = 1024,
    val mediaPrefetchEnabled: Boolean = false,
    /** 0 means: prefetch a full episode when disk caching is available, otherwise use the available RAM budget. */
    val prefetchLimitMiB: Int = 128,
    /** Additional upcoming episode bodies to cache beyond the resource/header prewarming depth. */
    val mediaPrefetchDepth: Int = 0,
    /** Number of previously played episode streams to retain in RAM; 0 means keep until RAM LRU evicts them. */
    val backCacheEpisodes: Int = 2,
    /** Episode transition engine; legacy profiles deliberately stay on CLASSIC. */
    val transitionModeId: String = EpisodeTransitionMode.CLASSIC.id,
    /** Plan A: seconds of actual playback remaining before the next item is queued; zero queues immediately. */
    val queueLeadSeconds: Int = 15,
    val queueCrossSeason: Boolean = true,
    /** Plan B: seconds of actual playback remaining before the standby player starts preparing. */
    val relayLeadSeconds: Int = 12,
    val relayPrerenderFirstFrame: Boolean = true,
    /** Plan B: transition lead in milliseconds; zero waits for STATE_ENDED. */
    val relayHandoffLeadMs: Int = 40,
    val suppressControlsOnAutoNext: Boolean = false,
) {
    val transitionMode: EpisodeTransitionMode get() = EpisodeTransitionMode.fromId(transitionModeId)
    val profile: PlaybackLabPreset get() = PlaybackLabPreset.fromId(profileId)
    val diskMode: DiskCacheMode get() = DiskCacheMode.fromId(diskModeId)

    fun normalized(): PlaybackLabConfig = copy(
        profileId = if (PlaybackLabPreset.entries.any { it.id == profileId }) profileId else PlaybackLabPreset.CUSTOM.id,
        delaySeconds = delaySeconds.coerceIn(0, 60),
        resourceDepth = resourceDepth.coerceIn(1, 5),
        ramLimitMiB = ramLimitMiB.coerceIn(16, 4096),
        diskModeId = DiskCacheMode.fromId(diskModeId).id,
        diskLimitMiB = diskLimitMiB.coerceIn(0, 16 * 1024),
        prefetchLimitMiB = prefetchLimitMiB.coerceIn(0, 1024),
        mediaPrefetchDepth = mediaPrefetchDepth.coerceIn(0, 50),
        backCacheEpisodes = backCacheEpisodes.coerceIn(0, 50),
        transitionModeId = EpisodeTransitionMode.fromId(transitionModeId).id,
        queueLeadSeconds = queueLeadSeconds.coerceIn(0, 120),
        relayLeadSeconds = relayLeadSeconds.coerceIn(3, 60),
        relayHandoffLeadMs = (relayHandoffLeadMs.coerceIn(0, 300) / 10) * 10,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", 6)
        .put("profileId", profileId)
        .put("prewarmEnabled", prewarmEnabled)
        .put("delaySeconds", delaySeconds)
        .put("resourceDepth", resourceDepth)
        .put("ramLimitMiB", ramLimitMiB)
        .put("diskModeId", diskModeId)
        .put("diskLimitMiB", diskLimitMiB)
        .put("mediaPrefetchEnabled", mediaPrefetchEnabled)
        .put("prefetchLimitMiB", prefetchLimitMiB)
        .put("mediaPrefetchDepth", mediaPrefetchDepth)
        .put("backCacheEpisodes", backCacheEpisodes)
        .put("transitionModeId", transitionModeId)
        .put("queueLeadSeconds", queueLeadSeconds)
        .put("queueCrossSeason", queueCrossSeason)
        .put("relayLeadSeconds", relayLeadSeconds)
        .put("relayPrerenderFirstFrame", relayPrerenderFirstFrame)
        .put("relayHandoffLeadMs", relayHandoffLeadMs)
        .put("suppressControlsOnAutoNext", suppressControlsOnAutoNext)

    companion object {
        fun forPreset(preset: PlaybackLabPreset): PlaybackLabConfig {
            val p = if (preset == PlaybackLabPreset.CUSTOM) PlaybackLabPreset.DEFAULT else preset
            return PlaybackLabConfig(
                profileId = p.id,
                prewarmEnabled = true,
                delaySeconds = p.delaySeconds,
                resourceDepth = p.resourceDepth,
                ramLimitMiB = p.ramLimitMiB,
                diskModeId = p.diskModeId,
                diskLimitMiB = p.diskLimitMiB,
                mediaPrefetchEnabled = p.mediaPrefetchEnabled,
                prefetchLimitMiB = p.prefetchLimitMiB,
                mediaPrefetchDepth = 0,
                backCacheEpisodes = 2,
            )
        }

        fun fromJson(json: JSONObject): PlaybackLabConfig {
            val schemaVersion = json.optInt("schemaVersion", 1)
            val id = json.optString("profileId", PlaybackLabPreset.DEFAULT.id)
            val base = forPreset(PlaybackLabPreset.fromId(id))
            val diskModeId = json.optString("diskModeId", base.diskModeId)
            val savedMediaPrefetch = json.optBoolean("mediaPrefetchEnabled", base.mediaPrefetchEnabled)
            // In schema v2, the default/on-demand profile stored the toggle as true even
            // though body prefetch was disabled by policy. Migrate that old implicit value
            // to OFF so upgrading does not unexpectedly start prefetching video bodies.
            val mediaPrefetchEnabled = if (
                schemaVersion < 3 && DiskCacheMode.fromId(diskModeId) == DiskCacheMode.ON_DEMAND
            ) false else savedMediaPrefetch
            val legacyTransitionMode = if (schemaVersion < 6) EpisodeTransitionMode.CLASSIC.id else base.transitionModeId
            return base.copy(
                profileId = id,
                prewarmEnabled = json.optBoolean("prewarmEnabled", base.prewarmEnabled),
                delaySeconds = json.optInt("delaySeconds", base.delaySeconds),
                resourceDepth = json.optInt("resourceDepth", base.resourceDepth),
                ramLimitMiB = json.optInt("ramLimitMiB", base.ramLimitMiB),
                diskModeId = diskModeId,
                diskLimitMiB = json.optInt("diskLimitMiB", base.diskLimitMiB),
                mediaPrefetchEnabled = mediaPrefetchEnabled,
                prefetchLimitMiB = json.optInt("prefetchLimitMiB", base.prefetchLimitMiB),
                mediaPrefetchDepth = json.optInt("mediaPrefetchDepth", 0),
                backCacheEpisodes = json.optInt("backCacheEpisodes", base.backCacheEpisodes),
                transitionModeId = json.optString("transitionModeId", legacyTransitionMode),
                queueLeadSeconds = json.optInt("queueLeadSeconds", base.queueLeadSeconds),
                queueCrossSeason = json.optBoolean("queueCrossSeason", base.queueCrossSeason),
                relayLeadSeconds = json.optInt("relayLeadSeconds", base.relayLeadSeconds),
                relayPrerenderFirstFrame = json.optBoolean("relayPrerenderFirstFrame", base.relayPrerenderFirstFrame),
                relayHandoffLeadMs = json.optInt("relayHandoffLeadMs", base.relayHandoffLeadMs),
                suppressControlsOnAutoNext = json.optBoolean("suppressControlsOnAutoNext", base.suppressControlsOnAutoNext),
            ).normalized()
        }
    }
}

/** Live counters sourced from the actual byte-cache implementation. */
data class PlaybackLabStats(
    val memoryTargetBytes: Long = 0,
    val memoryEffectiveBudgetBytes: Long = 0,
    val memoryAllocatedBytes: Long = 0,
    val memoryCachedBytes: Long = 0,
    /** Number of distinct episode streams with at least one byte retained in RAM. */
    val memoryCachedEpisodes: Int = 0,
    val memoryHitBytes: Long = 0,
    val diskCacheInitialized: Boolean = false,
    val diskUsedBytes: Long = 0,
    val diskLimitBytes: Long = 0,
    val diskHitBytes: Long = 0,
    val networkBytes: Long = 0,
    val prefetchedBytes: Long = 0,
    val diskStatus: String = "尚未启用",
    val diskError: String = "",
)

/** The mobile-data and Wi-Fi profiles are saved independently in the same local settings file. */
internal data class PlaybackLabSettings(
    val mobileConfig: PlaybackLabConfig,
    val wifiConfig: PlaybackLabConfig,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", 6)
        .put("mobileConfig", mobileConfig.toJson())
        .put("wifiConfig", wifiConfig.toJson())

    companion object {
        fun defaults(): PlaybackLabSettings {
            val mobile = PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT)
            return PlaybackLabSettings(mobile, wifiDefaults())
        }

        fun fromJson(json: JSONObject): PlaybackLabSettings {
            val settingsSchemaVersion = json.optInt("schemaVersion", 1)
            val mobileJson = json.optJSONObject("mobileConfig")
            if (mobileJson != null) {
                val mobile = PlaybackLabConfig.fromJson(mobileJson)
                val savedWifi = json.optJSONObject("wifiConfig")?.let(PlaybackLabConfig::fromJson)
                // Versions before schema 5 generated an unusually aggressive Wi-Fi profile
                // automatically. Migrate that generated profile only; preserve user-edited
                // profiles, even when they deliberately use active disk caching.
                val wifi = when {
                    savedWifi == null -> wifiDefaults()
                    settingsSchemaVersion < 5 && isLegacyAggressiveWifiDefaults(savedWifi) -> wifiDefaults()
                    else -> savedWifi
                }
                return PlaybackLabSettings(mobile, wifi)
            }

            // Migrate the previous single-profile settings without discarding the owner's mobile choices.
            val legacy = PlaybackLabConfig.fromJson(json)
            val mobile = legacy.copy(
                mediaPrefetchDepth = json.optInt("mediaPrefetchDepth", 0),
                backCacheEpisodes = json.optInt("backCacheEpisodes", 2),
            ).normalized()
            return PlaybackLabSettings(mobile, wifiDefaults())
        }

        /** A conservative Wi-Fi profile is the same compatibility-first path as the default preset. */
        private fun wifiDefaults(): PlaybackLabConfig =
            PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT)

        private fun isLegacyAggressiveWifiDefaults(config: PlaybackLabConfig): Boolean =
            config.profileId == PlaybackLabPreset.CUSTOM.id &&
                config.prewarmEnabled &&
                config.delaySeconds == 5 &&
                config.resourceDepth == 5 &&
                config.ramLimitMiB >= 512 &&
                config.diskMode == DiskCacheMode.ACTIVE &&
                config.diskLimitMiB >= 4096 &&
                config.mediaPrefetchEnabled &&
                config.prefetchLimitMiB == 0 &&
                (config.mediaPrefetchDepth == 0 || config.mediaPrefetchDepth == 30) &&
                config.backCacheEpisodes == 0
    }
}

/** Small JSON-backed store; writes are serialized away from the UI thread by JSONFile. */
class PlaybackLabStore(dataDir: File) {
    private val storage = JSONFile(
        File(dataDir, "playback-lab.json"),
        encode = { it.toJson().toString() },
        decode = { raw -> runCatching { PlaybackLabSettings.fromJson(JSONObject(raw)) }.getOrElse { PlaybackLabSettings.defaults() } },
    )
    private val initial = storage.load() ?: PlaybackLabSettings.defaults()

    var mobileConfig by mutableStateOf(initial.mobileConfig)
        private set
    var wifiConfig by mutableStateOf(initial.wifiConfig)
        private set
    var isWifi by mutableStateOf(false)
        private set

    val config: PlaybackLabConfig get() = configFor(isWifi)

    fun configFor(wifi: Boolean): PlaybackLabConfig = if (wifi) wifiConfig else mobileConfig

    fun setNetworkMode(wifi: Boolean): Boolean {
        if (isWifi == wifi) return false
        isWifi = wifi
        return true
    }

    fun applyPreset(preset: PlaybackLabPreset, forWifi: Boolean = isWifi) {
        if (preset == PlaybackLabPreset.CUSTOM) return
        update(PlaybackLabConfig.forPreset(preset), forWifi)
    }

    fun update(next: PlaybackLabConfig, forWifi: Boolean = isWifi) {
        val safe = next.normalized()
        if (forWifi) wifiConfig = safe else mobileConfig = safe
        storage.save(PlaybackLabSettings(mobileConfig, wifiConfig))
    }
}
