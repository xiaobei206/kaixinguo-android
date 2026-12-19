package com.kadaliao.kaixinguo

import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.util.Rational
import android.provider.Settings
import android.widget.Toast
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.kadaliao.kaixinguo.model.AppModel
import com.kadaliao.kaixinguo.model.PlayerState
import com.kadaliao.kaixinguo.cast.PhoneDiagnosticReceiver
import com.kadaliao.kaixinguo.cast.PhoneDiagnosticReport
import com.kadaliao.kaixinguo.cast.PhoneHandoffReceiver
import com.kadaliao.kaixinguo.cast.TvHandoffResultRecord
import com.kadaliao.kaixinguo.cast.RelayDeviceNames
import com.kadaliao.kaixinguo.cast.PhoneHandoffRequest
import com.kadaliao.kaixinguo.cast.PhoneHandoffReply
import com.kadaliao.kaixinguo.playback.PlaybackService
import com.kadaliao.kaixinguo.ui.App
import com.kadaliao.kaixinguo.ui.StartFailed
import com.kadaliao.kaixinguo.ui.Tab
import com.kadaliao.kaixinguo.ui.KaixinguoTheme
import com.kadaliao.kaixinguo.ui.Route
import com.kadaliao.kaixinguo.update.AppUpdater
import com.kadaliao.kaixinguo.update.UpdateDialog
import com.kadaliao.kaixinguo.update.UpdateInfo
import com.kadaliao.kaixinguo.update.UpdateInstallReceiver
import com.kadaliao.kaixinguo.update.UpdateUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * MainActivity is the app's one window. It opens `kaixinguo://` links,
 * goes into picture in picture when the viewer leaves a playing episode,
 * and pauses the episode when they leave it any other way, to play it on
 * when they come back.
 */
class MainActivity : ComponentActivity() {
    companion object {
        // Survives Activity recreation, but resets after process death so restored tasks still auto-check.
        private var automaticUpdateCheckStarted = false
    }

