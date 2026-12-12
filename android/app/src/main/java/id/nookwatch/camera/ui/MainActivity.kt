package id.nookwatch.camera.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import id.nookwatch.camera.R
import id.nookwatch.camera.core.AppLanguage
import id.nookwatch.camera.core.CameraController
import id.nookwatch.camera.core.CameraSession
import id.nookwatch.camera.core.DeviceView
import id.nookwatch.camera.core.NameCheck
import id.nookwatch.camera.core.NetworkSettings
import id.nookwatch.camera.core.OriginCheck
import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ThermalConfig
import id.nookwatch.camera.core.ThermalLevel
import id.nookwatch.camera.core.UnitScreen
import id.nookwatch.camera.core.checkEnrollToken
import id.nookwatch.camera.core.checkName
import id.nookwatch.camera.core.checkSignalingUrl
import id.nookwatch.camera.core.checkTurnForm
import id.nookwatch.camera.core.requiresSecureWindow
import id.nookwatch.camera.host.LocalHub
import id.nookwatch.camera.host.LocalSqliteStore
import id.nookwatch.camera.net.ApiClient
import id.nookwatch.camera.net.SignalingClient
import id.nookwatch.camera.service.CameraService
import id.nookwatch.camera.service.UnitState
import id.nookwatch.camera.store.SecureStore
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The camera unit's only screen host: setup (register this phone), the
 * camera stage, and network settings. A dim, always-on screen is the
 * standby pattern from the scope; the camera itself stays off until a
 * viewer watches.
 */
class MainActivity : Activity() {

