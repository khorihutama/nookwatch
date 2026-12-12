package id.nookwatch.camera.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import id.nookwatch.camera.R
import id.nookwatch.camera.core.Pairing
import id.nookwatch.camera.core.PairingFormat
import id.nookwatch.camera.net.describe

/**
 * Pairing dialog: shows a locally rendered QR code, the six-digit backup code
 * and a real TTL countdown. FLAG_SECURE keeps the pairing secret out of
 * screenshots and the recents thumbnail.
 */
class PairingDialog(
    context: Context,
    private val localUrl: String? = null,
    private val open: ((Result<Pairing>) -> Unit) -> Unit,
) : Dialog(context, R.style.Theme_Nookwatch_Dialog) {

    private val ui = Handler(Looper.getMainLooper())
    private var pairing: Pairing? = null
    private var startedAt = 0L
    private var wallAtStart = 0L

    private lateinit var active: View
    private lateinit var expired: View
    private lateinit var qr: ImageView
    private lateinit var countdown: TextView
    private lateinit var meter: ProgressBar
    private lateinit var code: TextView
    private lateinit var urlView: TextView
    private lateinit var status: TextView
    private lateinit var newCode: Button

    private val tick = object : Runnable {
        override fun run() {
            render()
            if (isShowing) ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.dialog_pairing)
        active = findViewById(R.id.pair_active)
        expired = findViewById(R.id.pair_expired)
        qr = findViewById(R.id.qr)
        countdown = findViewById(R.id.countdown)
        meter = findViewById(R.id.meter)
        code = findViewById(R.id.code)
        urlView = findViewById(R.id.pair_url)
        val localWarning = findViewById<TextView>(R.id.pair_local_warning)
        status = findViewById(R.id.pair_status)
        newCode = findViewById(R.id.new_code)
        if (!localUrl.isNullOrBlank()) {
            urlView.text = localUrl
            urlView.visibility = View.VISIBLE
            localWarning.visibility = View.VISIBLE
        } else {
            urlView.visibility = View.GONE
            localWarning.visibility = View.GONE
        }
        findViewById<LensView>(R.id.expired_icon).mode = LensView.Mode.ERROR
        findViewById<Button>(R.id.copy_code).setOnClickListener { copy() }
        findViewById<Button>(R.id.close_pairing).setOnClickListener { dismiss() }
        newCode.setOnClickListener { request() }
        request()
    }

    override fun onStart() {
        super.onStart()
        ui.post(tick)
    }

    override fun onStop() {
        ui.removeCallbacks(tick)
        super.onStop()
    }

    private fun request() {
        newCode.isEnabled = false
        status.setText(R.string.pair_loading)
        open { r ->
            newCode.isEnabled = true
            r.onSuccess { p ->
                pairing = p
                startedAt = SystemClock.elapsedRealtime()
                wallAtStart = System.currentTimeMillis()
                qr.setImageBitmap(qrBitmap(p.qrUri, 512))
                code.text = PairingFormat.code(p.code)
                code.contentDescription = p.code.toCharArray().joinToString(" ")
                status.text = ""
            }.onFailure { e ->
                status.text = describe(e)
            }
            render()
        }
    }

    private fun render() {
        val p = pairing
        if (p == null) {
            active.visibility = View.INVISIBLE
            expired.visibility = View.GONE
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        val left = PairingFormat.secondsLeft(wallAtStart + p.ttlSeconds * 1000L, wallAtStart + elapsed)
        if (left <= 0) {
            active.visibility = View.GONE
            expired.visibility = View.VISIBLE
            newCode.setText(R.string.new_code)
            return
        }
        active.visibility = View.VISIBLE
        expired.visibility = View.GONE
        countdown.text = PairingFormat.clock(left)
        meter.progress = ((left * 1000L) / p.ttlSeconds.coerceAtLeast(1)).toInt()
    }

    private fun copy() {
        val p = pairing ?: return
        val cm = context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText(context.getString(R.string.pair_code_label), p.code)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        cm.setPrimaryClip(clip)
        status.setText(R.string.code_copied)
    }

    companion object {
        /** Renders a QR code with a light 4-module quiet zone. */
        fun qrBitmap(text: String, size: Int): Bitmap {
            val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4)
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val dark = 0xFF060A0A.toInt()
            val light = 0xFFF2EDE3.toInt()
            val px = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) dark else light }
            return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
        }
    }
}