    private val app get() = application as KaixinguoApplication
    private var inPip by mutableStateOf(false)
    private var updateState by mutableStateOf<UpdateUiState?>(null)
    private var updateCheckInProgress = false
    private var updateJob: Job? = null
    private var followUpScanJob: Job? = null
    private var pipWanted = false
    private var controller: ListenableFuture<MediaController>? = null
    private var installStateReceiverRegistered = false
    private var diagnosticReceiver: PhoneDiagnosticReceiver? = null
    private val diagnosticPrefs by lazy { getSharedPreferences("diagnostic_receiver", Context.MODE_PRIVATE) }
    private var handoffReceiver: PhoneHandoffReceiver? = null
    private var incomingHandoffGeneration by mutableStateOf(0L)
    private val activeIncomingHandoffToken = AtomicLong(-1L)
    private var backgroundAbortedHandoffToken: Long? = null
    private var disabledAbortedHandoffToken: Long? = null
    private var handoffStopRecorded = false
    private val handoffPrefs by lazy { getSharedPreferences("phone_handoff_receiver", Context.MODE_PRIVATE) }
    private val installStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AppUpdater.ACTION_INSTALL_STATE_CHANGED) return
            handleInstallStatus(
                sessionId = intent.getIntExtra(UpdateInstallReceiver.EXTRA_SESSION_ID, -1),
                status = intent.getIntExtra(AppUpdater.EXTRA_INSTALL_STATUS, PackageInstaller.STATUS_FAILURE),
                message = intent.getStringExtra(AppUpdater.EXTRA_INSTALL_MESSAGE).orEmpty(),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val model = app.model
        setContent {
            KaixinguoTheme {
                Box(Modifier.fillMaxSize()) {
                    if (model == null) StartFailed(app.startError)
                    else App(model, app.router, app.covers, app.video, inPip)
                    updateState?.let { state ->
                        UpdateDialog(
                            state = state,
                            onUpdate = ::beginUpdate,
                            onCancel = ::cancelUpdate,
                            onRetry = ::beginUpdate,
                            onContinueInstall = ::continueInstallConfirmation,
                            onOpenSystemInstaller = ::openSystemInstallerFallback,
                            onOpenBrowserDownload = ::openBrowserDownload,
                        )
                    }
                }
            }
        }
        if (model == null) return
        registerInstallStateReceiver()
        // The launch's first window reopens the player where the viewer
        // left it, unless a link says where to go.
        val link = if (savedInstanceState == null) intent?.data?.takeIf { it.scheme == "kaixinguo" } else null
        model.reopenPlayer(open = link == null)
        link?.let { open(it, model) }
        // Picture in picture follows the episode: on while it plays.
        if (!automaticUpdateCheckStarted) {
            automaticUpdateCheckStarted = true
            checkForUpdate(showFeedback = false)
        }
        lifecycleScope.launch {
            snapshotFlow {
                val p = model.player
                val wanted = p.isPresented && !p.paused && (p.state == PlayerState.Playing || p.state == PlayerState.Buffering)
                wanted to app.video.aspect
            }.collect { (wanted, _) ->
                pipWanted = wanted
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setPip(wanted)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startDiagnosticReceiverIfEnabled()
        startHandoffReceiverIfEnabled()
        val followUpModel = app.model
        if (followUpModel != null && followUpScanJob?.isActive != true) {
            followUpScanJob = lifecycleScope.launch {
                // Re-check promptly when the viewer adds or removes a subscription.
                // The observer and periodic loop are both children of the Activity lifecycle.
                launch {
                    var previous = followUpModel.followUps.items.map { it.seriesID to it.addedAt }
                    snapshotFlow { followUpModel.followUps.items.map { it.seriesID to it.addedAt } }
                        .collect { current ->
                            if (current != previous) {
                                val addedSubscriptions = (current.toSet() - previous.toSet()).isNotEmpty()
                                previous = current
                                if (addedSubscriptions) {
                                    // If the launch scan is already running, wait for it and then include this new subscription.
                                    while (followUpModel.followUps.scanning) delay(250L)
                                    followUpModel.scanFollowUps(force = true)
                                }
                            }
                        }
                }
                followUpModel.scanFollowUps()
                while (isActive) {
                    delay(15 * 60 * 1000L)
                    followUpModel.scanFollowUps()
                }
            }
        }
        val awaiting = updateState as? UpdateUiState.AwaitingPermission
        if (awaiting != null && AppUpdater.canInstallPackages(this)) {
            startDownloadAndInstall(awaiting.info)
        }
        val sessionId = when (val state = updateState) {
            is UpdateUiState.Installing -> state.sessionId
            is UpdateUiState.AwaitingConfirmation -> state.sessionId
            else -> null
        }
        if (sessionId != null) {
            AppUpdater.readInstallStatus(this, sessionId)?.let {
                handleInstallStatus(sessionId, it.status, it.message)
            }
        }
    }

    override fun onDestroy() {
        if (!handoffStopRecorded) backgroundAbortedHandoffToken = incomingHandoffGeneration
        incomingHandoffGeneration++
        stopDiagnosticReceiver()
        stopHandoffReceiver()
        if (installStateReceiverRegistered) {
            unregisterReceiver(installStateReceiver)
            installStateReceiverRegistered = false
        }
        super.onDestroy()
    }

    fun isDiagnosticReceiverEnabled(): Boolean =
        diagnosticPrefs.getBoolean("enabled", false)

    fun setDiagnosticReceiverEnabled(enabled: Boolean) {
        diagnosticPrefs.edit().putBoolean("enabled", enabled).apply()
        if (enabled) startDiagnosticReceiverIfEnabled() else stopDiagnosticReceiver()
        Toast.makeText(
            this,
            if (enabled) "已开启局域网诊断接收（仅在开心果前台时有效）" else "已关闭诊断接收",
            Toast.LENGTH_LONG,
        ).show()
    }

    fun diagnosticInboxReports(): List<PhoneDiagnosticReport> =
        PhoneDiagnosticReceiver.readInbox(this)

    fun isHandoffReceiverEnabled(): Boolean =
        handoffPrefs.getBoolean("enabled", false)

    fun setHandoffReceiverEnabled(enabled: Boolean) {
        handoffPrefs.edit().putBoolean("enabled", enabled).apply()
        if (enabled) {
            startHandoffReceiverIfEnabled()
        } else {
            val currentGen = incomingHandoffGeneration
            val interruptedInbound = activeIncomingHandoffToken.compareAndSet(currentGen, -1L)
            disabledAbortedHandoffToken = currentGen
            incomingHandoffGeneration++
            val label = handoffReceiver?.displayName ?: RelayDeviceNames.currentPhoneModel()
            stopHandoffReceiver("$label 已关闭接力播放接收")
            if (interruptedInbound) {
                app.model?.player?.leave()
                app.saveSession()
            }
        }
        Toast.makeText(
            this,
            if (enabled) "已开启接力播放接收（开心果前台运行时可被发现）" else "已关闭接力播放接收",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun startHandoffReceiverIfEnabled() {
        if (!isHandoffReceiverEnabled() || handoffReceiver != null || isFinishing || isDestroyed) return
        val receiver = PhoneHandoffReceiver(this)
        handoffReceiver = receiver
        receiver.start(
            onPlay = { request, reply ->
                handleIncomingHandoff(receiver, request, reply)
            },
            onFailure = { message ->
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            },
        )
    }

    private fun handleIncomingHandoff(
        receiver: PhoneHandoffReceiver,
        request: PhoneHandoffRequest,
        reply: (PhoneHandoffReply) -> Unit,
    ) {
        val selfName = receiver.displayName
        runOnUiThread {
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                handoffReceiver !== receiver || !isHandoffReceiverEnabled()
            ) {
                reply(PhoneHandoffReply(request.transferId, false, "$selfName 未开启前台接力接收，接力已中止", state = "cancelled"))
                return@runOnUiThread
            }
            val model = app.model
            if (model == null) {
                reply(PhoneHandoffReply(request.transferId, false, "开心果尚未准备好，无法接力播放", state = "failed"))
                return@runOnUiThread
            }

            val payload = request.payload
            DebugCenter.record(DebugCategory.HANDOFF, "inbound_start transfer_fp=" + DebugCenter.shortFingerprint(request.transferId) + " series=" + payload.seriesId + " ep=" + payload.episode + " pos_ms=" + payload.positionMs)
            val handoffToken = ++incomingHandoffGeneration
            model.player.play(payload.seriesId, payload.episode, payload.positionMs / 1000.0)
            activeIncomingHandoffToken.set(handoffToken)
            model.player.dismissSearchOverlay()
            app.saveSession()

            model.scope.launch {
                var replied = false
                fun sendOnce(value: PhoneHandoffReply) {
                    if (replied) return
                    replied = true
                    runCatching { reply(value) }
                }
                try {
                    val observed = withTimeoutOrNull(34_000L) {
                        snapshotFlow {
                            Triple(
                                model.player.state,
                                model.player.isPresented,
                                incomingHandoffGeneration == handoffToken &&
                                    model.player.seriesID == payload.seriesId &&
                                    model.player.number == payload.episode,
                            )
                        }.first { (playerState, presented, sameTask) ->
                            !sameTask || !presented || playerState == PlayerState.Idle ||
                                playerState == PlayerState.Playing || playerState is PlayerState.Failed
                        }
                    }
                    val state = observed?.first
                    val sameTarget = incomingHandoffGeneration == handoffToken &&
                        model.player.seriesID == payload.seriesId &&
                        model.player.number == payload.episode
                    val current = sameTarget && model.player.isPresented
                    val resolvedTitle = model.player.page?.series?.title?.takeIf { it.isNotBlank() }
                        ?: payload.seriesTitle.ifBlank { model.history.get(payload.seriesId)?.title.orEmpty() }
                    val titlePart = resolvedTitle.takeIf { it.isNotBlank() }?.let { "《$it》" }.orEmpty()
                    val posPart = if (payload.positionMs > 0L) {
                        " (${RelayDeviceNames.formatPositionMs(payload.positionMs)})"
                    } else ""

                    val result = when {
                        !sameTarget -> {
                            val msg = when (handoffToken) {
                                disabledAbortedHandoffToken -> "$selfName 已关闭接力播放接收"
                                backgroundAbortedHandoffToken -> "$selfName 已退到后台，接力已中止"
                                else -> "$selfName 的播放任务已被其他操作替代"
                            }
                            PhoneHandoffReply(request.transferId, false, msg, state = "cancelled")
                        }
                        !current || state == PlayerState.Idle -> {
                            PhoneHandoffReply(request.transferId, false, "$selfName 已取消当前播放任务", state = "cancelled")
                        }
                        state == PlayerState.Playing -> PhoneHandoffReply(
                            transferId = request.transferId,
                            accepted = true,
                            message = "$selfName 已开始播放${titlePart}第 ${payload.episode} 集$posPart",
                            state = "playing",
                            seriesId = payload.seriesId,
                            seriesTitle = resolvedTitle,
                            episode = payload.episode,
                            positionMs = payload.positionMs,
                        )
                        state is PlayerState.Failed -> {
                            model.player.leave()
                            PhoneHandoffReply(request.transferId, false, state.message, state = "failed")
                        }
                        else -> {
                            model.player.leave()
                            PhoneHandoffReply(request.transferId, false, "$selfName 加载视频超时", state = "timeout")
                        }
                    }

                    TvHandoffResultRecord.save(
                        context = applicationContext,
                        deviceName = payload.senderName.ifBlank { request.remoteHost.ifBlank { "接力设备" } },
                        payload = payload.copy(seriesTitle = resolvedTitle),
                        success = result.accepted,
                        outcomeUnknown = false,
                        message = result.message,
                        deviceType = payload.senderDeviceType.ifBlank { "tv" },
                        direction = "inbound",
                        seriesTitle = resolvedTitle,
                    )
                    DebugCenter.record(DebugCategory.HANDOFF, "inbound_done transfer_fp=" + DebugCenter.shortFingerprint(request.transferId) + " accepted=" + result.accepted + " state=" + result.state + " msg=" + result.message)
                    sendOnce(result)
                    val senderPrefix = payload.senderName.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
                    Toast.makeText(
                        applicationContext,
                        if (result.accepted) "已接收${senderPrefix}接力：${titlePart}第 ${payload.episode} 集$posPart"
                        else "接力失败：${result.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                } catch (cancelled: CancellationException) {
                    sendOnce(PhoneHandoffReply(request.transferId, false, "$selfName 接力等待已取消", state = "cancelled"))
                    throw cancelled
                } catch (error: Exception) {
                    sendOnce(
                        PhoneHandoffReply(
                            request.transferId, false, error.message ?: "$selfName 确认播放结果时发生错误", state = "failed",
                        ),
                    )
                } finally {
                    if (!replied) {
                        sendOnce(PhoneHandoffReply(request.transferId, false, "$selfName 页面已关闭，接力已中止", state = "cancelled"))
                    }
                    activeIncomingHandoffToken.compareAndSet(handoffToken, -1L)
                }
            }
        }
    }

    private fun stopHandoffReceiver(cancelReason: String? = null) {
        val current = handoffReceiver
        handoffReceiver = null
        if (current != null) {
            if (cancelReason != null) current.stop(cancelReason) else current.stop()
        }
    }

    private fun startDiagnosticReceiverIfEnabled() {
        if (!isDiagnosticReceiverEnabled() || diagnosticReceiver != null || isFinishing) return
        val receiver = PhoneDiagnosticReceiver(this)
        diagnosticReceiver = receiver
        receiver.start { report ->
            runOnUiThread {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("hongguoTV 播放诊断", report.report))
                Toast.makeText(this, "收到 ${report.sourceName} 诊断信息，已复制到剪贴板", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopDiagnosticReceiver() {
        diagnosticReceiver?.stop()
        diagnosticReceiver = null
    }

    private fun registerInstallStateReceiver() {
        if (installStateReceiverRegistered) return
        ContextCompat.registerReceiver(
            this,
            installStateReceiver,
            IntentFilter(AppUpdater.ACTION_INSTALL_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        installStateReceiverRegistered = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val model = app.model ?: return
        intent.data?.let { open(it, model) }
    }

    override fun onStart() {
        handoffStopRecorded = false
        super.onStart()
        startDiagnosticReceiverIfEnabled()
        startHandoffReceiverIfEnabled()
        // Connecting to the session starts its service, which keeps the
        // episode playing with the screen off.
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controller = MediaController.Builder(this, token).buildAsync()
        // Coming back plays on the episode that played as the viewer left.
        app.model?.player?.returnToApp()
    }

    override fun onStop() {
        val currentGen = incomingHandoffGeneration
        val interruptedIncomingHandoff = activeIncomingHandoffToken.compareAndSet(currentGen, -1L)
        backgroundAbortedHandoffToken = currentGen
        handoffStopRecorded = true
        incomingHandoffGeneration++
        followUpScanJob?.cancel()
        followUpScanJob = null
        stopDiagnosticReceiver()
        stopHandoffReceiver()
        super.onStop()
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
        val model = app.model ?: return
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        if (interruptedIncomingHandoff && !isInPictureInPictureMode) {
            // Cancel Resolving/Buffering inbound handoff completely so screen-off never starts audio later.
            model.player.leave()
        } else if (!isInPictureInPictureMode && interactive) {
            model.player.leaveApp()
        }
        app.saveSession()
        model.flush(timeoutMs = 250L) // bound lifecycle wait to avoid blocking the UI
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Before Android 12 the app starts picture in picture itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && pipWanted && canPip()) {
            runCatching { enterPictureInPictureMode(pipParams(true)) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        val player = app.model?.player ?: return
        player.inPictureInPicture = isInPictureInPictureMode
        // Closing the window stops the episode; the app, back, shows what the viewer was browsing.
        if (!isInPictureInPictureMode && lifecycle.currentState == Lifecycle.State.CREATED) player.leave()
    }

    /**
     * Called from the playback overflow menu. Cold-start checks stay quiet;
     * this explicit check reports the result so the viewer knows it worked.
     */
    fun checkForUpdatesManually() {
        if (updateCheckInProgress) {
            Toast.makeText(this, "正在检查更新，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        if (updateState != null) {
            Toast.makeText(this, "更新窗口已经打开", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
        checkForUpdate(showFeedback = true)
    }

    private fun checkForUpdate(showFeedback: Boolean) {
        if (updateCheckInProgress) return
        updateCheckInProgress = true
        lifecycleScope.launch {
            try {
                val info = AppUpdater.check(this@MainActivity)
                if (info != null) {
                    Log.i("KaixinguoUpdater", "Update available: ${info.versionName} (${info.versionCode})")
                    updateState = UpdateUiState.Available(info)
                } else if (showFeedback) {
                    Log.i("KaixinguoUpdater", "Manual update check: already latest")
                    Toast.makeText(this@MainActivity, "当前已经是最新版本", Toast.LENGTH_LONG).show()
                } else {
                    Log.i("KaixinguoUpdater", "Automatic update check completed; no newer release found")
                }
            } catch (e: CancellationException) {
                if (!showFeedback) automaticUpdateCheckStarted = false
                throw e
            } catch (e: Exception) {
                Log.w("KaixinguoUpdater", "Update check failed (manual=$showFeedback)", e)
                if (showFeedback) {
                    val message = e.message?.take(100).orEmpty()
                    Toast.makeText(
                        this@MainActivity,
                        if (message.isBlank()) "检查更新失败，请检查网络" else "检查更新失败：$message",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                updateCheckInProgress = false
            }
        }
    }

    private fun handleInstallStatus(sessionId: Int, status: Int, message: String) {
        if (sessionId < 0) return
        val current = updateState ?: return
        val info = when (current) {
            is UpdateUiState.Installing -> {
                if (current.sessionId != null && current.sessionId != sessionId) return
                current.info
            }
            is UpdateUiState.AwaitingConfirmation -> {
                if (current.sessionId != sessionId) return
                current.info
            }
            is UpdateUiState.Failed -> {
                if (current.sessionId != null && current.sessionId != sessionId) return
                current.info
            }
            else -> return
        }

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                updateState = UpdateUiState.AwaitingConfirmation(info, sessionId)
                Log.i("KaixinguoUpdater", "Waiting for system install confirmation; sessionId=$sessionId")
            }
            PackageInstaller.STATUS_SUCCESS -> {
                updateState = null
                Log.i("KaixinguoUpdater", "Package update completed; sessionId=$sessionId")
            }
            else -> {
                val detail = AppUpdater.installFailureMessage(status, message)
                updateState = UpdateUiState.Failed(info, detail, sessionId)
                Log.w("KaixinguoUpdater", "Package update failed; sessionId=$sessionId detail=$detail")
            }
        }
    }

    private fun continueInstallConfirmation(sessionId: Int) {
        val state = updateState as? UpdateUiState.AwaitingConfirmation ?: return
        if (state.sessionId != sessionId) return

        val confirmation = AppUpdater.loadInstallConfirmation(this, sessionId)
        if (confirmation == null) {
            updateState = UpdateUiState.Failed(
                state.info,
                "系统安装确认信息已失效，请重新提交安装",
                sessionId,
            )
            return
        }

        Log.i(
            "KaixinguoUpdater",
            "User tapped Continue install; launching stored PackageInstaller confirmation " +
                "from foreground Activity, sessionId=$sessionId",
        )
        runCatching { startActivity(confirmation) }
            .onSuccess {
                updateState = state.copy(launchError = null)
                Log.i("KaixinguoUpdater", "Foreground confirmation launch requested; sessionId=$sessionId")
            }
            .onFailure { error ->
                Log.e("KaixinguoUpdater", "Foreground confirmation launch failed; sessionId=$sessionId", error)
                updateState = state.copy(
                    launchError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}",
                )
            }
    }

    private fun abandonInstallSessionForFallback() {
        val sessionId = when (val current = updateState) {
            is UpdateUiState.AwaitingConfirmation -> current.sessionId
            is UpdateUiState.Installing -> current.sessionId
            else -> null
        }
        sessionId?.let { AppUpdater.abandonInstallSession(this, it) }
    }

    /**
     * Opens the verified cached APK with Android's regular package installer.
     * This is a separate OEM-compatible path for devices that abort PackageInstaller sessions.
     */
    private fun openSystemInstallerFallback(info: UpdateInfo) {
        if (updateJob?.isActive == true) return
        abandonInstallSessionForFallback()
        updateJob = lifecycleScope.launch {
            val thisJob = coroutineContext[Job]
            try {
                val apk = withContext(Dispatchers.IO) {
                    val cached = AppUpdater.findVerifiedCachedApk(this@MainActivity, info)
                    if (cached != null) {
                        cached
                    } else {
                        withContext(Dispatchers.Main) {
                            updateState = UpdateUiState.Downloading(info, 0)
                        }
                        AppUpdater.download(this@MainActivity, info) { progress ->
                            runOnUiThread {
                                if (updateState is UpdateUiState.Downloading) {
                                    updateState = UpdateUiState.Downloading(info, progress)
                                }
                            }
                        }
                    }
                }
                val uri = FileProvider.getUriForFile(
                    this@MainActivity,
                    "$packageName.updateprovider",
                    apk,
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Log.i(
                    "KaixinguoUpdater",
                    "Opening verified APK with regular system installer; " +
                        "manufacturer=${Build.MANUFACTURER}, model=${Build.MODEL}, " +
                        "version=${info.versionName}, apk=${apk.name}, bytes=${apk.length()}",
                )
                startActivity(intent)
                updateState = null
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                Log.e("KaixinguoUpdater", "Could not open verified APK with regular system installer", error)
                updateState = UpdateUiState.Failed(
                    info,
                    "无法打开系统安装器：${error.javaClass.simpleName}: ${error.message.orEmpty()}",
                )
            } finally {
                if (updateJob === thisJob) updateJob = null
            }
        }
    }

    /** Opens the official versioned APK link externally, bypassing this app's installer session flow. */
    private fun openBrowserDownload(info: UpdateInfo) {
        if (updateJob?.isActive == true) return
        abandonInstallSessionForFallback()
        val url = AppUpdater.browserDownloadUrl(info)
        try {
            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            startActivity(Intent.createChooser(browserIntent, "使用浏览器下载开心果更新"))
            updateState = null
            Log.i(
                "KaixinguoUpdater",
                "Opened browser download: version=${info.versionName}, url=$url",
            )
        } catch (error: Exception) {
            Log.e("KaixinguoUpdater", "Could not open browser download", error)
            updateState = UpdateUiState.Failed(
                info,
                "无法打开浏览器下载：${error.javaClass.simpleName}: ${error.message.orEmpty()}",
            )
        }
    }

    private fun beginUpdate(info: UpdateInfo) {
        (updateState as? UpdateUiState.AwaitingConfirmation)?.let { previous ->
            AppUpdater.abandonInstallSession(this, previous.sessionId)
        }
        if (!AppUpdater.canInstallPackages(this)) {
            updateState = UpdateUiState.AwaitingPermission(info)
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName"),
            )
            runCatching { startActivity(settingsIntent) }.onFailure {
                updateState = UpdateUiState.Failed(info, "无法打开安装授权设置")
            }
            return
        }
        startDownloadAndInstall(info)
    }

    private fun startDownloadAndInstall(info: UpdateInfo) {
        if (updateJob?.isActive == true) return
        updateState = UpdateUiState.Downloading(info, 0)
        updateJob = lifecycleScope.launch {
            val thisJob = checkNotNull(coroutineContext[Job])
            var sessionId: Int? = null
            try {
                // Reuse the APK after a prior install failure when its published digest still matches.
                val cached = AppUpdater.findVerifiedCachedApk(this@MainActivity, info)
                val apk = cached ?: AppUpdater.download(this@MainActivity, info) { progress ->
                    runOnUiThread {
                        if (updateState is UpdateUiState.Downloading) {
                            updateState = UpdateUiState.Downloading(info, progress)
                        }
                    }
                }
                updateState = UpdateUiState.Installing(info)
                // Copying a full APK into PackageInstaller can be slow; keep disk I/O off the UI thread.
                currentCoroutineContext().ensureActive()
                // Session creation is a blocking system operation. If the user closes the dialog
                // during it, still capture the returned ID so that we can abandon that session.
                val committedSessionId = withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        AppUpdater.install(this@MainActivity, apk)
                    }.also { sessionId = it }
                }
                if (thisJob.isCancelled) {
                    AppUpdater.abandonInstallSession(this@MainActivity, committedSessionId)
                    updateState = null
                    throw CancellationException("Update cancelled by user")
                }
                val current = updateState
                if (current is UpdateUiState.Installing && current.sessionId == null) {
                    updateState = current.copy(sessionId = committedSessionId)
                }
                // The system can report a status before install() returns; reconcile that race.
                AppUpdater.readInstallStatus(this@MainActivity, committedSessionId)?.let {
                    handleInstallStatus(committedSessionId, it.status, it.message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("KaixinguoUpdater", "Download or install submission failed", e)
                updateState = UpdateUiState.Failed(info, e.message ?: "未知错误", sessionId)
            } finally {
                // withContext(NonCancellable) may finish session creation after the parent job
                // is cancelled; abandon the returned session here even if cancellation prevents
                // the normal post-install branch from running.
                if (thisJob.isCancelled) {
                    sessionId?.let { AppUpdater.abandonInstallSession(this@MainActivity, it) }
                }
                if (updateJob === thisJob) updateJob = null
            }
        }
    }

    private fun cancelUpdate() {
        when (val current = updateState) {
            is UpdateUiState.AwaitingConfirmation -> AppUpdater.abandonInstallSession(this, current.sessionId)
            is UpdateUiState.Installing -> current.sessionId?.let { AppUpdater.abandonInstallSession(this, it) }
            else -> Unit
        }
        updateJob?.cancel()
        updateJob = null
        updateState = null
    }

    private fun canPip() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun setPip(wanted: Boolean) {
        if (!canPip()) return
        runCatching { setPictureInPictureParams(pipParams(wanted)) }
    }

    private fun pipParams(autoEnter: Boolean): PictureInPictureParams {
        // The system takes ratios between 1:2.39 and 2.39:1.
        val ratio = app.video.aspect.coerceIn(1 / 2.39f + 0.001f, 2.39f - 0.001f)
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 10000).toInt(), 10000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setAutoEnterEnabled(autoEnter).setSeamlessResizeEnabled(false)
        }
        return b.build()
    }

    /**
     * Opens a link: kaixinguo://series/<id>, kaixinguo://play/<id>?episode=<n>,
     * kaixinguo://search?q=<words>, or a tab, as kaixinguo://rank.
     */
    private fun open(uri: Uri, model: AppModel) {
        if (uri.scheme != "kaixinguo") return
        val router = app.router
        val id = uri.pathSegments.firstOrNull()
        if (uri.host == "play") {
            if (id == null) return
            val episodeParameter = uri.getQueryParameter("episode")
            if (episodeParameter == null) {
                model.playSeason(id)
            } else {
                val n = episodeParameter.toIntOrNull()?.takeIf { it >= 1 } ?: return
                model.player.play(id, n)
            }
            return
        }
        // The other links show a page, which the player would cover.
        if (model.player.isPresented) model.player.leave()
        when (uri.host) {
            "series" -> if (id != null) router.open(Route.Series(id))
            "discover" -> router.select(Tab.DISCOVER)
            "rank" -> router.select(Tab.RANK)
            "new" -> router.select(Tab.NEW)
            "mine" -> router.select(Tab.MINE)
            "search" -> {
                router.select(Tab.SEARCH)
                uri.getQueryParameter("q")?.let { router.search(it) }
            }
        }
    }
}