    private lateinit var store: SecureStore
    private lateinit var content: FrameLayout
    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "nw-ui-io") }
    private var screen = UnitScreen.SETUP
    private var service: CameraService? = null
    private var bound = false
    private var devices: List<DeviceView> = emptyList()
    private var lastWatching = -1
    private var note: String? = null

    private val listener = CameraService.Listener { s -> if (screen == UnitScreen.CAMERA) renderCamera(s) }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as CameraService.LocalBinder).service.also { it.addListener(listener) }
            refreshDevices()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = SecureStore(this)
        content = findViewById(R.id.content)
        bindLanguageToggle()
        findViewById<Button>(R.id.nav_settings).setOnClickListener {
            show(if (screen == UnitScreen.SETTINGS) UnitScreen.CAMERA else UnitScreen.SETTINGS)
        }
        val restored = savedInstanceState?.getString(STATE_SCREEN)?.let { runCatching { UnitScreen.valueOf(it) }.getOrNull() }
        val initial = when {
            store.session() == null -> UnitScreen.SETUP
            restored == UnitScreen.SETTINGS -> UnitScreen.SETTINGS
            else -> UnitScreen.CAMERA
        }
        show(initial)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SCREEN, screen.name)
    }

    private fun bindLanguageToggle() {
        val en = findViewById<Button>(R.id.lang_en)
        val id = findViewById<Button>(R.id.lang_id)
        val current = LocaleHelper.current(this)
        fun style(btn: Button, active: Boolean) {
            btn.isSelected = active
            if (active) {
                btn.setBackgroundResource(R.drawable.bg_tag_live)
                btn.setTextColor(getColor(R.color.lantern_ink))
            } else {
                btn.background = null
                btn.setTextColor(getColor(R.color.fog_500))
            }
        }
        style(en, current == AppLanguage.EN)
        style(id, current == AppLanguage.ID)
        en.setOnClickListener { switchLanguage(AppLanguage.EN) }
        id.setOnClickListener { switchLanguage(AppLanguage.ID) }
    }

    private fun switchLanguage(target: AppLanguage) {
        if (!LocaleHelper.select(this, target)) return
        service?.refreshLocale()
        recreate()
    }

    override fun onStart() {
        super.onStart()
        if (store.session() != null) ensurePermissionsThenStart()
    }

    override fun onStop() {
        unbind()
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // Platform Activity (no AndroidX); the app does not opt into predictive back.
    @Deprecated("Platform Activity back handling")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (screen == UnitScreen.SETTINGS) show(UnitScreen.CAMERA) else super.onBackPressed()
    }

    // ---------- service and permissions ----------

    private fun required(): Array<String> = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    private fun mediaGranted(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsThenStart() {
        val missing = required().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty() || mediaGranted()) {
            startAndBind()
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
        if (!mediaGranted() && screen == UnitScreen.CAMERA) renderCamera(UnitState(roomName = store.session()?.roomName ?: ""))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (mediaGranted()) startAndBind() else if (screen == UnitScreen.CAMERA) renderCamera(UnitState(roomName = store.session()?.roomName ?: ""))
    }

    /** The service is started only from this visible activity, with camera and microphone granted. */
    private fun startAndBind() {
        if (!mediaGranted() || store.session() == null) return
        val intent = Intent(this, CameraService::class.java)
        startForegroundService(intent)
        if (!bound) bound = bindService(intent, connection, BIND_AUTO_CREATE)
    }

    private fun unbind() {
        service?.removeListener(listener)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        service = null
    }

    private fun stopUnit() {
        unbind()
        stopService(Intent(this, CameraService::class.java))
    }

    // ---------- screens ----------

    private fun show(s: UnitScreen) {
        screen = s
        applyScreenSecurity(s)
        content.removeAllViews()
        val v = LayoutInflater.from(this).inflate(
            when (s) {
                UnitScreen.SETUP -> R.layout.screen_setup
                UnitScreen.CAMERA -> R.layout.screen_camera
                UnitScreen.SETTINGS -> R.layout.screen_settings
            },
            content, false,
        )
        content.addView(v)
        findViewById<Button>(R.id.nav_settings).apply {
            visibility = if (s == UnitScreen.SETUP) View.GONE else View.VISIBLE
            setText(if (s == UnitScreen.SETTINGS) R.string.nav_camera else R.string.nav_network)
        }
        when (s) {
            UnitScreen.SETUP -> bindSetup(v)
            UnitScreen.CAMERA -> {
                lastWatching = -1
                renderCamera(service?.state ?: UnitState(roomName = store.session()?.roomName ?: ""))
                refreshDevices()
            }
            UnitScreen.SETTINGS -> bindSettings(v)
        }
        keepAwake(s == UnitScreen.CAMERA)
        if (s != UnitScreen.SETUP) renderLink(service?.state ?: UnitState()) else renderLink(null)
    }

    /** Prevent screenshots and Recents thumbnails while SETUP or SETTINGS is visible. */
    private fun applyScreenSecurity(s: UnitScreen) {
        if (s.requiresSecureWindow()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // ---------- setup ----------

    private fun bindSetup(v: View) {
        val localMode = v.findViewById<Switch>(R.id.local_mode_switch)
        val localWarning = v.findViewById<View>(R.id.local_mode_warning)
        val remoteFields = v.findViewById<View>(R.id.remote_fields)
        val enrollFields = v.findViewById<View>(R.id.enroll_fields)
        val server = v.findViewById<EditText>(R.id.server_url)
        val room = v.findViewById<EditText>(R.id.room_name_input)
        val device = v.findViewById<EditText>(R.id.device_name_input)
        val enroll = v.findViewById<EditText>(R.id.enroll_input)
        val status = v.findViewById<TextView>(R.id.setup_status)
        val button = v.findViewById<Button>(R.id.register)
        heading(v.findViewById(R.id.setup_title))
        server.setText(store.lastServer)
        device.setText(Build.MODEL.take(40))

        fun applyMode(local: Boolean) {
            localWarning.visibility = if (local) View.VISIBLE else View.GONE
            remoteFields.visibility = if (local) View.GONE else View.VISIBLE
            enrollFields.visibility = if (local) View.GONE else View.VISIBLE
            button.setText(if (local) R.string.start_local_mode else R.string.register)
            status.text = ""
        }
        applyMode(localMode.isChecked)
        localMode.setOnCheckedChangeListener { _, checked -> applyMode(checked) }

        fun validateRemote(): Triple<String, String, String>? {
            val o = checkSignalingUrl(server.text.toString())
            val r = checkName(room.text.toString(), getString(R.string.label_room_name))
            val d = checkName(device.text.toString(), getString(R.string.label_device_name))
            val e = checkEnrollToken(enroll.text.toString())
            fieldError(v, R.id.server_error, server, formatValidation((o as? OriginCheck.Fail)?.issue))
            fieldError(v, R.id.room_error, room, formatValidation((r as? NameCheck.Fail)?.issue))
            fieldError(v, R.id.device_error, device, formatValidation((d as? NameCheck.Fail)?.issue))
            fieldError(v, R.id.enroll_error, enroll, formatValidation(e))
            if (o !is OriginCheck.Ok || r !is NameCheck.Ok || d !is NameCheck.Ok || e != null) return null
            return Triple(o.origin, r.name, d.name)
        }

        button.setOnClickListener {
            if (localMode.isChecked) {
                val r = checkName(room.text.toString(), getString(R.string.label_room_name))
                val d = checkName(device.text.toString(), getString(R.string.label_device_name))
                fieldError(v, R.id.room_error, room, formatValidation((r as? NameCheck.Fail)?.issue))
                fieldError(v, R.id.device_error, device, formatValidation((d as? NameCheck.Fail)?.issue))
                if (r !is NameCheck.Ok || d !is NameCheck.Ok) {
                    status.setText(R.string.check_fields)
                    return@setOnClickListener
                }
                store.saveSession(
                    CameraSession(
                        server = "local",
                        token = "",
                        deviceId = LocalHub.newId("dev_"),
                        roomId = LocalHub.newId("room_"),
                        roomName = r.name,
                        deviceName = d.name,
                        localHost = true,
                    ),
                )
                show(UnitScreen.CAMERA)
                ensurePermissionsThenStart()
                return@setOnClickListener
            }

            val ok = validateRemote() ?: run {
                status.setText(R.string.check_fields)
                return@setOnClickListener
            }
            val (origin, roomName, deviceName) = ok
            val token = enroll.text.toString().trim().ifEmpty { null }
            button.isEnabled = false
            status.setText(R.string.registering)
            store.lastServer = origin
            io.execute {
                val r = runCatching { ApiClient(origin, null).registerCamera(roomName, deviceName, token) }
                ui.post {
                    button.isEnabled = true
                    r.onSuccess { reg ->
                        store.saveSession(CameraSession(origin, reg.token, reg.deviceId, reg.roomId, roomName, deviceName, localHost = false))
                        enroll.setText("")
                        show(UnitScreen.CAMERA)
                        ensurePermissionsThenStart()
                    }.onFailure { status.text = describeApiError(it) }
                }
            }
        }
    }

    // ---------- camera stage ----------

    private fun renderLink(s: UnitState?) {
        val dot = findViewById<ImageView>(R.id.link_dot)
        val text = findViewById<TextView>(R.id.link_status)
        val (label, color) = when {
            s == null -> R.string.link_not_registered to R.color.fog_500
            s.tokenDead -> R.string.link_revoked to R.color.clay
            s.controller.thermal == ThermalLevel.CUTOFF -> R.string.link_paused to R.color.clay
            s.signaling == SignalingClient.Status.ONLINE -> (if (s.localHost) R.string.link_local_online else R.string.link_online) to R.color.sage
            s.signaling == SignalingClient.Status.CONNECTING -> R.string.link_connecting to R.color.fog_500
            else -> R.string.link_offline to R.color.clay
        }
        text.setText(label)
        dot.setColorFilter(getColor(color))
    }

    private fun renderCamera(s: UnitState) {
        renderLink(s)
        val root = content.getChildAt(0) ?: return
        val c = s.controller
        val band = root.findViewById<LinearLayout>(R.id.band)
        val bandText = root.findViewById<TextView>(R.id.band_text)
        val bandCount = root.findViewById<TextView>(R.id.band_count)
        val bandDot = root.findViewById<ImageView>(R.id.band_dot)
        val lens = root.findViewById<LensView>(R.id.lens)
        val kicker = root.findViewById<TextView>(R.id.status_kicker)
        val title = root.findViewById<TextView>(R.id.status_title)
        val body = root.findViewById<TextView>(R.id.status_body)
        val primary = root.findViewById<Button>(R.id.action_primary)
        val secondary = root.findViewById<Button>(R.id.action_secondary)
        root.findViewById<TextView>(R.id.room_name).text = s.roomName.ifEmpty { store.session()?.roomName ?: "" }
        heading(root.findViewById(R.id.room_name))

        val n = c.viewers.size
        val max = Protocol.MAX_VIEWERS
        val temp = s.tempC?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "–"
        val cfg = store.thermal()

        data class Look(val band: Int, val ink: Int, val bandLabel: String, val lens: LensView.Mode)

        val look: Look
        secondary.visibility = View.GONE
        primary.visibility = View.VISIBLE
        primary.isEnabled = true
        when {
            !mediaGranted() -> {
                look = Look(R.color.clay_dim, R.color.clay, getString(R.string.band_permission), LensView.Mode.ERROR)
                kicker.setText(R.string.kicker_permission)
                title.setText(R.string.title_permission)
                body.setText(R.string.body_permission)
                primary.setText(R.string.grant_permission)
                primary.setOnClickListener { requestOrOpenSettings() }
            }
            s.tokenDead -> {
                look = Look(R.color.clay_dim, R.color.clay, getString(R.string.band_revoked), LensView.Mode.ERROR)
                kicker.setText(R.string.kicker_revoked)
                title.setText(R.string.title_revoked)
                body.setText(R.string.body_revoked)
                primary.setText(R.string.reregister)
                primary.setOnClickListener { confirmUnregister() }
            }
            c.thermal == ThermalLevel.CUTOFF -> {
                look = Look(R.color.clay, R.color.lantern_ink, getString(R.string.band_cutoff), LensView.Mode.ERROR)
                kicker.text = getString(R.string.kicker_cutoff, temp)
                title.setText(R.string.title_cutoff)
                body.text = getString(R.string.body_cutoff, fmt(cfg.cutoffAtC), fmt(cfg.throttleAtC))
                primary.visibility = View.GONE
            }
            c.link != CameraController.Link.ONLINE -> {
                val connecting = s.signaling == SignalingClient.Status.CONNECTING
                look = Look(
                    R.color.clay_dim, R.color.clay,
                    getString(if (connecting) R.string.band_connecting else R.string.band_offline), LensView.Mode.ERROR,
                )
                kicker.setText(R.string.kicker_offline)
                title.setText(R.string.title_offline)
                body.setText(
                    when {
                        s.localHost -> R.string.body_offline_local
                        s.signaling == SignalingClient.Status.REPLACED -> R.string.body_replaced
                        else -> R.string.body_offline
                    },
                )
                primary.setText(R.string.reconnect)
                primary.isEnabled = !connecting
                primary.setOnClickListener { service?.reconnect() }
                secondary.visibility = View.VISIBLE
                secondary.setText(R.string.open_settings)
                secondary.setOnClickListener { show(UnitScreen.SETTINGS) }
            }
            c.live -> {
                val hot = c.thermal == ThermalLevel.THROTTLE
                look = if (hot) {
                    Look(R.color.clay, R.color.lantern_ink, getString(R.string.band_hot), LensView.Mode.WARN)
                } else {
                    Look(R.color.lantern, R.color.lantern_ink, getString(R.string.band_live), LensView.Mode.OPEN)
                }
                kicker.text = getString(R.string.kicker_live, n, max)
                title.setText(R.string.title_live)
                body.text = if (hot) getString(R.string.body_hot, temp, c.profile.label) else getString(R.string.body_live)
                if (hot) {
                    primary.setText(R.string.revoke_all)
                    primary.setOnClickListener { confirmRevokeAll() }
                } else {
                    primary.setText(R.string.add_viewer)
                    primary.isEnabled = n < max
                    primary.setOnClickListener { openPairing() }
                }
            }
            else -> {
                look = Look(R.color.night_700, R.color.fog_100, getString(R.string.band_standby), LensView.Mode.CLOSED)
                kicker.text = getString(R.string.kicker_standby, n)
                title.setText(R.string.title_standby)
                body.setText(R.string.body_standby)
                primary.setText(R.string.show_pairing)
                primary.setOnClickListener { openPairing() }
            }
        }
        band.setBackgroundColor(getColor(look.band))
        bandText.setTextColor(getColor(look.ink))
        bandCount.setTextColor(getColor(look.ink))
        bandDot.setColorFilter(getColor(look.ink))
        bandText.text = look.bandLabel
        bandCount.text = getString(R.string.viewer_count, n, max)
        lens.mode = look.lens
        root.findViewById<TextView>(R.id.lens_caption).text = getString(R.string.lens_caption, n)

        val switchCam = root.findViewById<Button>(R.id.btn_switch_camera)
        if (s.canSwitchCamera && !s.tokenDead && mediaGranted()) {
            switchCam.visibility = View.VISIBLE
            switchCam.setText(
                if (s.cameraFacing == Protocol.FACING_FRONT) R.string.switch_to_back_camera
                else R.string.switch_to_front_camera,
            )
            switchCam.setOnClickListener { service?.switchCamera() }
        } else {
            switchCam.visibility = View.GONE
        }

        val facts = buildList {
            if (s.localHost && !s.localUrl.isNullOrEmpty()) add(s.localUrl)
            add(getString(if (s.cameraFacing == Protocol.FACING_FRONT) R.string.fact_lens_front else R.string.fact_lens_back))
            add(c.profile.label)
            add(getString(R.string.fact_media))
            if (c.live) {
                add(
                    when (s.path) {
                        "P2P" -> getString(R.string.path_p2p_local)
                        null -> getString(R.string.fact_path_checking)
                        else -> s.path
                    },
                )
            }
            s.batteryPct?.let { add(getString(if (s.charging) R.string.fact_battery_charging else R.string.fact_battery, it)) }
            s.tempC?.let { add(getString(R.string.fact_temp, temp)) }
        }
        root.findViewById<TextView>(R.id.stage_facts).text = facts.joinToString("  ·  ")

        // Rail.
        val tag = root.findViewById<TextView>(R.id.viewers_tag)
        tag.text = getString(R.string.viewer_tag, n, max)
        tag.setBackgroundResource(if (n > 0) R.drawable.bg_tag_live else R.drawable.bg_tag)
        tag.setTextColor(getColor(if (n > 0) R.color.lantern_ink else R.color.fog_500))
        root.findViewById<Button>(R.id.revoke_all).apply {
            isEnabled = !s.tokenDead && mediaGranted()
            setOnClickListener { confirmRevokeAll() }
        }
        root.findViewById<Button>(R.id.show_pairing).apply {
            isEnabled = !s.tokenDead && c.link == CameraController.Link.ONLINE
            setOnClickListener { openPairing() }
        }
        val watching = n
        if (watching != lastWatching) {
            lastWatching = watching
            refreshDevices()
        }
        renderDevices(root, s)
        keepAwake(true, live = c.live)
    }

    private fun renderDevices(root: View, s: UnitState) {
        val list = root.findViewById<LinearLayout>(R.id.viewer_list)
        list.removeAllViews()
        val viewers = devices.filter { it.role == "viewer" && !it.revoked }
        val watchingIds = s.controller.viewers.map { it.id }.toSet()
        for (d in viewers) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_viewer, list, false)
            row.findViewById<TextView>(R.id.viewer_name).text = d.name
            row.findViewById<TextView>(R.id.viewer_status).setText(
                when {
                    d.id in watchingIds || d.watching -> R.string.viewer_watching
                    d.online -> R.string.viewer_open
                    else -> R.string.viewer_offline
                },
            )
            list.addView(row)
        }
        root.findViewById<TextView>(R.id.viewer_note).text = note ?: getString(
            if (viewers.isEmpty()) R.string.viewers_empty else R.string.viewers_note,
        )
    }

    private fun refreshDevices() {
        val svc = service ?: return
        svc.devices { r ->
            r.onSuccess { devices = it }
            if (screen == UnitScreen.CAMERA) renderCamera(svc.state)
        }
        ui.removeCallbacks(periodicRefresh)
        ui.postDelayed(periodicRefresh, 15_000)
    }

    private val periodicRefresh = Runnable { if (screen == UnitScreen.CAMERA) refreshDevices() }

    private fun openPairing() {
        val svc = service ?: return
        val url = if (store.session()?.localHost == true) svc.currentLocalUrl() ?: svc.state.localUrl else null
        PairingDialog(this, url) { done -> svc.openPairing(done) }.apply {
            setOnDismissListener { refreshDevices() }
            show()
        }
    }

    private fun confirmRevokeAll() {
        AlertDialog.Builder(this)
            .setTitle(R.string.revoke_all_title)
            .setMessage(R.string.revoke_all_body)
            .setPositiveButton(R.string.revoke_all_confirm) { _, _ ->
                service?.revokeAll { r ->
                    note = r.fold({ getString(R.string.revoked_n, it) }, { describeApiError(it) })
                    refreshDevices()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmUnregister() {
        AlertDialog.Builder(this)
            .setTitle(R.string.unregister_title)
            .setMessage(R.string.unregister_body)
            .setPositiveButton(R.string.unregister_confirm) { _, _ ->
                val wasLocal = store.session()?.localHost == true
                stopUnit()
                store.clearSession()
                if (wasLocal) deleteDatabase(LocalSqliteStore.DB_NAME)
                devices = emptyList()
                show(UnitScreen.SETUP)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun requestOrOpenSettings() {
        val canAsk = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).any { shouldShowRequestPermissionRationale(it) }
        if (canAsk || !askedOnce) {
            askedOnce = true
            requestPermissions(required(), REQ_PERMS)
        } else {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    private var askedOnce = false

    // ---------- settings ----------

    private fun bindSettings(v: View) {
        val session = store.session()
        v.findViewById<Button>(R.id.back).setOnClickListener { show(UnitScreen.CAMERA) }
        v.findViewById<TextView>(R.id.server_current).text = if (session?.localHost == true) {
            service?.currentLocalUrl() ?: service?.state?.localUrl ?: getString(R.string.local_host_label)
        } else {
            session?.server ?: ""
        }
        val serverStatus = v.findViewById<TextView>(R.id.server_status)
        v.findViewById<Button>(R.id.test_server).setOnClickListener {
            serverStatus.setText(R.string.testing)
            if (session?.localHost == true) {
                val svc = service
                if (svc == null) {
                    serverStatus.setText(R.string.local_host_off)
                    return@setOnClickListener
                }
                svc.testServer { r ->
                    serverStatus.setText(if (r.getOrDefault(false)) R.string.local_host_ok else R.string.local_host_off)
                }
                return@setOnClickListener
            }
            val origin = session?.server ?: return@setOnClickListener
            io.execute {
                val r = runCatching { ApiClient(origin, null).health() }
                ui.post {
                    serverStatus.text = r.fold(
                        { ok -> getString(if (ok) R.string.server_ok else R.string.server_not_ok, Uri.parse(origin).host) },
                        { describeApiError(it) },
                    )
                }
            }
        }
        v.findViewById<Button>(R.id.unregister).setOnClickListener { confirmUnregister() }

        val sw = v.findViewById<Switch>(R.id.custom_turn)
        val urls = v.findViewById<EditText>(R.id.turn_urls)
        val user = v.findViewById<EditText>(R.id.turn_username)
        val cred = v.findViewById<EditText>(R.id.turn_credential)
        val toggle = v.findViewById<Button>(R.id.toggle_credential)
        val status = v.findViewById<TextView>(R.id.turn_status)
        val tag = v.findViewById<TextView>(R.id.saved_tag)

        fun fill(n: NetworkSettings) {
            sw.isChecked = n.customTurn
            urls.setText(n.turnUrls)
            user.setText(n.turnUsername)
            cred.setText(n.turnCredential)
            tag.setText(if (n.isCustomised) R.string.tag_custom else R.string.tag_default)
        }

        fun enable(on: Boolean) {
            listOf(urls, user, cred, toggle).forEach { it.isEnabled = on; it.alpha = if (on) 1f else 0.5f }
        }

        fun check(): Boolean {
            val e = checkTurnForm(sw.isChecked, urls.text.toString(), user.text.toString(), cred.text.toString())
            fieldError(v, R.id.turn_urls_error, urls, formatValidation(e.urls))
            fieldError(v, R.id.turn_username_error, user, formatValidation(e.username))
            fieldError(v, R.id.turn_credential_error, cred, formatValidation(e.credential))
            return e.isEmpty
        }

        fill(store.network())
        enable(sw.isChecked)
        sw.setOnCheckedChangeListener { _, on -> enable(on) }
        listOf(urls, user, cred).forEach { f -> f.setOnFocusChangeListener { _, has -> if (!has && sw.isChecked) check() } }
        var visible = false
        toggle.setOnClickListener {
            visible = !visible
            cred.inputType = InputType.TYPE_CLASS_TEXT or
                if (visible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
            cred.setSelection(cred.text.length)
            toggle.setText(if (visible) R.string.hide else R.string.show)
        }
        v.findViewById<Button>(R.id.save_turn).setOnClickListener {
            if (!check()) {
                status.setText(R.string.check_fields)
                return@setOnClickListener
            }
            val on = sw.isChecked
            val n = NetworkSettings(
                customTurn = on,
                turnUrls = if (on) urls.text.toString().trim() else "",
                turnUsername = if (on) user.text.toString().trim() else "",
                turnCredential = if (on) cred.text.toString() else "",
            )
            store.saveNetwork(n)
            fill(n)
            status.setText(R.string.saved_locally)
        }
        v.findViewById<Button>(R.id.reset_turn).setOnClickListener {
            store.resetNetwork()
            fill(NetworkSettings())
            enable(false)
            listOf(R.id.turn_urls_error, R.id.turn_username_error, R.id.turn_credential_error).forEach {
                v.findViewById<TextView>(it).visibility = View.GONE
            }
            status.setText(R.string.reset_done)
        }

        val throttle = v.findViewById<EditText>(R.id.throttle_at)
        val cutoff = v.findViewById<EditText>(R.id.cutoff_at)
        val t = store.thermal()
        throttle.setText(fmt(t.throttleAtC))
        cutoff.setText(fmt(t.cutoffAtC))
        v.findViewById<Button>(R.id.save_thermal).setOnClickListener {
            val c = ThermalConfig(
                throttle.text.toString().replace(',', '.').toDoubleOrNull() ?: Double.NaN,
                cutoff.text.toString().replace(',', '.').toDoubleOrNull() ?: Double.NaN,
            )
            val err = formatThermalError(c.validate())
            fieldError(v, R.id.thermal_error, cutoff, err)
            if (err != null) return@setOnClickListener
            store.saveThermal(c)
            service?.reloadThermal()
            v.findViewById<TextView>(R.id.thermal_status).setText(R.string.thermal_saved)
        }
    }

    // ---------- helpers ----------

    private fun fieldError(root: View, id: Int, field: EditText, message: String?) {
        val t = root.findViewById<TextView>(id)
        t.text = message ?: ""
        t.visibility = if (message == null) View.GONE else View.VISIBLE
        t.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        field.error = null
    }

    private fun heading(v: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) v.isAccessibilityHeading = true
    }

    private fun fmt(d: Double) = String.format(Locale.ROOT, "%.1f", d)

    // ---------- low-glare standby ----------

    private var awake = true
    private var dimLive = false
    private val dim = Runnable { setBrightness(if (dimLive) BRIGHT_LIVE else BRIGHT_STANDBY) }

    /** Camera screen: screen stays on, and dims after a short idle time. */
    private fun keepAwake(on: Boolean, live: Boolean = false) {
        dimLive = live
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (awake) {
                ui.removeCallbacks(dim)
                ui.postDelayed(dim, DIM_AFTER_MS)
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            ui.removeCallbacks(dim)
            setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        }
    }

    private fun setBrightness(level: Float) {
        awake = level == WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = window.attributes.apply { screenBrightness = level }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && screen == UnitScreen.CAMERA) {
            setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            ui.removeCallbacks(dim)
            ui.postDelayed(dim, DIM_AFTER_MS)
        }
        return super.dispatchTouchEvent(ev)
    }

    private companion object {
        const val STATE_SCREEN = "unit_screen"
        const val REQ_PERMS = 7
        const val DIM_AFTER_MS = 20_000L
        const val BRIGHT_STANDBY = 0.01f
        const val BRIGHT_LIVE = 0.05f
    }
}
