package id.nookwatch.camera.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import id.nookwatch.camera.R
import id.nookwatch.camera.core.CameraController
import id.nookwatch.camera.core.CameraController.Effect
import id.nookwatch.camera.core.CameraController.Event
import id.nookwatch.camera.core.CameraSession
import id.nookwatch.camera.core.DeviceView
import id.nookwatch.camera.core.IcePlan
import id.nookwatch.camera.core.IceServerSpec
import id.nookwatch.camera.core.Messages
import id.nookwatch.camera.core.Pairing
import id.nookwatch.camera.core.Profile
import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.Redact
import id.nookwatch.camera.core.ServerMessage
import id.nookwatch.camera.core.ThermalGuard
import id.nookwatch.camera.core.ThermalLevel
import id.nookwatch.camera.host.AndroidStaticAssets
import id.nookwatch.camera.host.CameraBridge
import id.nookwatch.camera.host.LanAddress
import id.nookwatch.camera.host.LocalHttpServer
import id.nookwatch.camera.host.LocalHub
import id.nookwatch.camera.host.LocalSqliteStore
import id.nookwatch.camera.net.ApiClient
import id.nookwatch.camera.net.SignalingClient
import id.nookwatch.camera.net.describe
import id.nookwatch.camera.rtc.RtcEngine
import id.nookwatch.camera.store.SecureStore
import id.nookwatch.camera.ui.LocaleHelper
import id.nookwatch.camera.ui.MainActivity
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** What the screen and the notification show. */
data class UnitState(
    val roomName: String = "",
    val signaling: SignalingClient.Status = SignalingClient.Status.OFFLINE,
    val controller: CameraController.State = CameraController.State(),
    val path: String? = null,
    val batteryPct: Int? = null,
    val charging: Boolean = false,
    val tempC: Double? = null,
    val localHost: Boolean = false,
    val localUrl: String? = null,
    val cameraFacing: String = Protocol.FACING_BACK,
    val canSwitchCamera: Boolean = false,
) {
    val tokenDead: Boolean
        get() = !localHost && (signaling == SignalingClient.Status.UNAUTHORIZED || signaling == SignalingClient.Status.REVOKED)
}

/**
 * Foreground service of the camera unit. Runs [CameraController] on one thread
 * and turns its effects into WebRTC work. Camera and microphone open only while
 * a viewer watches.
 *
 * Supports two modes:
 * - Standalone local host ([CameraSession.localHost] = true): runs an embedded
 *   HTTP + WebSocket server on Wi-Fi serving the bundled viewer PWA.
 * - Remote server ([CameraSession.localHost] = false): keeps a light outbound
 *   WSS link to the configured Nookwatch server.
 */
class CameraService : Service() {

    inner class LocalBinder : Binder() {
        val service: CameraService get() = this@CameraService
    }

