package com.kadaliao.kaixinguo.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/** A season known to the local follow-up scanner, including seasons not yet playable. */
data class FollowUpSeason(
    val seriesID: String,
    val title: String,
    val number: Int,
    val episodeCount: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("series_id", seriesID)
        .put("title", title)
        .put("number", number)
        .put("episode_count", episodeCount)

    companion object {
        fun fromJson(json: JSONObject): FollowUpSeason? {
            val id = json.optString("series_id")
            if (id.isBlank()) return null
            return FollowUpSeason(
                seriesID = id,
                title = json.optString("title"),
                number = json.optInt("number", 1).coerceAtLeast(1),
                episodeCount = json.optInt("episode_count").coerceAtLeast(0),
            )
        }
    }
}

/** A local request to keep checking a drama, independent of the official reservation feature. */
data class FollowUp(
    val seriesID: String,
    val title: String,
    val cover: String = "",
    val seasons: List<FollowUpSeason> = emptyList(),
    /** False until the first successful scan establishes a reliable baseline. */
    val initialized: Boolean = false,
    val addedAt: Instant = Instant.now(),
    val lastCheckedAt: Instant = zeroTime,
    val lastDeepSearchAt: Instant = zeroTime,
) {
    val maxSeasonNumber: Int
        get() = seasons.maxOfOrNull { it.number } ?: followUpSeasonNumber(title) ?: 1

    fun toJson(): JSONObject = JSONObject()
        .put("series_id", seriesID)
        .put("title", title)
        .put("cover", cover)
        .put("seasons", JSONArray().apply { seasons.forEach { put(it.toJson()) } })
        .put("initialized", initialized)
        .put("added_at", formatRFC3339(addedAt))
        .put("last_checked_at", formatRFC3339(lastCheckedAt))
        .put("last_deep_search_at", formatRFC3339(lastDeepSearchAt))

    companion object {
        fun fromJson(json: JSONObject): FollowUp? {
            val id = json.optString("series_id")
            if (id.isBlank()) return null
            val savedSeasons = json.optJSONArray("seasons") ?: JSONArray()
            return FollowUp(
                seriesID = id,
                title = json.optString("title", id),
                cover = json.optString("cover"),
                seasons = (0 until savedSeasons.length()).mapNotNull {
                    savedSeasons.optJSONObject(it)?.let(FollowUpSeason::fromJson)
                },
                initialized = json.optBoolean("initialized"),
                addedAt = parseRFC3339(json.optString("added_at")) ?: zeroTime,
                lastCheckedAt = parseRFC3339(json.optString("last_checked_at")) ?: zeroTime,
                lastDeepSearchAt = parseRFC3339(json.optString("last_deep_search_at")) ?: zeroTime,
            )
        }
    }
}

