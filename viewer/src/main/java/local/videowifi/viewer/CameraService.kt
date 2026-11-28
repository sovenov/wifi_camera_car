package local.videowifi.viewer

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.widget.Toast
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class Signal { PAUSED, WIFI, CONNECTING, RETRYING, LIVE, PREVIEW_ERROR }

internal data class CameraState(
    val signal: Signal = Signal.WIFI,
    val detail: String? = null,
    val endpoint: CameraEndpoint? = null,
    val size: VideoSize? = null,
    val previewReady: Boolean = false,
    val recording: Recording = Recording.IDLE,
)

class CameraService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@CameraService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Preferences
    private lateinit var manager: ConnectivityManager
    private lateinit var notifier: NotificationManager
    private lateinit var engine: VideoEngine
    private var foreground = false
    private var watchingNetworks = false
    private val networks = LinkedHashMap<Network, LinkProperties>()
    private var listener: ((CameraState) -> Unit)? = null
    private var previewTarget: Surface? = null
    private var camera: CameraEndpoint? = null
    private var connection: CameraConnection? = null
    @Volatile private var connectionId = 0L
    private var epoch = 0L
    private var state = CameraState()
    private val savingSnapshot = AtomicBoolean(false)
    private val pictures = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())

    private val tracking = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            if (!watchingNetworks) return
            networks[network] = properties
            selectCamera()
        }

        override fun onLost(network: Network) {
            if (!watchingNetworks) return
            networks.remove(network)
            selectCamera()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Preferences(this)
        manager = getSystemService(ConnectivityManager::class.java)
        notifier = getSystemService(NotificationManager::class.java)
        notifier.createNotificationChannel(NotificationChannel(CHANNEL, "Wi-Fi камера", NotificationManager.IMPORTANCE_LOW))
        engine = VideoEngine(contentResolver,
            reportSize = { generation, size -> main.post {
                if (generation == epoch) show(state.copy(signal = Signal.LIVE, detail = null, size = size))
            } },
            reportPreview = { generation, surface, ready -> main.post {
                if (generation == epoch && previewTarget === surface) {
                    show(state.copy(signal = Signal.LIVE, detail = null, previewReady = ready))
                }
            } },
            reportPreviewError = { generation, detail -> main.post {
                if (generation == epoch && previewTarget != null) {
                    show(state.copy(signal = Signal.PREVIEW_ERROR, detail = detail, previewReady = false))
                }
            } },
            reportRecording = { recording, message -> main.post {
                show(state.copy(recording = recording))
                if (message != null && listener != null) message(message)
                if (recording == Recording.IDLE && listener == null && !prefs.keepConnection) settingsChanged()
            } },
        ).also { it.setPreviewFps(prefs.previewFpsLimit) }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            prefs.enabled = false
            settingsChanged()
            return START_NOT_STICKY
        }
        if (!prefs.enabled || (intent == null && !prefs.keepConnection)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!promote()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startWatching()
        return START_STICKY
    }

    internal fun showTo(observer: (CameraState) -> Unit) {
        listener = observer
        observer(state)
        settingsChanged()
    }

    internal fun hideFrom(observer: (CameraState) -> Unit) {
        if (listener !== observer) return
        listener = null
        setPreview(null)
        settingsChanged()
    }

    internal fun setPreview(surface: Surface?) {
        if (previewTarget === surface) return
        previewTarget = surface
        show(state.copy(previewReady = false))
        engine.preview(surface)
    }

    internal fun setPreviewSize(width: Int, height: Int) = engine.previewSize(width, height)

    internal fun isForegroundActive() = foreground

    internal fun releasePreview(surface: Surface, texture: SurfaceTexture) {
        if (previewTarget === surface) setPreview(null)
        engine.releasePreview(surface, texture)
    }

    internal fun snapshotInProgress() = savingSnapshot.get()

    internal fun settingsChanged() {
        engine.setPreviewFps(prefs.previewFpsLimit)
        if (prefs.enabled && (listener != null || prefs.keepConnection || state.recording != Recording.IDLE)) {
            startWatching()
            selectCamera()
        } else {
            stopWatching()
            if (foreground) {
                foreground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            stopSelf()
        }
    }

    internal fun toggleRecording() {
        if (state.recording == Recording.IDLE) {
            if (!state.previewReady) return
            show(state.copy(recording = Recording.WAITING))
        }
        engine.toggleRecording()
    }

    internal fun saveSnapshot(bitmap: Bitmap, mirrorX: Boolean, mirrorY: Boolean) {
        if (!savingSnapshot.compareAndSet(false, true)) {
            bitmap.recycle()
            return
        }
        pictures.execute {
            val saved = runCatching { savePicture(contentResolver, bitmap, mirrorX, mirrorY) }
            bitmap.recycle()
            savingSnapshot.set(false)
            main.post {
                if (saved.isSuccess) message("Снимок сохранён")
                else {
                    Log.w("WifiCamera", "Snapshot", saved.exceptionOrNull())
                    message("Не удалось сохранить снимок")
                }
            }
        }
    }

    private fun startWatching() {
        if (watchingNetworks) return
        watchingNetworks = true
        manager.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            tracking, main,
        )
        selectCamera()
    }

    private fun stopWatching() {
        if (watchingNetworks) {
            watchingNetworks = false
            manager.unregisterNetworkCallback(tracking)
            networks.clear()
        }
        switchCamera(null)
    }

    private fun selectCamera() {
        val request = prefs.camera
        val endpoints = networks.mapNotNull { (network, properties) -> request.onNetwork(network, properties) }
        val target = endpoints.firstOrNull { it == camera } ?: endpoints.firstOrNull()
        switchCamera(target)
    }

    private fun switchCamera(target: CameraEndpoint?) {
        val paused = !prefs.enabled
        if (target == camera) {
            if (target == null) show(CameraState(if (paused) Signal.PAUSED else Signal.WIFI, recording = state.recording))
            return
        }
        val id = ++connectionId
        epoch = id shl 32
        connection?.close()
        connection = null
        camera = target
        engine.begin(epoch)
        if (target == null) {
            show(CameraState(if (paused) Signal.PAUSED else Signal.WIFI, recording = state.recording))
            return
        }
        show(CameraState(Signal.CONNECTING, endpoint = target, recording = state.recording))
        var attempt = 0L
        var run = epoch
        connection = CameraConnection(target,
            onAttempt = { detail ->
                if (connectionId == id) {
                    val current = (id shl 32) or ++attempt
                    run = current
                    main.post {
                        if (connectionId == id) {
                            epoch = current
                            show(CameraState(if (detail == null) Signal.CONNECTING else Signal.RETRYING,
                                detail, target, recording = state.recording))
                        }
                    }
                    engine.begin(current)
                }
            },
            onFrame = { frame -> if (connectionId == id) engine.offer(run, frame) },
        ).also(CameraConnection::start)
    }

    private fun promote(): Boolean {
        if (foreground) return true
        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else startForeground(NOTIFICATION_ID, notification())
            foreground = true
            true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            Log.i("WifiCamera", "The service will restart when the camera window becomes visible")
            false
        }
    }

    private fun show(newState: CameraState) {
        if (newState == state) return
        val notify = state.signal != newState.signal || state.recording != newState.recording
        state = newState
        listener?.invoke(state)
        if (foreground && notify) notifier.notify(NOTIFICATION_ID, notification())
    }

    private fun notification(): Notification {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val show = PendingIntent.getActivity(this, 0, Intent(this, ViewerActivity::class.java), immutable)
        val stop = PendingIntent.getService(this, 1, Intent(this, CameraService::class.java).setAction(STOP), immutable)
        val info = when {
            state.recording == Recording.ACTIVE -> "Идёт запись видео"
            state.signal == Signal.LIVE -> "Камера подключена"
            state.signal == Signal.RETRYING -> "Восстановление соединения"
            else -> "Ожидание камеры"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(info)
            .setContentIntent(show)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build())
            .build()
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        listener = null
        if (watchingNetworks) {
            watchingNetworks = false
            manager.unregisterNetworkCallback(tracking)
        }
        connectionId++
        epoch = Long.MIN_VALUE
        connection?.close()
        engine.close()
        pictures.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "camera_stream"
        const val NOTIFICATION_ID = 17
        const val STOP = "local.videowifi.viewer.STOP_CAMERA"
    }
}
