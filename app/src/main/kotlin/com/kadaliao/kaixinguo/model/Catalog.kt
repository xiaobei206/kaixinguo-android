package com.kadaliao.kaixinguo.model

import dev.openhongguo.Album
import dev.openhongguo.DanmakuOptions
import dev.openhongguo.DanmakuPage
import dev.openhongguo.DiscoverOptions
import dev.openhongguo.Episode
import dev.openhongguo.EpisodeOptions
import dev.openhongguo.ErrorCode
import dev.openhongguo.HotSearch
import dev.openhongguo.NewReleasePage
import dev.openhongguo.NewReleaseQuery
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.OpenhongguoException
import dev.openhongguo.Page
import dev.openhongguo.PlaybackResult
import dev.openhongguo.SearchOptions
import dev.openhongguo.Series
import dev.openhongguo.SeriesDetail
import dev.openhongguo.SeriesSummary
import dev.openhongguo.ShortRankQuery
import dev.openhongguo.ShortRanking
import dev.openhongguo.Suggestion
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Catalog is what the app asks of the Hongguo SDK. [SdkCatalog] is the
 * real one; the tests have one that needs no network.
 */
interface Catalog {
    suspend fun discover(options: DiscoverOptions): Page<SeriesSummary>
    suspend fun search(query: String, options: SearchOptions): Page<SeriesSummary>
    suspend fun suggest(prefix: String): List<Suggestion>
    suspend fun hotSearch(): HotSearch
    suspend fun newReleases(query: NewReleaseQuery): NewReleasePage
    suspend fun getSeries(seriesId: String): Series
    suspend fun getSeriesBatch(seriesIds: List<String>): List<SeriesDetail>
    suspend fun listEpisodes(seriesId: String, options: EpisodeOptions): Page<Episode>
    suspend fun seasons(seriesId: String): Album
    suspend fun shortRank(query: ShortRankQuery): ShortRanking
    suspend fun resolvePlayback(episodeId: String): PlaybackResult
    suspend fun resetDevice()
    suspend fun listDanmaku(seriesId: String, episodeId: String, options: DanmakuOptions): DanmakuPage
}

/** SdkCatalog is the catalog of the openhongguo client. */
class SdkCatalog(private val client: OpenhongguoClient) : Catalog {
    override suspend fun discover(options: DiscoverOptions) = client.discover(options)
    override suspend fun search(query: String, options: SearchOptions) = client.search(query, options)
    override suspend fun suggest(prefix: String) = client.suggest(prefix)
    override suspend fun hotSearch() = client.hotSearch()
    override suspend fun newReleases(query: NewReleaseQuery) = client.newReleases(query)
    override suspend fun getSeries(seriesId: String) = client.getSeries(seriesId)
    override suspend fun getSeriesBatch(seriesIds: List<String>) = client.getSeriesBatch(seriesIds)
    override suspend fun listEpisodes(seriesId: String, options: EpisodeOptions) = client.listEpisodes(seriesId, options)
    override suspend fun seasons(seriesId: String) = client.seasons(seriesId)
    override suspend fun shortRank(query: ShortRankQuery) = client.shortRank(query)
    override suspend fun resolvePlayback(episodeId: String) = client.resolvePlayback(episodeId)
    override suspend fun resetDevice() = client.resetDevice()
    override suspend fun listDanmaku(seriesId: String, episodeId: String, options: DanmakuOptions) =
        client.listDanmaku(seriesId, episodeId, options)
}

/** Says what went wrong in the viewer's words. */
fun friendly(error: Throwable?): String {
    if (error == null) return ""
    if (error is OpenhongguoException) {
        return when (error.code) {
            ErrorCode.TRANSPORT -> "网络连接不稳定，请稍后重试"
            ErrorCode.RATE_LIMITED -> "请求太频繁，请稍等片刻再试"
            ErrorCode.ANONYMOUS_LIMITED -> "服务器没有返回播放信息，可能是匿名设备限制或接口暂时异常"
            ErrorCode.AUTHENTICATION_REQUIRED -> "这一集需要登录才能观看"
            ErrorCode.CONTENT_UNAVAILABLE, ErrorCode.ALBUM_UNAVAILABLE -> "内容已下架或不存在"
            ErrorCode.CHALLENGE_REQUIRED, ErrorCode.DEVICE_REJECTED -> "服务器暂时拒绝了请求，请稍后再试"
            else -> error.message.orEmpty()
        }
    }
    if (error is AppError) return error.message
    if (error is IOException) return "网络连接不稳定，请稍后重试"
    return error.message ?: error.toString()
}

/** Uses list-specific wording; ANONYMOUS_LIMITED does not prove a playback request failed. */
fun friendlyFeedError(error: Throwable?): String {
    if (isCode(error, ErrorCode.ANONYMOUS_LIMITED)) {
        return "列表接口返回 ANONYMOUS_LIMITED：匿名访问可能受限，或接口暂时异常"
    }
    return friendly(error)
}

/** AppError is a failure the app itself describes. */
class AppError(override val message: String) : Exception(message)

internal fun isCode(error: Throwable?, vararg codes: ErrorCode): Boolean =
    error is OpenhongguoException && error.code in codes

/** Runs `block`, its failure a result rather than a throw; cancellation still throws. */
internal inline fun <T> attempt(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

/** Optional sink for debug-build logs and opt-in release diagnostics. */
var debugLogger: ((String) -> Unit)? = null
var debugLogEnabled: (() -> Boolean)? = null

internal fun debugLog(message: () -> String) {
    if (debugLogEnabled?.invoke() == false) return
    debugLogger?.invoke(message())
}