/** A change found by a scan; it is shown inside the app, never as a system notification. */
data class FollowUpNotice(
    val key: String,
    val rootSeriesID: String,
    val targetSeriesID: String,
    val title: String,
    val message: String,
    val createdAt: Instant = Instant.now(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("key", key)
        .put("root_series_id", rootSeriesID)
        .put("target_series_id", targetSeriesID)
        .put("title", title)
        .put("message", message)
        .put("created_at", formatRFC3339(createdAt))

    companion object {
        fun fromJson(json: JSONObject): FollowUpNotice? {
            val key = json.optString("key")
            val target = json.optString("target_series_id")
            if (key.isBlank() || target.isBlank()) return null
            return FollowUpNotice(
                key = key,
                rootSeriesID = json.optString("root_series_id"),
                targetSeriesID = target,
                title = json.optString("title"),
                message = json.optString("message"),
                createdAt = parseRFC3339(json.optString("created_at")) ?: zeroTime,
            )
        }
    }
}

private data class FollowUpSnapshot(
    val items: List<FollowUp> = emptyList(),
    val notices: List<FollowUpNotice> = emptyList(),
    val seenNoticeKeys: List<String> = emptyList(),
    val lastAnnouncementScanAt: Instant = zeroTime,
) {
    fun toJson(): String = JSONObject()
        .put("version", 1)
        .put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        .put("notices", JSONArray().apply { notices.forEach { put(it.toJson()) } })
        .put("seen_notice_keys", JSONArray(seenNoticeKeys))
        .put("last_announcement_scan_at", formatRFC3339(lastAnnouncementScanAt))
        .toString()

    companion object {
        fun fromJson(text: String): FollowUpSnapshot {
            val json = JSONObject(text)
            val items = json.optJSONArray("items") ?: JSONArray()
            val notices = json.optJSONArray("notices") ?: JSONArray()
            val seen = json.optJSONArray("seen_notice_keys") ?: JSONArray()
            return FollowUpSnapshot(
                items = (0 until items.length()).mapNotNull {
                    items.optJSONObject(it)?.let(FollowUp::fromJson)
                },
                notices = (0 until notices.length()).mapNotNull {
                    notices.optJSONObject(it)?.let(FollowUpNotice::fromJson)
                },
                seenNoticeKeys = (0 until seen.length()).map { seen.optString(it) }.filter { it.isNotBlank() }.takeLast(500),
                lastAnnouncementScanAt = parseRFC3339(json.optString("last_announcement_scan_at")) ?: zeroTime,
            )
        }
    }
}

/** Main-thread observable state backed by one atomic JSON snapshot in app-private storage. */
class FollowUps(dataDir: File) {
    private val store = JSONFile(
        File(dataDir, "follow-ups.json"),
        encode = FollowUpSnapshot::toJson,
        decode = FollowUpSnapshot::fromJson,
    )
    private var seenNoticeKeys = emptyList<String>()

    private val initial = store.load() ?: FollowUpSnapshot()
    var items by mutableStateOf(initial.items)
        private set
    var notices by mutableStateOf(initial.notices)
        private set
    var lastAnnouncementScanAt by mutableStateOf(initial.lastAnnouncementScanAt)
        private set
    var scanning by mutableStateOf(false)
        internal set

    init {
        seenNoticeKeys = initial.seenNoticeKeys
    }

    fun findForSeries(seriesID: String): FollowUp? =
        items.firstOrNull { item -> item.seriesID == seriesID || item.seasons.any { it.seriesID == seriesID } }

    fun isFollowing(seriesID: String): Boolean = findForSeries(seriesID) != null

    fun add(item: FollowUp): Boolean {
        if (items.size >= 200 || items.any { existing ->
                existing.seriesID == item.seriesID ||
                    existing.seasons.any { season -> season.seriesID == item.seriesID } ||
                    item.seasons.any { season -> season.seriesID == existing.seriesID }
            }) return false
        items = items + item
        persist()
        return true
    }

    fun update(item: FollowUp) {
        if (items.none { it.seriesID == item.seriesID }) return
        items = items.map { if (it.seriesID == item.seriesID) item else it }
        persist()
    }

    fun removeBySeriesID(seriesID: String): Boolean {
        val item = findForSeries(seriesID) ?: return false
        items = items.filterNot { it.seriesID == item.seriesID }
        notices = notices.filterNot { it.rootSeriesID == item.seriesID }
        persist()
        return true
    }

    /** Queues each discovered state transition once, even across app restarts. */
    fun queueNotices(incoming: List<FollowUpNotice>) {
        val seen = seenNoticeKeys.toMutableSet()
        val additions = incoming.distinctBy { it.key }.filter { it.key.isNotBlank() && seen.add(it.key) }
        if (additions.isEmpty()) return
        seenNoticeKeys = (seenNoticeKeys + additions.map { it.key }).distinct().takeLast(500)
        notices = (notices + additions).takeLast(100)
        persist()
    }

    fun dismissNotices(keys: List<String>) {
        if (keys.isEmpty()) return
        val wanted = keys.toSet()
        val next = notices.filterNot { it.key in wanted }
        if (next.size == notices.size) return
        notices = next
        persist()
    }

    fun markAnnouncementScanAt(whenAt: Instant) {
        lastAnnouncementScanAt = whenAt
        persist()
    }

    fun flush() = store.flush()

    private fun persist() {
        store.save(
            FollowUpSnapshot(
                items = items,
                notices = notices,
                seenNoticeKeys = seenNoticeKeys,
                lastAnnouncementScanAt = lastAnnouncementScanAt,
            ),
        )
    }
}

private val followUpSeasonTitle = Regex("(?:第\\s*)?([0-9一二两三四五六七八九十百零〇]+)\\s*(?:季|部)\\s*$")

/** Finds a numbered season suffix in titles such as "短剧名：第三季" or "短剧名 第 3 部". */
internal fun followUpSeasonNumber(title: String): Int? =
    followUpSeasonTitle.find(title.trim())?.groupValues?.getOrNull(1)?.let(::chineseNumber)?.takeIf { it > 0 }

/** Removes an explicit season suffix so different seasons can be compared safely. */
internal fun followUpRootTitle(title: String): String {
    val clean = title.trim().trim { it in "《》〈〉「」『』【】\\\"' " }
    val match = followUpSeasonTitle.find(clean)
    val root = if (match == null) clean else clean.substring(0, match.range.first)
    return root.trim().trimEnd('：', ':', ' ', '-', '—', '_', '·', '|')
}

/** Compares the series title, ignoring a season suffix and common title punctuation. */
internal fun followUpSameSeriesTitle(first: String, second: String): Boolean {
    fun normalize(value: String) = followUpRootTitle(value).lowercase()
        .filterNot { it.isWhitespace() || it in "《》〈〉「」『』【】()（）:：-_—·|\\\"'" }
    val a = normalize(first)
    return a.isNotEmpty() && a == normalize(second)
}
