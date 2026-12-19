package com.kadaliao.kaixinguo

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import androidx.media3.datasource.DefaultHttpDataSource
import com.kadaliao.kaixinguo.covers.CoverStore
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import com.kadaliao.kaixinguo.model.AppModel
import com.kadaliao.kaixinguo.model.SdkCatalog
import com.kadaliao.kaixinguo.model.SdkDiagnostics
import com.kadaliao.kaixinguo.model.debugLogger
import com.kadaliao.kaixinguo.model.debugLogEnabled
import com.kadaliao.kaixinguo.playback.ExoVideo
import com.kadaliao.kaixinguo.playback.PlaybackMediaCache
import com.kadaliao.kaixinguo.playback.StreamRegistry
import com.kadaliao.kaixinguo.ui.Router
import dev.openhongguo.ClientOptions
import dev.openhongguo.OpenhongguoClient
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File

/**
 * KaixinguoApplication holds what lives as long as the app: the model, the
 * video, the covers and where the viewer is. The activity may come and go,
 * as the screen turns or picture in picture starts; they stay.
 */
class KaixinguoApplication : Application() {
    /** The app's model; null when the SDK could not start, as [startError] says. */
    var model: AppModel? = null
        private set
    var startError = ""
        private set
    lateinit var video: ExoVideo
        private set
    lateinit var covers: CoverStore
        private set
    val router = Router()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @OptIn(FlowPreview::class)
    override fun onCreate() {
        super.onCreate()
        val debug = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        DebugCenter.initialize(this)
        SdkDiagnostics.initialize(this)
        debugLogEnabled = { debug || DebugCenter.isAnyEnabled() }
        debugLogger = { line ->
            if (debug) Log.d("kxg", line)
            val isPlayback = line.startsWith("play:") || line.startsWith("player:") ||
                line.startsWith("prefetch:") || line.startsWith("stream:") ||
                line.startsWith("transition ") || line.startsWith("standby ") ||
                line.startsWith("exo:") || line.startsWith("decoder ")
            val category = if (isPlayback) DebugCategory.PLAYBACK else DebugCategory.APP_DATA
            if (DebugCenter.isEnabled(category)) DebugCenter.record(category, line)
        }
        val upstream = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        val mediaCache = PlaybackMediaCache(this)
        // Playback transfer stats belong to the active episode only. Source inspection
        // and body prefetch share the same disk/RAM cache but must not pollute that trace.
        val playbackHttp = mediaCache.wrap(upstream, diagnosticsEnabled = true)
        val prefetchHttp = mediaCache.wrap(upstream, diagnosticsEnabled = false)
        val streams = StreamRegistry(prefetchHttp, mediaCache)
        video = ExoVideo(this, streams, playbackHttp)
        covers = CoverStore(File(cacheDir, "covers"))
        try {
            val client = OpenhongguoClient.create(
                this,
                ClientOptions(retryAttempts = 3, deviceResets = 3, logger = { line ->
                    SdkDiagnostics.record(line)
                    val isPlaybackLine = line.contains("/player/", ignoreCase = true) ||
                        line.contains("video_tab", ignoreCase = true) || line.contains("video_model", ignoreCase = true) ||
                        line.contains("video_detail", ignoreCase = true) || line.startsWith("playback ", ignoreCase = true) ||
                        line.startsWith("active playback profile", ignoreCase = true)
                    val category = if (isPlaybackLine) DebugCategory.PLAYBACK else DebugCategory.APP_DATA
                    if (DebugCenter.isEnabled(category)) DebugCenter.record(category, "SDK: " + line)
                    if (debug) Log.d("sdk", line)
                }),
            )
            val scope = MainScope()
            model = AppModel(SdkCatalog(client), filesDir, cacheDir, scope, video, streams).also { m ->
                m.artwork = covers::jpeg
                // The app opens where the viewer left it: the tab and pages
                // now, the player as the first window opens. Where they are
                // goes to disk as it changes, so the next launch finds it
                // however this one ends.
                router.restore(m.lastSession)
                scope.launch {
                    snapshotFlow { router.saveTo(m.session()) }
                        .distinctUntilChanged()
                        .debounce(300)
                        .collect(m::saveSession)
                }
                observeNetworkMode(m)
            }
        } catch (e: Exception) {
            startError = e.message ?: e.toString()
            Log.e("kxg", "start", e)
        }
    }

    private fun observeNetworkMode(m: AppModel) {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return

        fun updateMode() {
            val network = connectivity.activeNetwork
            val capabilities = network?.let(connectivity::getNetworkCapabilities)
            val wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            m.scope.launch { m.updateNetworkMode(wifi) }
        }

        updateMode()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = updateMode()
            override fun onLost(network: Network) = updateMode()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = updateMode()
        }
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w("kxg", "无法监听当前网络类型；将继续使用移动数据配置", it) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::covers.isInitialized) covers.trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::covers.isInitialized) covers.clearMemory()
    }

    override fun onTerminate() {
        networkCallback?.let { callback ->
            getSystemService(ConnectivityManager::class.java)?.let { manager ->
                runCatching { manager.unregisterNetworkCallback(callback) }
            }
        }
        networkCallback = null
        super.onTerminate()
    }

    /** Saves where the viewer is now, as the app leaves the screen. */
    fun saveSession() {
        val m = model ?: return
        m.saveSession(router.saveTo(m.session()))
    }
}
