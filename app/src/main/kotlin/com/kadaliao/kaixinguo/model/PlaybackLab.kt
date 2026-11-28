package com.kadaliao.kaixinguo.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File

/** The one-tap profiles intentionally configure only controls that are wired to the player. */
enum class PlaybackLabPreset(
    val id: String,
    val title: String,
    val summary: String,
    val delaySeconds: Int,
    val resourceDepth: Int,
) {
    DEFAULT(
        id = "default",
        title = "默认方案",
        summary = "兼容优先。等待播放稳定后，只准备下一集的播放地址与文件结构。",
        delaySeconds = 9,
        resourceDepth = 1,
    ),
    OPTIMIZED(
        id = "optimized",
        title = "流畅优化",
        summary = "更早准备后续资源，适合希望切集更从容的中高端手机。",
        delaySeconds = 5,
        resourceDepth = 2,
    ),
    FLAGSHIP(
        id = "flagship",
        title = "旗舰性能",
        summary = "更早开始，并提前准备后续两集的播放资源。",
        delaySeconds = 3,
        resourceDepth = 2,
    ),
    CUSTOM(
        id = "custom",
        title = "自定义",
        summary = "手动设置的播放预热参数。",
        delaySeconds = 9,
        resourceDepth = 1,
    );

    companion object {
        fun fromId(id: String): PlaybackLabPreset = entries.firstOrNull { it.id == id } ?: DEFAULT
        val oneTap: List<PlaybackLabPreset> = listOf(DEFAULT, OPTIMIZED, FLAGSHIP)
    }
}

/**
 * Persistent playback-lab configuration. These settings currently control real resource
 * prewarming; media-body cache controls are intentionally not represented until implemented.
 */
data class PlaybackLabConfig(
    val profileId: String = PlaybackLabPreset.DEFAULT.id,
    val prewarmEnabled: Boolean = true,
    val delaySeconds: Int = 9,
    val resourceDepth: Int = 1,
) {
    val profile: PlaybackLabPreset get() = PlaybackLabPreset.fromId(profileId)

    fun normalized(): PlaybackLabConfig = copy(
        profileId = if (PlaybackLabPreset.entries.any { it.id == profileId }) profileId else PlaybackLabPreset.CUSTOM.id,
        delaySeconds = delaySeconds.coerceIn(0, 60),
        resourceDepth = resourceDepth.coerceIn(1, 5),
    )

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("profileId", profileId)
        .put("prewarmEnabled", prewarmEnabled)
        .put("delaySeconds", delaySeconds)
        .put("resourceDepth", resourceDepth)

    companion object {
        fun forPreset(preset: PlaybackLabPreset): PlaybackLabConfig {
            val actual = if (preset == PlaybackLabPreset.CUSTOM) PlaybackLabPreset.DEFAULT else preset
            return PlaybackLabConfig(
                profileId = actual.id,
                prewarmEnabled = true,
                delaySeconds = actual.delaySeconds,
                resourceDepth = actual.resourceDepth,
            )
        }

        fun fromJson(json: JSONObject): PlaybackLabConfig = PlaybackLabConfig(
            profileId = json.optString("profileId", PlaybackLabPreset.DEFAULT.id),
            prewarmEnabled = json.optBoolean("prewarmEnabled", true),
            delaySeconds = json.optInt("delaySeconds", 9),
            resourceDepth = json.optInt("resourceDepth", 1),
        ).normalized()
    }
}

/** Small JSON-backed store; writes are serialized away from the UI thread by JSONFile. */
class PlaybackLabStore(dataDir: File) {
    private val storage = JSONFile(
        File(dataDir, "playback-lab.json"),
        encode = { it.toJson().toString() },
        decode = { raw -> runCatching { PlaybackLabConfig.fromJson(JSONObject(raw)) }.getOrDefault(PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT)) },
    )

    var config by mutableStateOf(
        (storage.load() ?: PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT)).normalized(),
    )
        private set

    fun applyPreset(preset: PlaybackLabPreset) {
        if (preset == PlaybackLabPreset.CUSTOM) return
        update(PlaybackLabConfig.forPreset(preset))
    }

    fun update(next: PlaybackLabConfig) {
        val safe = next.normalized()
        config = safe
        storage.save(safe)
    }
}
