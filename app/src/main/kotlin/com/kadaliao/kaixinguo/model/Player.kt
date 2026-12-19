package com.kadaliao.kaixinguo.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.openhongguo.DanmakuOptions
import dev.openhongguo.Episode
import dev.openhongguo.Playback
import dev.openhongguo.PlaybackResult
import dev.openhongguo.Stream
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

/** What the video is doing, as the player hears it. */
enum class TimeControl { PAUSED, WAITING, PLAYING }

/** VideoListener hears what the video does. */
interface VideoListener {
    fun statusChanged()

    /** The episode played to its end. */
    fun ended()

    /** The episode can't go on; `message` says why, in the viewer's words. */
    fun failed(message: String, decoderFailure: Boolean = false, details: VideoFailureDetails? = null)

    /** The episode's picture, as width over height, once the video knows it. */
    fun aspectChanged(aspect: Float)

    /** The single-player playlist advanced to an item prepared by the app. */
    fun transitionedToQueued(episodeId: String) {}
    fun standbyFailed(episodeId: String) {}
}

/** VideoItem is an episode as the video plays it, with what the lock screen shows. */
class VideoItem(
    val uri: String,
    val episodeId: String,
    val title: String,
    val subtitle: String,
    val artwork: ByteArray?,
    val artworkUri: String,
    val quality: Int = 0,
    val codec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Long = 0L,
)

/**
 * Video is what shows the episodes: ExoPlayer in the app, a fake in the
 * tests. It belongs to the main thread.
 */
interface Video {
    val hasItem: Boolean

    /** Seconds into the episode; NaN without one. */
    val position: Double

    /** The episode's length in seconds; NaN until known. */
    val duration: Double

    /** Whether it plays, or waits to, rather than being paused. */
    val wantsToPlay: Boolean
    val status: TimeControl

    /** The speed it plays at, now and for the episodes after. */
    var speed: Float
    var listener: VideoListener?

    fun load(item: VideoItem, start: Double)
    fun clear()
    fun play()
    fun pause()
    fun seek(seconds: Double)

    /** Optional transition-engine capabilities; defaults keep test fakes/source clients compatible. */
    val activeSlot: Int get() = 0
    val lastSwitchLatencyMs: Long? get() = null
    fun configureTransitionEngine(mode: EpisodeTransitionMode) {}
    fun queueNext(item: VideoItem) {}
    fun clearQueuedNext() {}
    fun prepareStandby(item: VideoItem, prerenderFirstFrame: Boolean) {}
    fun clearStandby() {}
    fun isStandbyReady(episodeId: String): Boolean = false
    fun isStandbyFirstFrameRendered(episodeId: String): Boolean = false
    fun swapToStandby(episodeId: String, speed: Float): Boolean = false
}

/** Streams makes an episode's file on the CDN playable, decrypting it with its key, and returns its URI. */
fun interface Streams {
    fun register(sources: List<String>, key: ByteArray?): String

    /** Registers a stable episode/quality cache namespace so previously watched bytes can be reused. */
    fun register(sources: List<String>, key: ByteArray?, cacheId: String): String =
        register(sources, key)

    /** Whether a prewarmed stream URI is still registered and ready to be reused. */
    fun isRegistered(uri: String): Boolean = true

    /** Warms the stream's size and encryption layout before the viewer switches to it. */
    fun prepare(uri: String) {}

    fun configure(config: PlaybackLabConfig) {}
    fun shouldPrefetchMediaBody(): Boolean = false
    fun prefetchMedia(uri: String, maxBytes: Long, priority: Int, storeInRam: Boolean = true): Long = 0L
    fun releaseMemory(uri: String) {}
    fun demoteMemory(uri: String) {}
    fun noteNetworkTrouble() {}
    fun stats(): PlaybackLabStats = PlaybackLabStats()
}

sealed interface PlayerState {
    data object Idle : PlayerState
    data object Resolving : PlayerState // finding the episode's file
    data object ResettingDevice : PlayerState // replacing the anonymous device
    data object Buffering : PlayerState // the video loads
    data object Playing : PlayerState
    data class Failed(val message: String, val diagnostic: PlaybackFailure? = null) : PlayerState
}

/** What a press and hold on the video has done to its speed. */
enum class DoubleSpeed {
    OFF,
    HELD, // until the finger lifts
    LOCKED, // until the viewer turns it off
}

/** When playback stops by itself: never, at the end of the episode playing, or some minutes from now. */
sealed interface Sleep {
    data object Off : Sleep
    data object EndOfEpisode : Sleep
    data class Minutes(val minutes: Int) : Sleep
}

