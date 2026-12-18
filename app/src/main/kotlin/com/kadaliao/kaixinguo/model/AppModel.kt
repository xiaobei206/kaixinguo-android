package com.kadaliao.kaixinguo.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.openhongguo.DiscoverOptions
import dev.openhongguo.EpisodeOptions
import dev.openhongguo.ErrorCode
import dev.openhongguo.HotSearch
import dev.openhongguo.NewReleaseQuery
import dev.openhongguo.Page
import dev.openhongguo.RankBoard
import dev.openhongguo.RankContent
import dev.openhongguo.SearchOptions
import dev.openhongguo.Series
import dev.openhongguo.SeriesSummary
import dev.openhongguo.ShortRankQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException

/**
 * AppModel is the state the app shows. It belongs to the main thread: its
 * scope runs there, and work elsewhere hands its results back to it.
 */
class AppModel(
    val catalog: Catalog,
    dataDir: File,
    val cacheDir: File,
    val scope: CoroutineScope,
    video: Video,
    private val streams: Streams,
) {
    val history = History(dataDir)
    val favorites = Favorites(dataDir)
    val playbackLab = PlaybackLabStore(dataDir)
    val followUps = FollowUps(dataDir)
    private var followUpScanRunning = false
    private var followUpLastScanStartedAt = 0L

    /** The cover's JPEG, when the app has it, for what the lock screen shows. */
    var artwork: (String) -> ByteArray? = { null }

    // The catalog.
    val home = Feed(scope, discover(catalog)).apply {
        diagnosticName = "推荐"
        diagnosticContext = "Catalog.discover(DiscoverOptions); 推荐首页本地缓存文件 home.json"
    }
    private val feeds = LinkedHashMap<String, Feed>(16, 0.75f, true)
    var rankContents by mutableStateOf(emptyList<RankContent>())
        private set

    /** The chart content chosen; empty for the one the server chose. */
    var rankContent by mutableStateOf("")

    /** The board chosen; empty for the one the server chose. */
    var rankBoard by mutableStateOf("")

    /** The day of new releases chosen; empty for today. */
    var newDate by mutableStateOf("")
    var newDates by mutableStateOf(emptyList<String>())
        private set
    var hot by mutableStateOf<HotSearch?>(null)
        private set
    var hotLoading by mutableStateOf(false)
        private set
    var hotError by mutableStateOf<Throwable?>(null)
        private set

    // Series.
    private val series = HashMap<String, SeriesPage>()

    val player = Player(this, video, streams)

    /** Applies a one-tap profile to the selected network tab without changing the other profile. */
    fun applyPlaybackLabPreset(preset: PlaybackLabPreset, forWifi: Boolean = playbackLab.isWifi) {
        playbackLab.applyPreset(preset, forWifi)
        if (forWifi == playbackLab.isWifi) {
            streams.configure(playbackLab.config)
            player.video.configureTransitionEngine(playbackLab.config.transitionMode)
            player.refreshPrewarmSettings()
        }
    }

    /** Saves a Geek-edited profile; only the profile matching the current network takes effect immediately. */
    fun updatePlaybackLabConfig(config: PlaybackLabConfig, forWifi: Boolean = playbackLab.isWifi) {
        val safe = config.copy(profileId = PlaybackLabPreset.CUSTOM.id).normalized()
        playbackLab.update(safe, forWifi)
        if (forWifi == playbackLab.isWifi) {
            streams.configure(playbackLab.config)
            player.video.configureTransitionEngine(playbackLab.config.transitionMode)
            player.refreshPrewarmSettings()
        }
    }

    /** Activates the correct profile when Android reports a network-type change. */
    fun updateNetworkMode(isWifi: Boolean) {
        if (!playbackLab.setNetworkMode(isWifi)) return
        streams.configure(playbackLab.config)
        player.video.configureTransitionEngine(playbackLab.config.transitionMode)
        player.refreshPrewarmSettings()
    }

    fun playbackLabStats(): PlaybackLabStats = streams.stats()

    private val sessions = sessionFile(dataDir)

    /** Where the viewer was as the last launch left the app. */
    val lastSession: Session = sessions.load() ?: Session()

    /** The episode the last launch left the player on, until the launch's first window reopens it. */
    private var lastPlayer by mutableStateOf(lastSession.player)

    // This delegate must exist before init calls loadHomeCache().
    private val homeCache by lazy {
        JSONFile<List<Card>>(
            homeCacheFile,
            encode = { cards ->
                JSONArray().apply { cards.take(48).forEach { put(it.toJson()) } }.toString()
            },
            decode = { text ->
                val a = JSONArray(text)
                (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Card::fromJson) }
            },
        )
    }

    init {
        streams.configure(playbackLab.config)
        player.video.configureTransitionEngine(playbackLab.config.transitionMode)
        // Last launch's recommendations show at once; fresh ones join them.
        val cached = loadHomeCache()
        if (cached.isNotEmpty()) {
            home.cacheCardCount = cached.size
            home.add(FeedPage(cached, more = true))
            home.stale = true
        }
        home.onPage = { saveHomeCache(home.cards) }

        val s = lastSession
        rankContent = s.rankContent
        rankBoard = s.rankBoard
        if (s.day == todayKey()) newDate = s.newDate
        player.chooseSpeed(s.speed)
        s.quality?.let(player::chooseQuality)
        player.chooseDanmaku(s.danmaku)
    }

    /** Writes what is waiting to be saved, as the app leaves the screen. */
    fun flush(timeoutMs: Long? = null) {
        if (timeoutMs == null) {
            history.flush()
            favorites.flush()
            sessions.flush()
        } else {
            // All files share one FIFO writer, so this barrier includes earlier queued snapshots.
            sessions.flush(timeoutMs)
        }
    }

    // MARK: - The session

    /**
     * The model's part of where the viewer is: the chart and day chosen, the
     * speed and definition, whether comments fly, and the episode the player
     * shows. The router adds the tab and pages before it is saved.
     */
    fun session(): Session {
        val p = player
        val id = p.seriesID
        val showing = if (p.isPresented && id != null) SessionPlayer(id, p.number, p.playing) else null
        return Session(
            rankContent = rankContent,
            rankBoard = rankBoard,
            newDate = newDate,
            day = todayKey(),
            speed = p.speed,
            quality = p.preferredQuality,
            danmaku = p.showDanmaku,
            player = showing ?: lastPlayer, // not reopened yet, it stays for the window to reopen
        )
    }

    fun saveSession(s: Session) = sessions.save(s)

    /**
     * Opens the player where the last launch left it, playing if it played,
     * from where the viewer got to. The launch's first window asks, and only
     * it: a later one finds nothing to reopen. A window opened by a link
     * passes false, to go where the link says instead.
     */
    fun reopenPlayer(open: Boolean = true) {
        val p = lastPlayer ?: return
        lastPlayer = null
        if (!open) return
        val w = history.get(p.seriesID)
        val start = if (w != null && w.episode == p.episode && !w.finished) maxOf(0.0, w.position - 3) else 0.0
        player.play(p.seriesID, p.episode, start, paused = !p.playing)
    }

    /** Search feeds are bounded so one long search session cannot grow the feed map forever. */
    private fun feed(key: String, make: () -> Feed): Feed {
        feeds[key]?.let { return it }
        val created = make()
        feeds[key] = created
        if (feeds.size > 32) {
            val oldestSearch = feeds.keys.firstOrNull { it.startsWith("search:") && it != key }
            val evict = oldestSearch ?: feeds.keys.firstOrNull { it != key }
            if (evict != null) feeds.remove(evict)
        }
        return created
    }

    // MARK: - 排行榜

    /** Contents with charts of series; the actors' chart has none. */
    val chartContents: List<RankContent>
        get() = rankContents.filter { it.id.isNotEmpty() && it.boards.isNotEmpty() && !it.name.contains("演员") }

    /** The content whose charts show: the one chosen, else the one the server chose. */
    val currentRankContent: String
        get() {
            val contents = chartContents
            if (rankContent.isNotEmpty()) return rankContent
            return contents.firstOrNull { it.selected }?.id ?: contents.firstOrNull()?.id ?: ""
        }

    /** The boards of the content showing. */
    val rankBoards: List<RankBoard>
        get() {
            val cur = currentRankContent
            return chartContents.firstOrNull { it.id == cur }?.boards ?: emptyList()
        }

    /** Whether the board shows: the one chosen, else the server's choice. */
    fun boardIsOn(b: RankBoard): Boolean = b.id == rankBoard || (rankBoard.isEmpty() && b.selected)

    val rankFeed: Feed
        get() {
            val content = rankContent
            val board = rankBoard
            return feed("rank:$content:$board") {
                Feed(scope) { cursor ->
                    val r = catalog.shortRank(ShortRankQuery(content = content, board = board, cursor = cursor))
                    FeedPage(cursor = r.cursor, more = r.hasMore).apply {
                        contents = r.contents
                        this.board = r.board
                        cards = r.items.filter { it.seriesId.isNotEmpty() }.map { // the others are actors' rows
                            Card(
                                it.seriesId, it.title, it.coverUrl,
                                sub = it.score.ifEmpty { episodeCount(it.episodeCount) },
                                rank = it.position, episodes = it.episodeCount,
                            )
                        }
                    }
                }.apply {
                    diagnosticName = "排行榜"
                    diagnosticContext = "Catalog.shortRank(ShortRankQuery); content=$content; board=$board"
                    onPage = { p -> if (p.contents.isNotEmpty()) rankContents = p.contents }
                }
            }
        }

    // MARK: - 新剧上线

    val newFeed: Feed
        get() {
            val date = newDate
            return feed("new:$date") {
                Feed(scope) { cursor ->
                    val r = catalog.newReleases(NewReleaseQuery(date = date, cursor = cursor))
                    FeedPage(cursor = r.cursor, more = r.hasMore).apply {
                        dates = r.dates
                        cards = r.items.map {
                            val sub = if (!it.online && it.note.isNotEmpty()) it.note else it.heat
                            Card(it.seriesId, it.title, it.coverUrl, sub, episodes = it.episodeCount)
                        }
                    }
                }.apply {
                    diagnosticName = "新剧上线"
                    diagnosticContext = "Catalog.newReleases(NewReleaseQuery); date=" + if (date.isEmpty()) "默认日期" else date
                    onPage = { p -> if (p.dates.isNotEmpty()) newDates = p.dates }
                }
            }
        }

    /** Whether the day shows: the one chosen, else today. */
    fun dayIsOn(d: String): Boolean = d == newDate || (newDate.isEmpty() && d == todayKey())

    fun chooseDay(d: String) {
        newDate = if (d == todayKey()) "" else d
    }

    // MARK: - 搜索

    fun searchFeed(query: String): Feed {
        val q = query.trim()
        return feed("search:$q") {
            Feed(scope) { cursor -> search(catalog, q, cursor) }.apply {
                order = ::orderSeasons
                diagnosticName = "搜索"
                diagnosticContext = "Catalog.search(SearchOptions); keyword=$q"
            }
        }
    }

    /**
     * Words people complete the prefix to, as they type a search. They are
     * the suggestions' text: a suggestion that leads straight to a series
     * has its ID for a keyword, and not every such ID is a series the app
     * can open, so the text is what gets searched.
     */
    suspend fun suggestions(prefix: String): List<String> {
        val p = prefix.trim()
        if (p.isEmpty()) return emptyList()
        val list = attempt { catalog.suggest(p) }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        return list.map { it.text.trim() }.filter { it.isNotEmpty() && seen.add(it) }
    }

    // MARK: - 热搜

    /** Loads what people search for, unless it is here or on its way. */
    fun loadHot(force: Boolean = false) {
        if (hotLoading || !(force || (hot == null && hotError == null))) return
        scope.launch { reloadHot() }
    }

    /** Loads what people search for again, and returns once it has. */
    suspend fun reloadHot() {
        if (hotLoading) return
        hotLoading = true
        hotError = null
        attempt { catalog.hotSearch() }
            .onSuccess { hot = it }
            .onFailure { if (hot == null) hotError = it }
        hotLoading = false
    }

    // MARK: - The home cache

    /** The first page of recommendations, so the next launch shows them at once. */
    internal val homeCacheFile: File get() = File(cacheDir, "home.json")
    internal fun loadHomeCache(): List<Card> = homeCache.load().orEmpty()

    /** Synchronous flush is reserved for lifecycle/session persistence callers. */
    internal fun writeHomeCache(cards: List<Card>) {
        homeCache.save(cards.take(48))
        homeCache.flush()
    }

    private fun saveHomeCache(cards: List<Card>) {
        homeCache.save(cards.take(48))
    }

    // MARK: - Series

    /** The series' page, loading it unless it is here or on its way. */
    fun seriesPage(id: String): SeriesPage {
        val sp = seriesEntry(id)
        if (sp.series == null && !sp.loading && sp.error == null) loadSeries(sp)
        return sp
    }

    /** The series' page, without loading it. */
    fun seriesEntry(id: String): SeriesPage = series.getOrPut(id) { SeriesPage(id) }

    fun loadSeries(sp: SeriesPage) {
        if (sp.loading) return
        sp.loading = true
        sp.error = null
        val id = sp.id
        scope.launch {
            val s = launchAttempt { catalog.getSeries(id) }
            val e = launchAttempt { catalog.listEpisodes(id, EpisodeOptions()).items }
            val series = s.await()
            val episodes = e.await()
            sp.loading = false
            val seriesError = series.exceptionOrNull()
            val episodesError = episodes.exceptionOrNull()
            when {
                seriesError != null -> sp.error = seriesError
                episodesError != null && !isCode(episodesError, ErrorCode.ANONYMOUS_LIMITED) -> sp.error = episodesError
                else -> {
                    val got = series.getOrThrow()
                    sp.series = got
                    sp.episodes = episodes.getOrDefault(emptyList())
                    if (got.isMultiSeason && sp.seasons == null) loadSeasons(sp)
                }
            }
            player.fillPending(sp) // starts the episode, or says why it can't
        }
    }

    private fun <T> CoroutineScope.launchAttempt(block: suspend () -> T) = async { attempt { block() } }

    /** Lists the seasons of a series in several, and gives the list to the page of each. */
    private fun loadSeasons(sp: SeriesPage) {
        if (sp.seasonsLoading) return
        sp.seasonsLoading = true
        val id = sp.id
        scope.launch {
            val album = attempt { catalog.seasons(id) }.getOrNull()
            sp.seasonsLoading = false
            if (album == null || album.seasons.size < 2) {
                sp.seasons = emptyList() // one season: nothing to choose
                return@launch
            }
            val seasons = numberSeasons(album.seasons)
            for (se in seasons) seriesEntry(se.seriesId).seasons = seasons
            sp.seasons = seasons
        }
    }

    /** Adds or removes a local follow-up subscription for this whole drama. */
    fun toggleFollowUp(sp: SeriesPage): Boolean {
        val existing = followUps.findForSeries(sp.id)
        if (existing != null) {
            followUps.removeBySeriesID(existing.seriesID)
            return false
        }
        val series = sp.series ?: return false
        val knownSeasons = sp.seasons.orEmpty().map { season ->
            FollowUpSeason(
                seriesID = season.seriesId,
                title = season.title,
                number = season.index.takeIf { it > 0 } ?: followUpSeasonNumber(season.title) ?: 1,
                episodeCount = season.episodeCount,
            )
        }.ifEmpty {
            listOf(
                FollowUpSeason(
                    seriesID = sp.id,
                    title = series.title,
                    number = followUpSeasonNumber(series.title) ?: 1,
                    episodeCount = series.episodeCount,
                ),
            )
        }
        return followUps.add(
            FollowUp(
                seriesID = sp.id,
                title = series.title,
                cover = series.coverUrl,
                seasons = knownSeasons,
                // The first scan establishes a baseline, avoiding alerts for seasons already in the catalogue.
                initialized = false,
            ),
        )
    }

    /**
     * Scans a small batch only while the activity is foregrounded. Season lists
     * are cheap first checks; broader title searches and the release calendar
     * run less often to avoid needless anonymous catalogue requests.
     */
    suspend fun scanFollowUps(force: Boolean = false) {
        if (followUpScanRunning || followUps.items.isEmpty()) return
        val startedAt = System.currentTimeMillis()
        if (!force && startedAt - followUpLastScanStartedAt < 2 * 60_000L) return
        followUpLastScanStartedAt = startedAt
        followUpScanRunning = true
        followUps.scanning = true
        val discovered = mutableListOf<FollowUpNotice>()
        try {
            // Oldest checks go first; changing lastCheckedAt rotates through larger lists over time.
            val batch = followUps.items.sortedBy { it.lastCheckedAt }.take(5)
            for (stored in batch) {
                val current = followUps.items.firstOrNull { it.seriesID == stored.seriesID } ?: continue
                val checkedAt = Instant.now()
                val deepSearchDue = current.lastDeepSearchAt == zeroTime ||
                    Duration.between(current.lastDeepSearchAt, checkedAt).toHours() >= 6
                try {
                    val album = attempt { catalog.seasons(current.seriesID) }.getOrNull()
                    val observed = mutableListOf<FollowUpSeason>()
                    if (album != null && album.seasons.isNotEmpty()) {
                        observed += numberSeasons(album.seasons).map { season ->
                            FollowUpSeason(
                                seriesID = season.seriesId,
                                title = season.title,
                                number = season.index.takeIf { it > 0 } ?: followUpSeasonNumber(season.title) ?: 1,
                                episodeCount = season.episodeCount.coerceAtLeast(0),
                            )
                        }
                    } else {
                        val series = attempt { catalog.getSeries(current.seriesID) }.getOrNull()
                        if (series != null) {
                            observed += FollowUpSeason(
                                seriesID = series.id,
                                title = series.title,
                                number = followUpSeasonNumber(series.title) ?: 1,
                                episodeCount = series.episodeCount.coerceAtLeast(0),
                            )
                        }
                    }

                    if (deepSearchDue) {
                        val root = followUpRootTitle(current.title)
                        if (root.isNotBlank()) {
                            val search = attempt {
                                catalog.search(root, SearchOptions(cursor = "", pageSize = 20, tab = "剧集"))
                            }.getOrNull()
                            search?.items.orEmpty().forEach { summary ->
                                val number = followUpSeasonNumber(summary.title) ?: return@forEach
                                if (number > 0 && followUpSameSeriesTitle(current.title, summary.title)) {
                                    observed += FollowUpSeason(
                                        seriesID = summary.id,
                                        title = summary.title,
                                        number = number,
                                        episodeCount = summary.episodeCount.coerceAtLeast(0),
                                    )
                                }
                            }
                        }
                    }

                    if (observed.isEmpty()) {
                        followUps.update(
                            current.copy(
                                lastCheckedAt = checkedAt,
                                lastDeepSearchAt = if (deepSearchDue) checkedAt else current.lastDeepSearchAt,
                            ),
                        )
                        continue
                    }

                    val previous = current.seasons.associateBy { it.seriesID }
                    val merged = current.seasons.associateBy { it.seriesID }.toMutableMap()
                    val mergedObserved = observed
                        .groupBy { it.seriesID }
                        .values
                        .map { entries ->
                            entries.reduce { acc, item ->
                                acc.copy(
                                    title = acc.title.ifBlank { item.title },
                                    number = maxOf(acc.number, item.number),
                                    episodeCount = maxOf(acc.episodeCount, item.episodeCount),
                                )
                            }
                        }
                    for (candidate in mergedObserved) {
                        val old = previous[candidate.seriesID]
                        if (!current.initialized) {
                            // On the first successful pass, record what was already available without alarming.
                            merged[candidate.seriesID] = if (old == null) candidate else candidate.copy(
                                episodeCount = maxOf(old.episodeCount, candidate.episodeCount),
                                title = candidate.title.ifBlank { old.title },
                                number = candidate.number.takeIf { it > 0 } ?: old.number,
                            )
                        } else if (old == null) {
                            if (candidate.number > current.maxSeasonNumber) {
                                val seasonLabel = "第 ${candidate.number} 季"
                                val message = if (candidate.episodeCount > 0) {
                                    "${seasonLabel}已上线，共 ${candidate.episodeCount} 集"
                                } else {
                                    "发现${seasonLabel}，目前还没有可播放集数"
                                }
                                discovered += FollowUpNotice(
                                    key = if (candidate.episodeCount > 0) "online:${candidate.seriesID}" else "season:${candidate.seriesID}:appeared",
                                    rootSeriesID = current.seriesID,
                                    targetSeriesID = candidate.seriesID,
                                    title = candidate.title.ifBlank { current.title },
                                    message = message,
                                    createdAt = checkedAt,
                                )
                            }
                            merged[candidate.seriesID] = candidate
                        } else {
                            if (candidate.episodeCount > old.episodeCount) {
                                val seasonLabel = "第 ${candidate.number} 季"
                                val key: String
                                val message: String
                                if (old.episodeCount <= 0 && candidate.episodeCount > 0) {
                                    key = "online:${candidate.seriesID}"
                                    message = "${seasonLabel}已上线，共 ${candidate.episodeCount} 集"
                                } else {
                                    key = "episodes:${candidate.seriesID}:${candidate.episodeCount}"
                                    message = "${seasonLabel}新增剧集，目前共 ${candidate.episodeCount} 集"
                                }
                                discovered += FollowUpNotice(
                                    key = key,
                                    rootSeriesID = current.seriesID,
                                    targetSeriesID = candidate.seriesID,
                                    title = candidate.title.ifBlank { old.title.ifBlank { current.title } },
                                    message = message,
                                    createdAt = checkedAt,
                                )
                            }
                            merged[candidate.seriesID] = candidate.copy(
                                episodeCount = maxOf(old.episodeCount, candidate.episodeCount),
                                title = candidate.title.ifBlank { old.title },
                                number = candidate.number.takeIf { it > 0 } ?: old.number,
                            )
                        }
                    }
                    followUps.update(
                        current.copy(
                            seasons = merged.values.sortedWith(compareBy<FollowUpSeason> { it.number }.thenBy { it.seriesID }),
                            initialized = true,
                            lastCheckedAt = checkedAt,
                            lastDeepSearchAt = if (deepSearchDue) checkedAt else current.lastDeepSearchAt,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    debugLog { "follow-up scan failed for ${current.seriesID}: ${error.message}" }
                    followUps.update(
                        current.copy(
                            lastCheckedAt = checkedAt,
                            lastDeepSearchAt = if (deepSearchDue) checkedAt else current.lastDeepSearchAt,
                        ),
                    )
                }
            }

            try {
                val releaseScanAge = Duration.between(followUps.lastAnnouncementScanAt, Instant.now()).toMinutes()
                val newSubscriptionNeedsCalendar =
                    followUps.lastAnnouncementScanAt == zeroTime ||
                        (releaseScanAge >= 10 && followUps.items.any {
                            it.addedAt > followUps.lastAnnouncementScanAt
                        })
                discovered += scanFollowUpReleaseCalendar(force = newSubscriptionNeedsCalendar)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                debugLog { "follow-up calendar scan failed: ${error.message}" }
            }
            // Prefer the actionable scheduled-date notice over a generic "season appeared" notice for the same item.
            val announced = discovered.filter { it.key.startsWith("preannounce:") }.map { it.targetSeriesID }.toSet()
            val deliver = discovered.filterNot { it.key.endsWith(":appeared") && it.targetSeriesID in announced }
            followUps.queueNotices(deliver)
        } finally {
            followUps.scanning = false
            followUpScanRunning = false
        }
    }

    private suspend fun scanFollowUpReleaseCalendar(force: Boolean = false): List<FollowUpNotice> {
        val now = Instant.now()
        if (!force && followUps.lastAnnouncementScanAt != zeroTime &&
            Duration.between(followUps.lastAnnouncementScanAt, now).toHours() < 6
        ) return emptyList()

        val today = todayKey()
        val firstPage = attempt { catalog.newReleases(NewReleaseQuery(date = "", cursor = "")) }.getOrNull()
            ?: return emptyList()
        val pages = mutableListOf(firstPage)
        val futureDates = firstPage.dates.filter { it > today }.distinct().sorted().take(7).ifEmpty {
            val start = LocalDate.parse(today, DateTimeFormatter.BASIC_ISO_DATE)
            (1L..7L).map { start.plusDays(it).format(DateTimeFormatter.BASIC_ISO_DATE) }
        }
        for (date in futureDates) {
            val page = attempt { catalog.newReleases(NewReleaseQuery(date = date, cursor = "")) }.getOrNull()
            if (page != null) pages += page
        }

        val found = mutableListOf<FollowUpNotice>()
        val followed = followUps.items
        for (release in pages.flatMap { it.items }.distinctBy { it.seriesId }) {
            for (item in followed) {
                val knownSeason = item.seasons.firstOrNull { it.seriesID == release.seriesId }
                if (knownSeason == null && !followUpSameSeriesTitle(item.title, release.title)) continue
                val number = followUpSeasonNumber(release.title) ?: knownSeason?.number
                if (number == null || (knownSeason == null && number <= item.maxSeasonNumber)) continue
                val label = "第 ${number} 季"
                if (release.online) {
                    // Establish a baseline before announcing calendar entries, and do not
                    // announce a season that is already known to contain playable episodes.
                    if (!item.initialized || knownSeason?.episodeCount?.let { it > 0 } == true) continue
                    found += FollowUpNotice(
                        key = "online:${release.seriesId}",
                        rootSeriesID = item.seriesID,
                        targetSeriesID = release.seriesId,
                        title = release.title.ifBlank { item.title },
                        message = "${label}已上线，可以开始观看",
                        createdAt = now,
                    )
                } else if (release.note.isNotBlank() || release.heat.isNotBlank()) {
                    val detail = listOf(
                        release.note.trim().ifBlank { "官方已发布上线预告" },
                        release.heat.trim().takeIf { it.isNotEmpty() },
                    ).filterNotNull().joinToString(" · ")
                    found += FollowUpNotice(
                        key = "preannounce:${release.seriesId}:${release.note.trim()}",
                        rootSeriesID = item.seriesID,
                        targetSeriesID = release.seriesId,
                        title = release.title.ifBlank { item.title },
                        message = "${label}：${detail}",
                        createdAt = now,
                    )
                }
            }
        }
        followUps.markAnnouncementScanAt(Instant.now())
        return found.distinctBy { it.key }
    }

    /** The episode after episode n: the next of the season, else the first of the next season. */
    fun following(sp: SeriesPage, n: Int): Pair<String, Int>? {
        sp.episode(n + 1)?.let { next -> return if (next.playable) sp.id to next.number else null }
        sp.nextSeason()?.let { ns -> return ns.seriesId to 1 }
        return null
    }

    /** Where to go on from, and what the button says. */
    data class Resume(val seriesID: String, val number: Int, val start: Double, val label: String)

    fun resumePoint(sp: SeriesPage): Resume {
        val w = history.get(sp.id)
        if (w == null || sp.episodes.isEmpty()) return Resume(sp.id, 1, 0.0, "播放第 1 集")
        if (w.finished) {
            if (sp.episode(w.episode + 1) != null) return Resume(sp.id, w.episode + 1, 0.0, "播放第 ${w.episode + 1} 集")
            sp.nextSeason()?.let { ns -> return Resume(ns.seriesId, 1, 0.0, "播放" + seasonLabel(ns)) }
            return Resume(sp.id, 1, 0.0, "从头再看")
        }
        return Resume(sp.id, w.episode, maxOf(0.0, w.position - 3), "继续看第 ${w.episode} 集")
    }

    /** Plays a season from where the viewer left it, else from its first episode. */
    fun playSeason(id: String) {
        val sp = series[id]
        if (sp?.series != null) {
            val r = resumePoint(sp)
            player.play(r.seriesID, r.number, r.start)
            return
        }
        val w = history.get(id)
        if (w != null && !w.finished) {
            player.play(id, w.episode, maxOf(0.0, w.position - 3))
            return
        }
        player.play(id, 1)
    }

    /** Plays the series from where the viewer left it, as its button does. */
    fun resume(sp: SeriesPage) {
        val r = resumePoint(sp)
        player.play(r.seriesID, r.number, r.start)
    }

    companion object {
        /**
         * Reads the recommended channel one server page at a time, so each
         * shows as soon as it comes; the grid asks for the next as it nears
         * its end.
         */
        internal fun discover(catalog: Catalog): suspend (String) -> FeedPage = { cursor ->
            val out = FeedPage(cursor = cursor)
            for (i in 0 until 3) { // past pages that bring nothing
                val p = catalog.discover(DiscoverOptions(cursor = out.cursor))
                out.cards = out.cards + p.items.map(Card::of)
                out.cursor = p.cursor
                out.more = p.hasMore
                if (out.cards.isNotEmpty() || !p.hasMore) break
            }
            out
        }

        internal suspend fun search(catalog: Catalog, q: String, cursor: String): FeedPage {
            val limited = { e: Throwable -> isCode(e, ErrorCode.ANONYMOUS_LIMITED, ErrorCode.END_OF_LIST) }
            // The 剧集 tab lists each season of a series; 综合 shows its first
            // season alone, among clips.
            val first = attempt { catalog.search(q, SearchOptions(cursor = cursor, pageSize = 20, tab = "剧集")) }
            val r: Page<SeriesSummary> = first.getOrElse { e ->
                if (limited(e)) return FeedPage() // nothing found
                attempt { catalog.search(q, SearchOptions(cursor = cursor, pageSize = 20)) }.getOrElse { e2 ->
                    if (limited(e2)) return FeedPage()
                    throw e2
                }
            }
            val out = FeedPage(r.items.map(Card::of), r.cursor, r.hasMore && r.items.isNotEmpty())
            // Search results come without covers: read them from the details.
            val missing = r.items.filter { it.coverUrl.isEmpty() }.map { it.id }
            if (missing.isNotEmpty()) {
                val details = attempt { catalog.getSeriesBatch(missing) }.getOrNull()
                if (details != null) {
                    val byID = HashMap<String, Series>()
                    for (d in details) d.series?.let { byID[it.id] = it }
                    out.cards = out.cards.map { k ->
                        val s = byID[k.id] ?: return@map k
                        if (s.episodeCount > 0) {
                            k.copy(cover = s.coverUrl, sub = episodesLabel(s), episodes = s.episodeCount)
                        } else {
                            k.copy(cover = s.coverUrl)
                        }
                    }
                }
            }
            return out
        }
    }
}