    fun interface Listener {
        fun onState(state: UnitState)
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var core: ScheduledExecutorService
    private lateinit var store: SecureStore
    private lateinit var session: CameraSession
    private var api: ApiClient? = null
    private var signaling: SignalingClient? = null
    private var localDb: LocalSqliteStore? = null
    private var localHub: LocalHub? = null
    private var localServer: LocalHttpServer? = null
    private var localBindIp: String? = null
    private lateinit var rtc: RtcEngine
    private val controller = CameraController()
    private val thermal = ThermalGuard()
    private var serverIce: List<IceServerSpec> = emptyList()
    private var pathPoll: ScheduledFuture<*>? = null
    private val listeners = mutableSetOf<Listener>()
    private val paths = HashMap<String, String>()

    @Volatile
    var state: UnitState = UnitState()
        private set

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    private fun localized(): Context = LocaleHelper.wrap(this)

    fun refreshLocale() {
        main.post {
            createChannel()
            updateNotification(state)
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = SecureStore(this)
        val s = store.session()
        if (s == null) {
            stopSelf()
            return
        }
        session = s
        core = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nw-core") }
        thermal.reconfigure(store.thermal())
        rtc = RtcEngine(this, core, rtcSink)
        state = UnitState(roomName = s.roomName, localHost = s.localHost, cameraFacing = rtc.facing, canSwitchCamera = rtc.canSwitchCamera)
        createChannel()
        goForeground()
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        if (s.localHost) {
            startLocalHost(s)
        } else {
            api = ApiClient(s.server, s.token)
            val sig = SignalingClient(ApiClient.defaultHttp(), s.server, s.token, core, signalingListener)
            signaling = sig
            core.execute {
                dispatch(Event.Connecting)
                sig.connect()
            }
        }
    }

    private fun startLocalHost(s: CameraSession) {
        val db = LocalSqliteStore(this)
        val hub = LocalHub(
            roomId = s.roomId,
            roomName = s.roomName,
            cameraId = s.deviceId,
            cameraName = s.deviceName,
            cameraCreatedAt = LocalHub.iso(System.currentTimeMillis()),
            persistence = db,
            bridge = object : CameraBridge {
                override fun onCameraMessage(message: ServerMessage) {
                    core.execute { handleCameraMessage(message) }
                }

                override fun onDevicesChanged() {
                    core.execute { publish() }
                }
            },
        )
        localDb = db
        localHub = hub
        core.execute { bindAndStartLocalServerLocked(hub) }
    }

    /**
     * Binds the embedded LAN server explicitly to the active Wi-Fi IPv4 interface
     * rather than 0.0.0.0. Fails closed if no private Wi-Fi IPv4 address is active.
     */
    private fun bindAndStartLocalServerLocked(hub: LocalHub) {
        val lanIp = LanAddress.currentIpv4()
        if (lanIp.isNullOrBlank()) {
            Log.w(TAG, "local host requires active Wi-Fi LAN")
            localServer?.stop()
            localServer = null
            localBindIp = null
            state = state.copy(localUrl = null)
            hub.setCameraOnline(false)
            dispatch(Event.SignalingDown("wifi_lan_unavailable"))
            return
        }
        try {
            localServer?.stop()
            val srv = LocalHttpServer(hub, AndroidStaticAssets(assets), bindAddress = InetAddress.getByName(lanIp))
            val port = srv.start()
            localServer = srv
            localBindIp = lanIp
            state = state.copy(localUrl = "http://$lanIp:$port")
            hub.setCameraOnline(true)
            sendCameraFacing(rtc.facing)
            dispatch(Event.SignalingUp)
        } catch (e: Exception) {
            Log.w(TAG, "local host failed: ${e.javaClass.simpleName}")
            localServer = null
            localBindIp = null
            state = state.copy(localUrl = null)
            hub.setCameraOnline(false)
            dispatch(Event.SignalingDown("local_host_failed"))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REVOKE_ALL) revokeAll { }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        if (::core.isInitialized) {
            unregisterReceiver(battery)
            core.execute {
                pathPoll?.cancel(false)
                rtc.stopCapture()
                signaling?.close()
                localServer?.stop()
                localDb?.close()
            }
            core.shutdown()
            core.awaitTermination(3, TimeUnit.SECONDS)
        }
        super.onDestroy()
    }

    // ---------- API for the screen ----------

    fun addListener(l: Listener) {
        listeners += l
        l.onState(state)
    }

    fun removeListener(l: Listener) {
        listeners -= l
    }

    fun currentLocalUrl(): String? {
        val port = localServer?.port ?: return null
        if (port <= 0) return null
        val ip = localBindIp ?: LanAddress.currentIpv4() ?: return null
        return "http://$ip:$port"
    }

    fun openPairing(done: (Result<Pairing>) -> Unit) = background(done) {
        val hub = localHub
        if (hub != null) {
            val url = currentLocalUrl()
            state = state.copy(localUrl = url)
            publish()
            hub.openPairing(url)
        } else {
            api!!.openPairing()
        }
    }

    fun devices(done: (Result<List<DeviceView>>) -> Unit) = background(done) {
        val hub = localHub
        if (hub != null) hub.devicesForCamera() else api!!.devices()
    }

    fun testServer(done: (Result<Boolean>) -> Unit) = background(done) {
        val srv = localServer
        if (srv != null) srv.port > 0 else api!!.health()
    }

    /** Emergency stop: shuts the camera locally first, then revokes every viewer. */
    fun revokeAll(done: (Result<Int>) -> Unit) {
        core.execute { dispatch(Event.RevokeAll) }
        background(done) {
            val hub = localHub
            if (hub != null) hub.revokeAllFromCamera() else api!!.revokeAll()
        }
    }

    fun reconnect() = core.execute {
        if (controller.state.thermal == ThermalLevel.CUTOFF) return@execute
        val sig = signaling
        if (sig != null) {
            sig.connect()
        } else {
            val hub = localHub ?: return@execute
            val srv = localServer
            val currentIp = LanAddress.currentIpv4()
            if (srv != null && srv.port > 0 && currentIp != null && currentIp == localBindIp) {
                state = state.copy(localUrl = "http://$currentIp:${srv.port}")
                hub.setCameraOnline(true)
                sendCameraFacing(rtc.facing)
                dispatch(Event.SignalingUp)
            } else {
                bindAndStartLocalServerLocked(hub)
            }
        }
    }

    fun switchCamera() = core.execute { performCameraSwitch() }

    fun reloadThermal() = core.execute {
        thermal.reconfigure(store.thermal())
        state.tempC?.let { dispatch(Event.Thermal(thermal.update(it))) }
    }

    private fun <T> background(done: (Result<T>) -> Unit, work: () -> T) {
        core.execute {
            val r = runCatching(work)
            r.exceptionOrNull()?.let { Log.w(TAG, "request failed: ${Redact.text(describe(it))}") }
            main.post { done(r) }
        }
    }

    // ---------- core thread ----------

    private fun dispatch(e: Event) {
        val effects = controller.handle(e)
        effects.forEach(::apply)
        if (!controller.state.capturing) paths.clear()
        publish()
    }

    private fun apply(effect: Effect) {
        when (effect) {
            is Effect.StartCapture -> startCapture(effect.profile)
            Effect.StopCapture -> {
                pathPoll?.cancel(false)
                pathPoll = null
                rtc.stopCapture()
            }
            is Effect.OpenPeer -> rtc.openPeer(effect.viewerId)
            is Effect.ClosePeer -> {
                rtc.closePeer(effect.viewerId)
                paths.remove(effect.viewerId)
            }
            is Effect.ChangeProfile -> rtc.changeProfile(effect.profile)
            is Effect.Refuse -> Log.i(TAG, "viewer refused: ${effect.reason}")
            Effect.DisconnectSignaling -> {
                signaling?.close()
                localHub?.setCameraOnline(false)
            }
            Effect.ConnectSignaling -> {
                val sig = signaling
                if (sig != null) {
                    dispatch(Event.Connecting)
                    sig.connect()
                } else {
                    localHub?.setCameraOnline(true)
                    sendCameraFacing(rtc.facing)
                    dispatch(Event.SignalingUp)
                }
            }
        }
    }

    private fun startCapture(profile: Profile) {
        serverIce = if (localHub != null) {
            listOf(IceServerSpec(listOf("stun:stun.cloudflare.com:3478")))
        } else {
            try {
                api!!.iceConfig().servers
            } catch (e: Exception) {
                Log.w(TAG, "ice config failed: ${Redact.text(describe(e))}")
                emptyList()
            }
        }
        val plan = IcePlan.build(serverIce, store.network())
        try {
            rtc.startCapture(profile, plan)
        } catch (e: RuntimeException) {
            Log.w(TAG, "capture failed: ${e.javaClass.simpleName}")
            core.execute { dispatch(Event.CaptureFailed("camera_error")) }
            return
        }
        state = state.copy(cameraFacing = rtc.facing)
        sendCameraFacing(rtc.facing)
        pathPoll?.cancel(false)
        pathPoll = core.scheduleWithFixedDelay({ rtc.pollPaths() }, 3, 5, TimeUnit.SECONDS)
    }

    private fun sendCameraFacing(facing: String) {
        if (!Protocol.isValidFacing(facing)) return
        val msg = Messages.cameraFacing(facing)
        val hub = localHub
        if (hub != null) hub.sendFromCamera(msg) else signaling?.send(msg)
    }

    private fun performCameraSwitch() {
        rtc.switchCamera { newFacing, _ ->
            state = state.copy(cameraFacing = newFacing)
            sendCameraFacing(newFacing)
            publish()
        }
    }

    private fun handleCameraMessage(message: ServerMessage) {
        when (message) {
            is ServerMessage.StreamStart -> dispatch(Event.StreamStart(message.viewerId, message.viewerName))
            is ServerMessage.StreamStop -> dispatch(Event.StreamStop(message.viewerId, message.last))
            is ServerMessage.Answer -> rtc.onAnswer(message.from, message.sdp)
            is ServerMessage.Ice -> rtc.onRemoteCandidate(message.from, message.candidate)
            is ServerMessage.CameraSwitch -> performCameraSwitch()
            is ServerMessage.Error -> Log.i(TAG, "server error ${message.code} for ${message.requestType}")
            else -> Unit
        }
    }

    private val rtcSink = object : RtcEngine.Sink {
        override fun send(text: String) {
            val hub = localHub
            if (hub != null) hub.sendFromCamera(text) else signaling?.send(text)
        }

        override fun peerFailed(viewerId: String) = dispatch(Event.PeerFailed(viewerId))

        override fun captureFailed(reason: String) = dispatch(Event.CaptureFailed(reason))

        override fun pathChanged(viewerId: String, path: String) {
            paths[viewerId] = path
            publish()
        }
    }

    private val signalingListener = object : SignalingClient.Listener {
        override fun onStatus(status: SignalingClient.Status) {
            when (status) {
                SignalingClient.Status.ONLINE -> {
                    dispatch(Event.SignalingUp)
                    sendCameraFacing(rtc.facing)
                }
                SignalingClient.Status.CONNECTING -> dispatch(Event.Connecting)
                else -> dispatch(Event.SignalingDown(status.name))
            }
        }

        override fun onMessage(message: ServerMessage) = handleCameraMessage(message)
    }

    private fun onBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else null
        val temp = if (tenths != Int.MIN_VALUE) tenths / 10.0 else null
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        core.execute {
            state = state.copy(batteryPct = pct, tempC = temp, charging = charging)
            if (temp != null) dispatch(Event.Thermal(thermal.update(temp))) else publish()
        }
    }

    private fun publish() {
        val path = paths.values.let { v ->
            when {
                v.isEmpty() -> null
                v.any { it == "TURN" } -> "TURN"
                v.any { it == "STUN" } -> "STUN"
                else -> "P2P"
            }
        }
        val sigStatus = signaling?.status ?: if (localServer?.port?.let { it > 0 } == true && controller.state.thermal != ThermalLevel.CUTOFF) {
            SignalingClient.Status.ONLINE
        } else {
            SignalingClient.Status.OFFLINE
        }
        val url = if (session.localHost) currentLocalUrl() else null
        val s = state.copy(signaling = sigStatus, controller = controller.state, path = path, localUrl = url)
        state = s
        main.post {
            listeners.forEach { it.onState(s) }
            updateNotification(s)
        }
    }

    // ---------- notification ----------

    private fun createChannel() {
        val ctx = localized()
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL, ctx.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW).apply {
            description = ctx.getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun goForeground() {
        val n = notification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIF_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun updateNotification(s: UnitState) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(s))
    }

    private fun notification(s: UnitState): Notification {
        val ctx = localized()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val c = s.controller
        val (title, text) = when {
            c.thermal == ThermalLevel.CUTOFF -> ctx.getString(R.string.notif_cutoff_title) to ctx.getString(R.string.notif_cutoff_text)
            c.live -> ctx.getString(R.string.notif_live_title, c.viewers.size, Protocol.MAX_VIEWERS) to
                if (c.thermal == ThermalLevel.THROTTLE) ctx.getString(R.string.notif_live_hot) else ctx.getString(R.string.notif_live_text)
            s.tokenDead -> ctx.getString(R.string.notif_revoked_title) to ctx.getString(R.string.notif_revoked_text)
            c.link != CameraController.Link.ONLINE -> ctx.getString(R.string.notif_offline_title) to ctx.getString(R.string.notif_offline_text)
            s.localHost && !s.localUrl.isNullOrEmpty() -> ctx.getString(R.string.notif_standby_title) to ctx.getString(R.string.notif_standby_local, s.localUrl)
            else -> ctx.getString(R.string.notif_standby_title) to ctx.getString(R.string.notif_standby_text)
        }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (c.live) R.drawable.ic_stat_live else R.drawable.ic_stat_standby)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (c.live) {
            val revoke = PendingIntent.getService(
                this, 1, Intent(this, CameraService::class.java).setAction(ACTION_REVOKE_ALL),
                PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(null, ctx.getString(R.string.revoke_all), revoke).build())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    companion object {
        private const val TAG = "Nookwatch"
        private const val CHANNEL = "camera_status"
        private const val NOTIF_ID = 1
        const val ACTION_REVOKE_ALL = "id.nookwatch.camera.REVOKE_ALL"
    }
}