/** Player is the episode the player shows, and the video that plays it. It belongs to the main thread. */
class Player internal constructor(
    private val app: AppModel,
    val video: Video,
    private val streams: Streams,
) {
    companion object {
        /** The speeds shown as one-tap shortcuts in the compact speed menu. */
        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f, 4f, 5f)

        /** Fine-speed slider range and its 0.1x increment (44 interior slider steps). */
        const val SPEED_MIN = 0.5f
        const val SPEED_MAX = 5f
        const val SPEED_STEP = 0.1f
        const val SPEED_SLIDER_STEPS = 44

        /** Round slider positions to integer tenths before converting back to ExoPlayer's Float. */
        fun snapSpeed(value: Float): Float {
            val bounded = value.coerceIn(SPEED_MIN, SPEED_MAX)
            val tenths = (bounded * 10f).roundToInt()
            return (tenths.toFloat() / 10f).coerceIn(SPEED_MIN, SPEED_MAX)
        }

        /**
         * Stable display text for a Float playback rate.
         * Format via scaled integers so binary Float tails such as 0.90000004
         * never leak into labels or change their measured width.
         */
        fun speedText(value: Float): String {
            val hundredths = (value.coerceIn(SPEED_MIN, SPEED_MAX) * 100f).roundToInt()
            val whole = hundredths / 100
            val fraction = hundredths % 100
            return when {
                fraction == 0 -> whole.toString()
                fraction % 10 == 0 -> "$whole.${fraction / 10}"
                else -> "$whole.${fraction.toString().padStart(2, '0')}"
            }
        }

        /** The speed a press and hold on the video plays at. */
        const val DOUBLE_RATE = 2f
    }

    var seriesID by mutableStateOf<String?>(null)
        private set
    var number by mutableIntStateOf(0)
        private set
    var state by mutableStateOf<PlayerState>(PlayerState.Idle)
        private set

    /** Whether the player's screen shows. */
    var isPresented by mutableStateOf(false)

    /** Whether picture in picture shows the video, so leaving the screen keeps it playing. */
    var inPictureInPicture by mutableStateOf(false)

    /**
     * Whether the video is paused, rather than playing or waiting to. The
     * video only tells of changes, so this starts as the video does.
     */
    var paused by mutableStateOf(video.status == TimeControl.PAUSED)
        private set

    /**
     * The speed the viewer chose, from the speed menu or by locking double
     * speed on; the episodes after play at it too.
     */
    var speed by mutableFloatStateOf(1f)
        private set
    var doubleSpeed by mutableStateOf(DoubleSpeed.OFF)
        private set

    /** The speed before double speed, which it goes back to. */
    var baseRate by mutableFloatStateOf(1f)
        private set

    /** The definitions the episode comes in, as lines, best first: 1080, 720, …; and the one playing. */
    var qualities by mutableStateOf(emptyList<Int>())
        private set
    var quality by mutableIntStateOf(0)
        private set

    /** Codec and dimensions of the selected source, for diagnostics. */
    var selectedCodec by mutableStateOf("")
        private set
    var sourceWidth by mutableIntStateOf(0)
        private set
    var sourceHeight by mutableIntStateOf(0)
        private set
    var sourceBitrate by mutableStateOf(0L)
        private set
    private var decoderFallbackTried = false
    private var sameQualityCodecFallbackTried = false
    private var preferAvcForCurrentEpisode = false
    private var availableStreams: List<Stream> = emptyList()
    /** A decoder-only quality override for this episode; never persists as the user's preference. */
    private var decoderFallbackQuality: Int? = null

    /** The definition the viewer picked, which later episodes keep to as near as they can; null for the best. */
    var preferredQuality by mutableStateOf<Int?>(null)
        private set
    var sleep by mutableStateOf<Sleep>(Sleep.Off)
        private set

    /** When a sleep in minutes pauses the video. */
    var sleepAt by mutableStateOf<Instant?>(null)
        private set

    /** Whether the episode's picture is wider than it is tall: from its stream at first, then from the video itself. */
    var wide by mutableStateOf(false)
        private set

    /** Whether the viewer has left the app, the episode paused until they come back. */
    var away by mutableStateOf(false)
        private set
    private var playOnReturn by mutableStateOf(false) // it played as they left
    private var startPaused by mutableStateOf(false) // the episode starting shows without playing

    /** Whether comments fly over the video: on unless the viewer turned them off. */
    var showDanmaku by mutableStateOf(true)
        private set

    /** The comments on the episode starting or playing, as many as have come, in the order they came. */
    var danmaku by mutableStateOf(emptyList<Comment>())
        private set

    var searchOverlayDismissGeneration by mutableIntStateOf(0)
        private set

    fun dismissSearchOverlay() {
        searchOverlayDismissGeneration++
    }

    private var start = 0.0 // where to start, in seconds
    private var gen = 0 // tells this start from later ones
    private var pending = false // waits for the series to load
    private var initialEndRecovered = false // one recovery attempt for EOF before first playback
    private var episodeID = "" // the episode the video plays
    private val futures = LinkedHashMap<String, Future>()
    private var prefetchJob: Job? = null
    private var prewarmNeedsResume = false
    private data class PreparedTransition(
        val seriesID: String,
        val episodeNumber: Int,
        val episodeId: String,
        val result: PlaybackResult,
        val item: VideoItem,
        val qualities: List<Int>,
        val quality: Int,
        val codec: String,
        val width: Int,
        val height: Int,
        val bitrate: Long,
    )
    private var queuedTransition: PreparedTransition? = null
    private var standbyTransition: PreparedTransition? = null
    private var transitionJob: Job? = null
    private var transitionWatchKey: String? = null
    private var preparingTransitionKey: String? = null
    private var transitionAttemptedKey: String? = null
    var transitionStatus by mutableStateOf("待命")
        private set
    var lastTransitionWasAuto by mutableStateOf(false)
        private set
    private var pendingAutoNext = false
    private var activeStreamUri: String? = null
    private var activeStreamEpisodeId: String? = null
    /** Previously played streams, oldest first; zero retention means the RAM LRU owns eviction. */
    private val playedStreamUris = LinkedHashMap<String, String>()
    var prewarmStatus by mutableStateOf("待命")
        private set
    var prewarmEpisodes by mutableStateOf(emptyList<Int>())
        private set
    private data class PrefetchedStream(
        val result: PlaybackResult,
        val quality: Int?,
        val uri: String,
        val episodeNumber: Int,
    )
    private val prefetchedStreams = LinkedHashMap<String, PrefetchedStream>()
    private var sleepJob: Job? = null
    private var ticker: Job? = null
    private var danmakuFor = "" // the episode whose comments are here, or on their way
    private var danmakuJob: Job? = null

    /** Future is an episode's playback model being resolved, shared by the start of the episode and the prefetch before it. */
    private class Future {
        lateinit var result: Deferred<Result<PlaybackResult>>
        var outcome: Result<PlaybackResult>? = null
    }

    init {
        video.listener = object : VideoListener {
            override fun statusChanged() = timeControlChanged()
            override fun ended() = this@Player.ended()
            override fun failed(message: String, decoderFailure: Boolean, details: VideoFailureDetails?) =
                itemFailed(message, decoderFailure, details)
            override fun aspectChanged(aspect: Float) {
                if (episodeID.isNotEmpty()) wide = aspect > 1f
            }
            override fun transitionedToQueued(episodeId: String) = onQueuedTransition(episodeId)
            override fun standbyFailed(episodeId: String) {
                if (standbyTransition?.episodeId == episodeId) {
                    standbyTransition = null
                    if (app.playbackLab.config.transitionMode == EpisodeTransitionMode.DUAL_RELAY) {
                        transitionStatus = "副核预热失败，届时回退经典切集"
                    }
                }
            }
        }
    }

    /** The series playing, once its page has loaded. */
    val page: SeriesPage? get() = seriesID?.let { app.seriesEntry(it) }

    /** Current episode identifier for reports, including failures before ExoPlayer is prepared. */
    val diagnosticEpisodeId: String
        get() = episodeID.ifBlank { page?.episode(number)?.id.orEmpty() }

    // MARK: - Starting an episode

    /**
     * Opens the player on episode n of the series, from start seconds in;
     * `paused`, it shows the episode there without playing it.
     */
    fun play(seriesID: String, n: Int, start: Double = 0.0, paused: Boolean = false) {
        val wasAutomaticNext = pendingAutoNext
        pendingAutoNext = false
        val readyStandby = standbyTransition?.takeIf {
            app.playbackLab.config.transitionMode == EpisodeTransitionMode.DUAL_RELAY &&
                it.seriesID == seriesID && it.episodeNumber == n && start == 0.0 && !paused &&
                video.isStandbyReady(it.episodeId)
        }
        if (readyStandby != null) {
            val oldPage = page
            val oldNumber = number
            val oldPosition = video.position
            val oldDuration = video.duration
            val nextSpeed = if (doubleSpeed == DoubleSpeed.HELD) DOUBLE_RATE else speed
            if (video.swapToStandby(readyStandby.episodeId, nextSpeed)) {
                if (oldPage != null) {
                    record(oldPage, oldNumber, oldPosition.takeIf { it.isFinite() } ?: 0.0,
                        oldDuration.takeIf { it.isFinite() } ?: 0.0, finished = false)
                }
                commitPreparedTransition(readyStandby, isAuto = wasAutomaticNext, previousAlreadyRecorded = true, fromStandby = true)
                return
            }
        }
        lastTransitionWasAuto = wasAutomaticNext
        clearTransitionState()
        prefetchJob?.cancel()
        prefetchJob = null
        gen++
        if (seriesID != this.seriesID || n != number) {
            decoderFallbackTried = false
            sameQualityCodecFallbackTried = false
            preferAvcForCurrentEpisode = false
            decoderFallbackQuality = null
            availableStreams = emptyList()
        }
        if (seriesID != this.seriesID) wide = false // another series may be shot the other way
        this.seriesID = seriesID
        number = n
        this.start = start
        startPaused = paused
        away = false // one asked for while away, as from the notification, plays there
        pending = false
        initialEndRecovered = false
        state = PlayerState.Resolving
        isPresented = true
        // In picture in picture the old episode stays in the window until the next replaces it.
        stopItem(keep = inPictureInPicture)
        val sp = app.seriesEntry(seriesID)
        if (sp.series == null) {
            pending = true // fillPending starts it
            if (!sp.loading) app.loadSeries(sp)
            return
        }
        startEpisode(sp)
    }

    /** Starts the episode that waited for its series, or says why it can't. */
    internal fun fillPending(sp: SeriesPage) {
        if (!pending || seriesID != sp.id) return
        pending = false
        if (sp.series == null) {
            state = PlayerState.Failed(friendly(sp.error))
            return
        }
        startEpisode(sp)
    }

    private fun startEpisode(sp: SeriesPage) {
        val ep = sp.episode(number)
        if (ep == null) {
            state = PlayerState.Failed("没有第 $number 集")
            return
        }
        if (!ep.playable) {
            state = PlayerState.Failed("这一集需要登录才能观看")
            return
        }
        if (sp.isBook) {
            state = PlayerState.Failed("这是小说或有声书，不能播放")
            return
        }
        state = PlayerState.Resolving
        sp.reveal(number)
        record(sp, number, start, 0.0, finished = false)
        loadDanmaku(sp.id, ep.id)
        val gen = gen
        val start = start
        val paused = startPaused
        val f = resolve(ep)
        app.scope.launch {
            val result = f.result.await()
            if (this@Player.gen != gen) return@launch
            try {
                val item = makeItem(result.getOrThrow(), sp, ep)
                state = PlayerState.Buffering
                episodeID = ep.id
                video.load(item, start)
                video.speed = speed
                when {
                    paused -> {}
                    away -> playOnReturn = true // the viewer left while it was on its way
                    else -> video.play()
                }
                if (doubleSpeed == DoubleSpeed.HELD) video.speed = DOUBLE_RATE // a finger still down, from the episode before
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = PlayerState.Failed(friendly(e), PlaybackFailure.from(e, ep.id, SdkDiagnostics.snapshot()))
                futures.remove(ep.id) // try afresh next time
            }
        }
    }

    /** The episode's playback model, resolving it unless a prefetch did or is doing it. */
    private fun resolve(ep: Episode): Future {
        futures[ep.id]?.let { f ->
            val o = f.outcome ?: return f
            val r = o.getOrNull()
            if (r != null && !expired(r.playback)) return f
        }
        val f = Future()
        val id = ep.id
        f.result = app.scope.async {
            attempt { app.catalog.resolvePlayback(id) }.also { f.outcome = it }
        }
        futures.remove(id)
        futures[id] = f
        while (futures.size > 64) {
            val oldest = futures.keys.firstOrNull { it != id && it != episodeID } ?: break
            futures.remove(oldest)
        }
        return f
    }

    /**
     * The item that plays the stream of the model nearest the definition
     * the viewer picked, decrypting it with its key.
     */
    private fun makeItem(r: PlaybackResult, sp: SeriesPage, ep: Episode): VideoItem {
        val pb = r.playback
        val targetQuality = decoderFallbackQuality ?: preferredQuality
        val available = playable(pb.streams)
        val preferredCodec = if (preferAvcForCurrentEpisode) "avc" else null
        val s = pickStream(available, targetQuality, preferredCodec) ?: throw AppError("这一集没有可以播放的视频")
        availableStreams = available
        if (s.hls || s.dash || pb.audioUrl.isNotEmpty()) throw AppError("暂不支持这种视频格式")
        var key: ByteArray? = null
        if (pb.protected || s.protected) {
            val k = r.contentKey ?: throw (r.contentKeyError ?: AppError("无法解密这一集"))
            key = hexBytes(k.key)
            if (key.size != 16) throw AppError("无法解密这一集")
        }
        val sources = mutableListOf(s.url.trim())
        if (s.backupUrl.isNotBlank() && s.backupUrl != s.url) sources += s.backupUrl.trim()
        val warmedEntry = prefetchedStreams.remove(ep.id)
        val warmed = warmedEntry?.takeIf { it.result === r && it.quality == targetQuality }
        val cacheId = "${sp.id}|${ep.id}|${lines(s)}|${s.codec}|${s.width}x${s.height}|${s.bitrate}"
        val reusableWarm = warmed?.takeIf { streams.isRegistered(it.uri) }
        val uri = reusableWarm?.uri ?: streams.register(sources, key, cacheId)
        if (warmedEntry != null && warmedEntry.uri != uri) streams.releaseMemory(warmedEntry.uri)
        rememberActiveStream(ep.id, uri)
        debugLog { "play: ${ep.id} ${s.definition} ${s.codec} encrypted=${key != null} prefetched=${reusableWarm != null}" }
        qualities = playable(pb.streams).map(::lines).toSortedSet().sortedDescending()
        quality = lines(s)
        selectedCodec = s.codec
        sourceWidth = s.width
        sourceHeight = s.height
        sourceBitrate = s.bitrate.toLong()
        if (s.width > 0 && s.height > 0) wide = s.width > s.height
        val series = sp.series
        val cover = series?.coverUrl.orEmpty()
        return VideoItem(
            uri, ep.id, series?.title.orEmpty(), "第 ${ep.number} 集", app.artwork(cover), cover,
            quality = quality, codec = s.codec, width = s.width, height = s.height, bitrate = s.bitrate.toLong(),
        )
    }

    /** Keeps recently played episode bytes for backward seeks while letting the configured RAM LRU do the rest. */
    private fun rememberActiveStream(episodeId: String, uri: String) {
        val previousUri = activeStreamUri
        val previousEpisode = activeStreamEpisodeId
        if (previousUri != null && previousEpisode != null && previousUri != uri) {
            if (previousEpisode != episodeId) {
                playedStreamUris.remove(previousEpisode)
                playedStreamUris[previousEpisode] = previousUri
                streams.demoteMemory(previousUri)
            } else {
                // A different quality/source for the same episode replaces its old RAM namespace.
                streams.releaseMemory(previousUri)
            }
        }
        playedStreamUris.remove(episodeId)
        activeStreamUri = uri
        activeStreamEpisodeId = episodeId
        prunePlayedStreamCache()
    }

    private fun prunePlayedStreamCache() {
        val keep = app.playbackLab.config.backCacheEpisodes
        if (keep <= 0) return
        while (playedStreamUris.size > keep) {
            val oldest = playedStreamUris.entries.firstOrNull() ?: return
            playedStreamUris.remove(oldest.key)
            streams.releaseMemory(oldest.value)
        }
    }

    /** Lets the episode go, as another starts; `keep` leaves it on screen, paused, until the next replaces it. */
    private fun stopItem(keep: Boolean = false) {
        video.pause()
        episodeID = "" // what the old item does no longer counts
        if (!keep) video.clear()
    }

    // MARK: - Moving between episodes

    /** Plays the episode d after the one playing, if there is one. */
    fun step(d: Int) {
        val sp = page ?: return
        if (d > 0) {
            app.following(sp, number)?.let { play(it.first, it.second) }
        } else if (sp.episode(number + d) != null) {
            play(sp.id, number + d)
        }
    }

    val hasNext: Boolean get() = page?.let { app.following(it, number) } != null

    val hasPrevious: Boolean get() = page?.episode(number - 1) != null

    /** Cancels stale work and applies the current playback-lab scheduling settings. */
    fun refreshPrewarmSettings() {
        clearTransitionState()
        prunePlayedStreamCache()
        prefetchJob?.cancel()
        prefetchJob = null
        prewarmEpisodes = emptyList()
        val sp = page
        if (!app.playbackLab.config.prewarmEnabled) {
            prewarmNeedsResume = false
            prewarmStatus = "自动预热已关闭"
            if (sp != null && state == PlayerState.Playing && !paused && isPresented) startTransitionWatcher(sp)
            return
        }
        if (sp != null && state == PlayerState.Playing && !paused && isPresented) {
            prewarmNeedsResume = false
            prefetch(sp)
            startTransitionWatcher(sp)
        } else {
            prewarmNeedsResume = true
            prewarmStatus = "设置已保存，等待播放稳定"
        }
    }

    // MARK: - Pausing and speed

    /** Pauses the video, or plays it on; from the start again if it had ended. */
    fun togglePause() {
        if (!video.hasItem) return
        if (video.wantsToPlay && video.status != TimeControl.PAUSED) {
            video.pause()
            return
        }
        val d = video.duration
        if (episodeID.isEmpty() || (d.isFinite() && video.position >= d - 0.5)) {
            video.seek(0.0)
            start = 0.0
            initialEndRecovered = false
            if (episodeID.isEmpty()) episodeID = page?.episode(number)?.id.orEmpty()
        }
        video.play()
    }

    /** Moves d seconds on through the episode, or back when d is negative. */
    fun skip(d: Double) {
        if (!video.hasItem) return
        var t = maxOf(0.0, video.position + d)
        val end = video.duration
        if (end.isFinite()) t = minOf(t, maxOf(0.0, end - 1))
        video.seek(t)
    }

    /** Plays at r from now on, for the episodes after too. */
    fun chooseSpeed(r: Float) {
        if (r != DOUBLE_RATE && doubleSpeed == DoubleSpeed.LOCKED) doubleSpeed = DoubleSpeed.OFF
        speed = r
        video.speed = r
    }

    /** Plays the episode on in the definition nearest q, and the episodes after in it too. */
    fun chooseQuality(q: Int) {
        val mustRestart = q != quality || decoderFallbackQuality != null
        decoderFallbackTried = false
        sameQualityCodecFallbackTried = false
        preferAvcForCurrentEpisode = false
        decoderFallbackQuality = null
        preferredQuality = q
        val id = seriesID ?: return
        if (!mustRestart || !(state == PlayerState.Playing || state == PlayerState.Buffering)) return
        val t = video.position
        play(id, number, if (t.isFinite()) t else 0.0)
    }

    fun chooseSleep(s: Sleep) {
        val wasEndOfEpisode = sleep == Sleep.EndOfEpisode
        sleep = s
        if (s == Sleep.EndOfEpisode) {
            clearTransitionState("定时关闭（播完本集），已取消下集衔接")
        }
        sleepJob?.cancel()
        sleepJob = null
        sleepAt = null
        val m = (s as? Sleep.Minutes)?.minutes
        if (m != null) {
            sleepAt = Instant.now().plusSeconds(m * 60L)
            sleepJob = app.scope.launch {
                delay(m * 60_000L)
                video.pause()
                sleep = Sleep.Off
                sleepAt = null
            }
        }
        if (wasEndOfEpisode && s != Sleep.EndOfEpisode &&
            state == PlayerState.Playing && !paused && isPresented
        ) {
            page?.let(::startTransitionWatcher)
        }
    }

    /** Tries the episode again, afresh, from where the viewer got to. */
    fun retry() {
        val id = seriesID ?: return
        var from = start
        val w = app.history.get(id)
        if (w != null && w.episode == number && !w.finished) from = maxOf(from, w.position - 3)
        play(id, number, from)
    }

    /** Replaces the anonymous device, then retries this episode from its saved position. */
    fun retryWithFreshDevice() {
        val id = seriesID ?: return
        val n = number
        val ep = page?.episode(n) ?: return
        var from = start
        val watch = app.history.get(id)
        if (watch != null && watch.episode == n && !watch.finished) from = maxOf(from, watch.position - 3)
        from = from.coerceAtLeast(0.0)

        clearTransitionState()
        prefetchJob?.cancel()
        prefetchJob = null
        val token = ++gen
        pending = false
        state = PlayerState.ResettingDevice
        stopItem()
        app.scope.launch {
            try {
                app.catalog.resetDevice()
                if (gen != token) return@launch
                clearAllStreamCaches()
                play(id, n, from)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == token) {
                    state = PlayerState.Failed(friendly(e), PlaybackFailure.from(e, ep.id, SdkDiagnostics.snapshot()))
                }
            }
        }
    }

    /**
     * Pauses, as the viewer leaves the player, unless picture in picture
     * goes on showing it. An episode still on its way won't start.
     */
    fun leave() {
        isPresented = false
        if (inPictureInPicture) return
        clearTransitionState()
        prefetchJob?.cancel()
        prefetchJob = null
        dropDanmaku()
        video.pause()
        if (state == PlayerState.Resolving || state == PlayerState.ResettingDevice) {
            gen++
            pending = false
            state = PlayerState.Idle
        }
    }

    // MARK: - Leaving the app

    /**
     * Whether the episode plays, or is on its way to, rather than paused:
     * what the viewer coming back to the app, or the next launch, goes on with.
     */
    val playing: Boolean
        get() = when {
            away -> playOnReturn
            state == PlayerState.Resolving -> !startPaused
            state == PlayerState.Buffering || state == PlayerState.Playing -> !paused
            else -> false
        }

    /**
     * Pauses the episode as the viewer leaves the app, noting where they got
     * to and whether it played, so that coming back plays it on.
     */
    fun leaveApp() {
        if (!isPresented || away) return
        playOnReturn = playing
        away = true
        video.pause()
        progress()
    }

    /** Plays the episode on as the viewer comes back to the app, if it played as they left. */
    fun returnToApp() {
        if (!away) return
        val play = playOnReturn
        away = false
        playOnReturn = false
        if (play && isPresented && video.hasItem && (state == PlayerState.Buffering || state == PlayerState.Playing)) video.play()
    }

    // MARK: - Double speed while held

    /** Starts a press and hold on the video: double speed until it ends, unless double speed is locked on already. */
    fun beginHold() {
        if (speed == DOUBLE_RATE) { // locked here, or picked from the speed menu
            doubleSpeed = DoubleSpeed.LOCKED
            return
        }
        doubleSpeed = DoubleSpeed.HELD
        baseRate = speed
        video.speed = DOUBLE_RATE
        video.play()
    }

    /**
     * Ends a press and hold. A swipe during it flips the lock: down while
     * held locks double speed on, for the episodes after too; up while
     * locked goes back to the speed before.
     */
    fun endHold(swiped: Boolean) {
        when {
            doubleSpeed == DoubleSpeed.HELD && swiped -> {
                doubleSpeed = DoubleSpeed.LOCKED
                chooseSpeed(DOUBLE_RATE)
            }
            (doubleSpeed == DoubleSpeed.HELD && !swiped) || (doubleSpeed == DoubleSpeed.LOCKED && swiped) -> {
                doubleSpeed = DoubleSpeed.OFF
                chooseSpeed(baseRate)
            }
        }
    }

    // MARK: - Comments over the video

    /** Shows the comments over the video, the episode's own, or hides them; the episodes after follow suit. */
    fun chooseDanmaku(on: Boolean) {
        showDanmaku = on
        if (!on) {
            dropDanmaku()
            return
        }
        val sp = page ?: return
        sp.episode(number)?.let { loadDanmaku(sp.id, it.id) }
    }

    /**
     * Fetches the episode's comments unless they are here or on their way;
     * another episode's go. They come a stretch of the episode at a time,
     * and a stretch may have none with more to come after. A failure leaves
     * those that came, and the episode's next start tries afresh.
     */
    private fun loadDanmaku(seriesID: String, episode: String) {
        if (!showDanmaku || episode == danmakuFor) return
        dropDanmaku()
        danmakuFor = episode
        danmakuJob = app.scope.launch {
            val seen = HashSet<String>()
            var cursor: String? = null
            repeat(100) { // short of a server that never says it is done
                val r = attempt { app.catalog.listDanmaku(seriesID, episode, DanmakuOptions(cursor = cursor)) }.getOrElse {
                    debugLog { "danmaku: $episode: $it" }
                    danmakuFor = ""
                    return@launch
                }
                val got = r.items.filter { seen.add(it.id) }.mapNotNull(::comment)
                if (got.isNotEmpty()) danmaku = danmaku + got
                val next = r.cursor
                if (!r.hasMore || next.isNullOrEmpty() || next == cursor) return@launch
                cursor = next
            }
        }
    }

    private fun dropDanmaku() {
        danmakuJob?.cancel()
        danmakuJob = null
        danmakuFor = ""
        danmaku = emptyList()
    }

    // MARK: - What the video does

    private fun timeControlChanged() {
        val status = video.status
        paused = status == TimeControl.PAUSED
        if (away && status != TimeControl.PAUSED) {
            // Played from the notification or a headset: the viewer has it in hand from there.
            away = false
            playOnReturn = false
        }
        tick(status == TimeControl.PLAYING)
        if (episodeID.isEmpty()) return
        val sp = page ?: return
        when (status) {
            TimeControl.PLAYING -> {
                val transitionedToPlaying = state != PlayerState.Playing
                if (transitionedToPlaying) {
                    state = PlayerState.Playing
                    start = 0.0 // Initial resume offset only matters until playback has actually started.
                }
                if (transitionedToPlaying || prewarmNeedsResume) {
                    prewarmNeedsResume = false
                    prefetch(sp)
                }
                startTransitionWatcher(sp)
            }
            TimeControl.WAITING -> if (state == PlayerState.Playing) {
                state = PlayerState.Buffering
                if (prefetchJob?.isActive == true) {
                    prefetchJob?.cancel()
                    prefetchJob = null
                    prewarmNeedsResume = true
                    prewarmStatus = "当前播放缓冲，预热暂缓"
                }
            }
            TimeControl.PAUSED -> {
                progress()
                if (prefetchJob?.isActive == true) {
                    prefetchJob?.cancel()
                    prefetchJob = null
                    prewarmNeedsResume = true
                    prewarmStatus = "播放已暂停，等待恢复"
                }
            }
        }
    }

    /** Records where the viewer is every 3 seconds while the video plays. */
    private fun tick(on: Boolean) {
        if (!on) {
            ticker?.cancel()
            ticker = null
            return
        }
        if (ticker != null) return
        ticker = app.scope.launch {
            while (isActive) {
                delay(3000)
                val staleQueued = queuedTransition?.takeIf { expired(it.result.playback) }
                val staleStandby = standbyTransition?.takeIf { expired(it.result.playback) }
                if (staleQueued != null || staleStandby != null) {
                    clearTransitionState("下集预备链接已过期，等待重新准备")
                    page?.let { sp ->
                        if (state == PlayerState.Playing && !paused && isPresented) startTransitionWatcher(sp)
                    }
                }
                progress()
            }
        }
    }

    private fun itemFailed(
        message: String,
        decoderFailure: Boolean = false,
        details: VideoFailureDetails? = null,
    ) {
        if (episodeID.isEmpty()) return
        debugLog { "player: $message" }
        if (decoderFailure && !sameQualityCodecFallbackTried && isHevcCodec(selectedCodec)) {
            val hasSameQualityAvc = availableStreams.any {
                lines(it) == quality && isAvcCodec(it.codec) && !it.hls && !it.dash
            }
            val id = seriesID
            if (hasSameQualityAvc && id != null) {
                sameQualityCodecFallbackTried = true
                preferAvcForCurrentEpisode = true
                val current = video.position
                val saved = app.history.get(id)?.takeIf { it.episode == number && !it.finished }?.position ?: start
                val resumeAt = if (current.isFinite() && current >= 0.0 &&
                    (current > 0.0 || state == PlayerState.Playing)
                ) current else saved
                SdkDiagnostics.record(
                    "playback decoder fallback: ${quality}p HEVC -> ${quality}p AVC; ${details?.errorCodeName ?: message}",
                )
                debugLog { "decoder failed at ${quality}p HEVC; retrying same-definition AVC from ${resumeAt}s" }
                play(id, number, resumeAt.coerceAtLeast(0.0))
                return
            }
        }
        if (decoderFailure && !decoderFallbackTried) {
            val lower = qualities.filter { it < quality }.maxOrNull()
            val id = seriesID
            if (lower != null && id != null) {
                decoderFallbackTried = true
                val current = video.position
                val saved = app.history.get(id)?.takeIf { it.episode == number && !it.finished }?.position ?: start
                val resumeAt = if (current.isFinite() && current >= 0.0 &&
                    (current > 0.0 || state == PlayerState.Playing)
                ) current else saved
                decoderFallbackQuality = lower
                SdkDiagnostics.record("playback decoder fallback: ${quality}p -> ${lower}p; ${details?.errorCodeName ?: message}")
                debugLog { "decoder failed at ${quality}p; retrying at ${lower}p from ${resumeAt}s" }
                play(id, number, resumeAt.coerceAtLeast(0.0))
                return
            }
        }
        clearTransitionState("当前播放失败，已取消下集衔接")
        val failure = details?.let {
            PlaybackFailure.fromVideoError(it, episodeID, SdkDiagnostics.snapshot())
        } ?: PlaybackFailure.fallback(message, episodeID, SdkDiagnostics.snapshot())
        state = PlayerState.Failed(message, failure)
        futures.remove(episodeID)
    }

    /**
     * Resolves and warms the configured number of upcoming episodes after stable playback.
     * This is resource/header preparation, not a download of the video body.
     */
    private fun prefetch(sp: SeriesPage) {
        prefetchJob?.cancel()
        prefetchJob = null
        prewarmEpisodes = emptyList()
        val config = app.playbackLab.config
        if (!config.prewarmEnabled) {
            prewarmStatus = "自动预热已关闭"
            return
        }

        val currentNumber = number
        val currentGen = gen
        prewarmStatus = if (config.delaySeconds == 0) "准备开始预热" else "等待播放稳定"
        prefetchJob = app.scope.launch {
            try {
                delay(config.delaySeconds * 1_000L)
                if (!prewarmStillValid(sp, currentNumber, currentGen)) {
                    if (gen == currentGen && seriesID == sp.id && number == currentNumber) {
                        prewarmStatus = if (paused) "播放已暂停，等待恢复" else "播放状态变化，预热暂缓"
                    }
                    return@launch
                }

                val prepared = mutableListOf<Int>()
                var bodyPrefetchedCount = 0
                val totalDepth = config.resourceDepth +
                    if (config.mediaPrefetchEnabled) config.mediaPrefetchDepth else 0
                for (offset in 1..totalDepth) {
                    if (!prewarmStillValid(sp, currentNumber, currentGen)) break
                    val nextNumber = currentNumber + offset
                    val next = sp.episode(nextNumber)
                    if (next == null) {
                        if (offset == 1) sp.nextSeason()?.let { app.seriesPage(it.seriesId) }
                        break
                    }
                    if (!next.playable) continue

                    prewarmStatus = "正在准备第 $nextNumber 集的播放资源"
                    val result = try {
                        resolve(next).result.await().getOrThrow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        debugLog { "prefetch: resolve failed episode=${next.id}: ${e.javaClass.simpleName}" }
                        continue
                    }
                    if (!prewarmStillValid(sp, currentNumber, currentGen) || expired(result.playback)) break

                    try {
                        val playback = result.playback
                        val stream = pickStream(playback.streams, preferredQuality)
                            ?: throw AppError("下一集没有可预读的视频")
                        if (stream.hls || stream.dash || playback.audioUrl.isNotEmpty()) continue
                        var key: ByteArray? = null
                        if (playback.protected || stream.protected) {
                            val contentKey = result.contentKey ?: throw (result.contentKeyError ?: AppError("无法解密下一集"))
                            key = hexBytes(contentKey.key)
                            if (key.size != 16) throw AppError("下一集解密密钥无效")
                        }
                        val sources = mutableListOf(stream.url.trim())
                        if (stream.backupUrl.isNotBlank() && stream.backupUrl != stream.url) sources += stream.backupUrl.trim()
                        val cacheId = "${sp.id}|${next.id}|${lines(stream)}|${stream.codec}|${stream.width}x${stream.height}|${stream.bitrate}"
                        val uri = streams.register(sources, key, cacheId)
                        runInterruptible(Dispatchers.IO) { streams.prepare(uri) }

                        if (config.mediaPrefetchEnabled &&
                            streams.shouldPrefetchMediaBody() && prewarmStillValid(sp, currentNumber, currentGen)
                        ) {
                            prewarmStatus = "正在预取第 $nextNumber 集媒体正文"
                            val limitBytes = config.prefetchLimitMiB.toLong() * (1024L * 1024L)
                            try {
                                val keepInRam = offset <= config.resourceDepth
                                val readBytes = runInterruptible(Dispatchers.IO) {
                                    streams.prefetchMedia(
                                        uri, limitBytes,
                                        priority = (config.resourceDepth - offset + 2).coerceIn(1, 3),
                                        storeInRam = keepInRam,
                                    )
                                }
                                if (readBytes > 0) {
                                    bodyPrefetchedCount++
                                    debugLog { "prefetch: media body episode=${next.id} read=${readBytes}B" }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                debugLog { "prefetch: media body failed episode=${next.id}: ${e.javaClass.simpleName}" }
                            }
                        }

                        if (prewarmStillValid(sp, currentNumber, currentGen) && !expired(result.playback)) {
                            if (offset <= config.resourceDepth) {
                                prefetchedStreams.remove(next.id)
                                prefetchedStreams[next.id] = PrefetchedStream(result, preferredQuality, uri, nextNumber)
                                val maxWarm = (config.resourceDepth + 1).coerceAtLeast(2)
                                while (prefetchedStreams.size > maxWarm) {
                                    val farthestKey = prefetchedStreams.entries
                                        .maxByOrNull { kotlin.math.abs(it.value.episodeNumber - currentNumber) }
                                        ?.key ?: break
                                    val evicted = prefetchedStreams.remove(farthestKey)
                                    if (evicted != null && evicted.uri != activeStreamUri) {
                                        streams.demoteMemory(evicted.uri)
                                    }
                                }
                            }
                            prepared += nextNumber
                            prewarmEpisodes = prepared.toList()
                            prewarmStatus = when {
                                offset > config.resourceDepth && config.mediaPrefetchEnabled ->
                                    "正在预缓存第 ${nextNumber} 集正文（已处理 ${bodyPrefetchedCount} 集）"
                                bodyPrefetchedCount > 0 -> "已准备 ${prepared.size} 集资源，正文缓存 ${bodyPrefetchedCount} 集"
                                else -> "已准备 ${prepared.size} 集播放资源"
                            }
                            debugLog { "prefetch: warmed episode=${next.id} quality=${stream.definition} encrypted=${key != null}" }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        debugLog { "prefetch: stream warmup failed episode=${next.id}: ${e.javaClass.simpleName}" }
                    }
                }

                if (gen == currentGen && seriesID == sp.id && number == currentNumber) {
                    prewarmStatus = when {
                        prepared.isEmpty() -> "没有可预热的后续集"
                        bodyPrefetchedCount > 0 ->
                            "已准备 ${minOf(prepared.size, config.resourceDepth)} 集播放资源；后续正文缓存已处理 ${bodyPrefetchedCount} 集"
                        config.diskMode == DiskCacheMode.ON_DEMAND && !streams.shouldPrefetchMediaBody() ->
                            "已准备 ${prepared.size} 集资源；不主动下载正文，闪存只在网络异常后按需缓存"
                        else -> "已准备 ${prepared.size} 集播放资源"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debugLog { "prefetch: unexpected failure: ${e.javaClass.simpleName}" }
                if (gen == currentGen && seriesID == sp.id && number == currentNumber) prewarmStatus = "预热失败，可稍后重试"
            }
        }
    }

    private fun clearTransitionState(statusText: String = "待命") {
        transitionJob?.cancel()
        transitionJob = null
        transitionWatchKey = null
        preparingTransitionKey = null
        transitionAttemptedKey = null
        if (queuedTransition != null) {
            queuedTransition = null
            video.clearQueuedNext()
        }
        if (standbyTransition != null) {
            standbyTransition = null
            video.clearStandby()
        }
        transitionStatus = statusText
    }

    /**
     * A successful anonymous-device reset invalidates in-flight resolution and all stream
     * prewarm/back-cache namespaces tracked by this Player. The active player may finish
     * its current read, but subsequent reads fall back to the network and new resolution
     * cannot accidentally reuse an old Future result.
     */
    private fun clearAllStreamCaches() {
        futures.values.forEach { future ->
            if (future.outcome == null) future.result.cancel()
        }
        futures.clear()
        val uris = buildSet {
            prefetchedStreams.values.forEach { add(it.uri) }
            playedStreamUris.values.forEach { add(it) }
            activeStreamUri?.let(::add)
        }
        uris.forEach(streams::releaseMemory)
        prefetchedStreams.clear()
        playedStreamUris.clear()
        activeStreamUri = null
        activeStreamEpisodeId = null
        prewarmEpisodes = emptyList()
    }

    fun invalidatePlaybackCache() {
        clearTransitionState("匿名设备已更换，播放缓存已清理")
        gen++ // Prevent any in-flight old-identity resolution from starting playback after reset.
        prefetchJob?.cancel()
        prefetchJob = null
        clearAllStreamCaches()
        prewarmStatus = "匿名设备已更换，等待重新预热"
    }

    private fun transitionStillValid(sp: SeriesPage, currentNumber: Int, currentGen: Int, mode: EpisodeTransitionMode): Boolean =
        gen == currentGen && seriesID == sp.id && number == currentNumber &&
            state == PlayerState.Playing && !paused && isPresented && sleep != Sleep.EndOfEpisode &&
            app.playbackLab.config.transitionMode == mode

    private fun startTransitionWatcher(sp: SeriesPage) {
        val config = app.playbackLab.config
        val mode = config.transitionMode
        if (mode == EpisodeTransitionMode.CLASSIC) {
            clearTransitionState("经典模式（不提前衔接）")
            return
        }
        if (sleep == Sleep.EndOfEpisode) {
            clearTransitionState("定时关闭（播完本集），已取消下集衔接")
            return
        }
        val currentNumber = number
        val currentGen = gen
        val watchKey = sp.id + "#" + currentNumber + "#" + currentGen + "#" + mode.id
        if (transitionJob?.isActive == true && transitionWatchKey == watchKey) return
        transitionJob?.cancel()
        transitionWatchKey = watchKey
        transitionStatus = when (mode) {
            EpisodeTransitionMode.QUEUE -> "队列待命（距片尾 " + config.queueLeadSeconds + " 秒入队）"
            EpisodeTransitionMode.DUAL_RELAY -> "双核待命（距片尾 " + config.relayLeadSeconds + " 秒热启）"
            EpisodeTransitionMode.CLASSIC -> "经典模式（不提前衔接）"
        }
        transitionJob = app.scope.launch {
            while (isActive) {
                if (gen != currentGen || seriesID != sp.id || number != currentNumber) return@launch
                val live = app.playbackLab.config
                val liveMode = live.transitionMode
                if (liveMode == EpisodeTransitionMode.CLASSIC || sleep == Sleep.EndOfEpisode) {
                    clearTransitionState(if (sleep == Sleep.EndOfEpisode) "定时关闭（播完本集），已取消下集衔接" else "经典模式（不提前衔接）")
                    return@launch
                }
                if (!transitionStillValid(sp, currentNumber, currentGen, liveMode)) {
                    delay(250)
                    continue
                }
                val duration = video.duration
                val position = video.position
                val rate = video.speed.takeIf { it.isFinite() && it >= 0.5f } ?: 1f
                val remaining = if (duration.isFinite() && duration > 0.0 && position.isFinite() && position >= 0.0) {
                    ((duration - position).coerceAtLeast(0.0)) / rate.toDouble()
                } else Double.POSITIVE_INFINITY

                when (liveMode) {
                    EpisodeTransitionMode.QUEUE -> {
                        val attemptKey = sp.id + "#" + currentNumber + "#" + liveMode.id
                        val due = live.queueLeadSeconds == 0 || remaining <= live.queueLeadSeconds.toDouble()
                        if (queuedTransition == null && transitionAttemptedKey != attemptKey && due) {
                            prepareNextForTransition(sp, currentNumber, currentGen, liveMode, live)
                        }
                        delay(250)
                    }
                    EpisodeTransitionMode.DUAL_RELAY -> {
                        val attemptKey = sp.id + "#" + currentNumber + "#" + liveMode.id
                        if (standbyTransition == null && transitionAttemptedKey != attemptKey &&
                            remaining <= live.relayLeadSeconds.toDouble()
                        ) {
                            prepareNextForTransition(sp, currentNumber, currentGen, liveMode, live)
                        } else {
                            val ready = standbyTransition
                            if (ready != null && video.isStandbyReady(ready.episodeId)) {
                                transitionStatus = if (video.isStandbyFirstFrameRendered(ready.episodeId)) {
                                    "双核首帧已就绪：第 " + ready.episodeNumber + " 集"
                                } else {
                                    "双核缓冲已就绪：第 " + ready.episodeNumber + " 集"
                                }
                                val remainingMs = remaining * 1000.0
                                // Only hand off early when the next frame is already rendered.
                                // Without prerendering, an early swap can cut the old episode short
                                // while the new decoder still has to produce its first visible frame.
                                val firstFrameReady = live.relayPrerenderFirstFrame &&
                                    video.isStandbyFirstFrameRendered(ready.episodeId)
                                if (firstFrameReady && live.relayHandoffLeadMs > 0 &&
                                    remainingMs <= live.relayHandoffLeadMs.toDouble()
                                ) {
                                    if (video.swapToStandby(ready.episodeId, if (doubleSpeed == DoubleSpeed.HELD) DOUBLE_RATE else speed)) {
                                        commitPreparedTransition(ready, isAuto = true, fromStandby = true)
                                        return@launch
                                    }
                                }
                            } else if (ready != null) {
                                transitionStatus = "双核预解码中：第 " + ready.episodeNumber + " 集"
                            }
                            delay(if (remaining <= 1.5) 35 else 200)
                        }
                    }
                    EpisodeTransitionMode.CLASSIC -> return@launch
                }
            }
        }
    }

    private suspend fun prepareNextForTransition(
        sp: SeriesPage,
        currentNumber: Int,
        currentGen: Int,
        mode: EpisodeTransitionMode,
        config: PlaybackLabConfig,
    ) {
        val attemptKey = sp.id + "#" + currentNumber + "#" + mode.id
        if (transitionAttemptedKey == attemptKey) return
        transitionAttemptedKey = attemptKey
        val nextPair = app.following(sp, currentNumber) ?: run {
            transitionStatus = "已是最后一集"
            return
        }
        val nextSeriesId = nextPair.first
        val nextNumber = nextPair.second
        if (mode == EpisodeTransitionMode.QUEUE && !config.queueCrossSeason && nextSeriesId != sp.id) {
            transitionStatus = "已关闭跨季队列衔接"
            return
        }
        val targetKey = nextSeriesId + "#" + nextNumber + "#" + mode.id
        if (preparingTransitionKey == targetKey) return
        preparingTransitionKey = targetKey
        var resolvingEpisodeId: String? = null
        transitionStatus = if (mode == EpisodeTransitionMode.QUEUE) {
            "正在准备并排队第 " + nextNumber + " 集…"
        } else {
            "正在启动副核预热第 " + nextNumber + " 集…"
        }
        try {
            val nextSp = app.seriesPage(nextSeriesId)
            var waitedMs = 0
            while (waitedMs < 8_000 && (nextSp.series == null || nextSp.episode(nextNumber) == null)) {
                if (gen != currentGen || seriesID != sp.id || number != currentNumber || app.playbackLab.config.transitionMode != mode) {
                    preparingTransitionKey = null
                    return
                }
                delay(100)
                waitedMs += 100
            }
            val nextEp = nextSp.episode(nextNumber)
            if (nextSp.series == null || nextEp == null || !nextEp.playable || nextSp.isBook) {
                transitionStatus = "下集信息未及时就绪，将回退经典切集"
                preparingTransitionKey = null
                if (transitionAttemptedKey == attemptKey) transitionAttemptedKey = null
                return
            }
            resolvingEpisodeId = nextEp.id
            val result = resolve(nextEp).result.await().getOrThrow()
            if (expired(result.playback)) {
                futures.remove(nextEp.id)
                if (transitionAttemptedKey == attemptKey) transitionAttemptedKey = null
                preparingTransitionKey = null
                return
            }
            if (!transitionStillValid(sp, currentNumber, currentGen, mode)) {
                if (gen == currentGen && seriesID == sp.id && number == currentNumber &&
                    app.playbackLab.config.transitionMode == mode && sleep != Sleep.EndOfEpisode
                ) {
                    if (transitionAttemptedKey == attemptKey) transitionAttemptedKey = null
                }
                preparingTransitionKey = null
                return
            }
            val prepared = buildTransitionItem(result, nextSp, nextEp)
            runInterruptible(Dispatchers.IO) { streams.prepare(prepared.item.uri) }
            if (!transitionStillValid(sp, currentNumber, currentGen, mode)) {
                if (gen == currentGen && seriesID == sp.id && number == currentNumber &&
                    app.playbackLab.config.transitionMode == mode && sleep != Sleep.EndOfEpisode
                ) {
                    if (transitionAttemptedKey == attemptKey) transitionAttemptedKey = null
                }
                preparingTransitionKey = null
                return
            }
            when (mode) {
                EpisodeTransitionMode.QUEUE -> {
                    queuedTransition = prepared
                    video.queueNext(prepared.item)
                    transitionStatus = "队列已就绪：第 " + prepared.episodeNumber + " 集"
                }
                EpisodeTransitionMode.DUAL_RELAY -> {
                    standbyTransition = prepared
                    video.prepareStandby(prepared.item, config.relayPrerenderFirstFrame)
                    transitionStatus = if (video.isStandbyFirstFrameRendered(prepared.episodeId)) {
                        "双核首帧已就绪：第 " + prepared.episodeNumber + " 集"
                    } else "双核预解码中：第 " + prepared.episodeNumber + " 集"
                }
                EpisodeTransitionMode.CLASSIC -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            resolvingEpisodeId?.let { futures.remove(it) }
            debugLog { "transition prepare failed: " + e.javaClass.simpleName }
            transitionStatus = "下集准备失败，届时回退经典切集"
            // Do not hammer a failing source. Allow a paced retry for the same episode,
            // but only if the current episode and selected engine are still unchanged.
            if (gen == currentGen && seriesID == sp.id && number == currentNumber &&
                app.playbackLab.config.transitionMode == mode && sleep != Sleep.EndOfEpisode
            ) {
                delay(1_500)
                if (transitionAttemptedKey == attemptKey) transitionAttemptedKey = null
            }
        } finally {
            preparingTransitionKey = null
        }
    }

    private fun buildTransitionItem(r: PlaybackResult, sp: SeriesPage, ep: Episode): PreparedTransition {
        val playback = r.playback
        val stream = pickStream(playback.streams, preferredQuality) ?: throw AppError("下一集没有可播放的视频")
        if (stream.hls || stream.dash || playback.audioUrl.isNotEmpty()) throw AppError("暂不支持这种视频格式")
        var key: ByteArray? = null
        if (playback.protected || stream.protected) {
            val material = r.contentKey ?: throw (r.contentKeyError ?: AppError("无法解密下一集"))
            key = hexBytes(material.key)
            if (key.size != 16) throw AppError("下一集解密密钥无效")
        }
        val sources = mutableListOf(stream.url.trim())
        if (stream.backupUrl.isNotBlank() && stream.backupUrl != stream.url) sources += stream.backupUrl.trim()
        val cacheId = sp.id + "|" + ep.id + "|" + lines(stream) + "|" + stream.codec + "|" +
            stream.width + "x" + stream.height + "|" + stream.bitrate
        val warmed = prefetchedStreams[ep.id]?.takeIf {
            it.result === r && it.quality == preferredQuality && streams.isRegistered(it.uri)
        }
        val uri = warmed?.uri ?: streams.register(sources, key, cacheId)
        val series = sp.series
        val cover = series?.coverUrl.orEmpty()
        val item = VideoItem(
            uri, ep.id, series?.title.orEmpty(), "第 " + ep.number + " 集",
            app.artwork(cover), cover,
            quality = lines(stream), codec = stream.codec, width = stream.width,
            height = stream.height, bitrate = stream.bitrate.toLong(),
        )
        return PreparedTransition(
            sp.id, ep.number, ep.id, r, item,
            playable(playback.streams).map(::lines).toSortedSet().sortedDescending(),
            lines(stream), stream.codec, stream.width, stream.height, stream.bitrate.toLong(),
        )
    }

    private fun onQueuedTransition(episodeId: String) {
        val target = queuedTransition?.takeIf { it.episodeId == episodeId } ?: return
        commitPreparedTransition(target, isAuto = true)
    }

    private fun commitPreparedTransition(
        target: PreparedTransition,
        isAuto: Boolean,
        previousAlreadyRecorded: Boolean = false,
        fromStandby: Boolean = false,
    ) {
        val oldPage = page
        val oldNumber = number
        if (!previousAlreadyRecorded && oldPage != null) {
            if (isAuto) record(oldPage, oldNumber, 0.0, 0.0, finished = true) else progress()
        }
        prefetchJob?.cancel()
        prefetchJob = null
        transitionJob?.cancel()
        transitionJob = null
        transitionWatchKey = null
        gen++
        decoderFallbackTried = false
        sameQualityCodecFallbackTried = false
        preferAvcForCurrentEpisode = false
        availableStreams = playable(target.result.playback.streams)
        decoderFallbackQuality = null
        lastTransitionWasAuto = isAuto
        if (seriesID != target.seriesID) wide = false
        seriesID = target.seriesID
        number = target.episodeNumber
        episodeID = target.episodeId
        start = 0.0
        initialEndRecovered = false
        startPaused = false
        away = false
        playOnReturn = false
        pending = false
        prefetchedStreams.remove(target.episodeId)
        rememberActiveStream(target.episodeId, target.item.uri)
        qualities = target.qualities
        quality = target.quality
        selectedCodec = target.codec
        sourceWidth = target.width
        sourceHeight = target.height
        sourceBitrate = target.bitrate
        if (target.width > 0 && target.height > 0) wide = target.width > target.height

        queuedTransition = null
        standbyTransition = null
        preparingTransitionKey = null
        transitionAttemptedKey = null
        video.clearQueuedNext()
        if (!fromStandby) video.clearStandby()
        val nextSp = app.seriesPage(target.seriesID)
        nextSp.reveal(target.episodeNumber)
        record(nextSp, target.episodeNumber, 0.0, 0.0, finished = false)
        loadDanmaku(nextSp.id, target.episodeId)
        state = if (video.status == TimeControl.PLAYING) PlayerState.Playing else PlayerState.Buffering
        transitionStatus = "已切入第 " + target.episodeNumber + " 集"
        paused = video.status == TimeControl.PAUSED
        tick(video.status == TimeControl.PLAYING)
        prefetch(nextSp)
        startTransitionWatcher(nextSp)
    }

    private fun prewarmStillValid(sp: SeriesPage, currentNumber: Int, currentGen: Int): Boolean =
        gen == currentGen && seriesID == sp.id && number == currentNumber &&
            state == PlayerState.Playing && !paused && isPresented &&
            app.playbackLab.config.prewarmEnabled

    private fun progress() {
        if (episodeID.isEmpty() || !video.hasItem) return
        val sp = page ?: return
        val t = video.position
        if (!t.isFinite() || t <= 0) return
        val d = video.duration
        record(sp, number, t, if (d.isFinite()) d else 0.0, finished = false)
    }

    /** On to the next episode, or the next season's first, unless the sleep timer stops here. */
    internal fun ended() {
        val sp = page ?: return
        // A handoff/resume seek at EOF may produce STATE_ENDED before the first Playing state.
        if (state == PlayerState.Buffering && start > 0.0 && !initialEndRecovered) {
            val d = video.duration
            val fallback = if (d.isFinite() && d > 2.0) (d - 2.0).coerceAtLeast(0.0) else 0.0
            if (fallback < start) {
                initialEndRecovered = true
                start = fallback
                video.seek(fallback)
                video.play()
                return
            }
        }
        if (sleep == Sleep.EndOfEpisode) {
            episodeID = ""
            record(sp, number, 0.0, 0.0, finished = true)
            clearTransitionState()
            chooseSleep(Sleep.Off)
            if (state == PlayerState.Buffering) state = PlayerState.Idle
            return
        }
        val ready = standbyTransition?.takeIf {
            app.playbackLab.config.transitionMode == EpisodeTransitionMode.DUAL_RELAY &&
                video.isStandbyReady(it.episodeId)
        }
        if (ready != null && video.swapToStandby(ready.episodeId, if (doubleSpeed == DoubleSpeed.HELD) DOUBLE_RATE else speed)) {
            commitPreparedTransition(ready, isAuto = true, fromStandby = true)
            return
        }
        episodeID = "" // the pause that follows the end is no progress
        record(sp, number, 0.0, 0.0, finished = true)
        clearTransitionState()
        val next = app.following(sp, number)
        if (next != null) {
            pendingAutoNext = true
            play(next.first, next.second)
        } else if (state == PlayerState.Buffering) {
            state = PlayerState.Idle
        }
    }

    private fun record(sp: SeriesPage, n: Int, position: Double, duration: Double, finished: Boolean) {
        val s = sp.series ?: return
        app.history.record(
            Watch(
                seriesID = sp.id, title = s.title, cover = s.coverUrl, episode = n, position = position,
                duration = duration, total = sp.episodes.size, finished = finished,
                watched = if (watchedEnough(position, duration, finished)) listOf(n) else emptyList(),
            ),
        )
    }
}

/**
 * The stream of a model to play: of the definitions up to q, the best, or
 * the lowest if all are above it; the best of all when q is null. Of
 * streams the same, the richest.
 */
fun pickStream(streams: List<Stream>, near: Int? = null, preferredCodec: String? = null): Stream? {
    val ok = playable(streams)
    if (preferredCodec == null) {
        val order = compareBy<Stream>({ lines(it) }, { it.bitrate })
        if (near == null) return ok.maxWithOrNull(order)
        return ok.filter { lines(it) <= near }.maxWithOrNull(order) ?: ok.minByOrNull { lines(it) }
    }
    val order = compareBy<Stream>(
        { lines(it) },
        { if (codecMatchesPreference(it.codec, preferredCodec)) 1 else 0 },
        { it.bitrate },
    )
    if (near == null) return ok.maxWithOrNull(order)
    val withinLimit = ok.filter { lines(it) <= near }
    if (withinLimit.isNotEmpty()) return withinLimit.maxWithOrNull(order)
    val lowest = ok.minOfOrNull(::lines) ?: return null
    return ok.filter { lines(it) == lowest }
        .maxWithOrNull(compareBy<Stream>({ if (codecMatchesPreference(it.codec, preferredCodec)) 1 else 0 }, { it.bitrate }))
}

private fun codecMatchesPreference(codec: String, preferredCodec: String): Boolean =
    when (preferredCodec.lowercase()) {
        "avc", "h264" -> isAvcCodec(codec)
        "hevc", "h265" -> isHevcCodec(codec)
        else -> codec.contains(preferredCodec, ignoreCase = true)
    }

private fun isAvcCodec(codec: String): Boolean {
    val normalized = codec.lowercase().replace(".", "").replace("-", "").replace("_", "")
    return normalized.contains("h264") || normalized.contains("avc")
}

private fun isHevcCodec(codec: String): Boolean {
    val normalized = codec.lowercase().replace(".", "").replace("-", "").replace("_", "")
    return normalized.contains("hevc") || normalized.contains("h265") ||
        normalized.contains("hvc1") || normalized.contains("hev1")
}

/** The streams with somewhere to fetch them from. */
fun playable(streams: List<Stream>): List<Stream> = streams.filter { it.url.isNotBlank() }

/**
 * A stream's definition, as lines: 720 for "720p", a picture 720 wide and
 * 1280 tall included; from the short side of its picture when the label
 * doesn't say.
 */
fun lines(s: Stream): Int {
    val digits = s.definition.takeWhile { it in '0'..'9' }.toIntOrNull() ?: 0
    if (digits > 0) return digits
    val short = minOf(s.width, s.height)
    return if (short > 0) short else maxOf(s.width, s.height)
}

/**
 * Whether an episode counts as watched: played to its end, or nine tenths
 * of the way, since viewers often skip its last seconds for the next.
 */
fun watchedEnough(position: Double, duration: Double, finished: Boolean): Boolean =
    finished || (duration > 0 && position >= duration * 0.9)

/** Whether the model's CDN URLs expire within a minute. */
fun expired(pb: Playback): Boolean =
    pb.expiresAt > 0 && pb.expiresAt * 1000 < System.currentTimeMillis() + 60_000

fun hexBytes(s: String): ByteArray {
    val t = s.trim()
    if (t.length % 2 != 0) return ByteArray(0)
    return ByteArray(t.length / 2) { i ->
        val hi = Character.digit(t[2 * i], 16)
        val lo = Character.digit(t[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return ByteArray(0)
        (hi * 16 + lo).toByte()
    }
}
