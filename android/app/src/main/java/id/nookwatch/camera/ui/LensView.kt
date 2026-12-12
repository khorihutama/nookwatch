package id.nookwatch.camera.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import id.nookwatch.camera.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The aperture from DESIGN-SPEC.md 6.2: closed shutter and a 6 % core while
 * idle, open aperture with a full amber core while live, a clay ring on error.
 */
class LensView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Mode { CLOSED, OPEN, WARN, ERROR }

    var mode: Mode = Mode.CLOSED
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val lantern = context.getColor(R.color.lantern)
    private val clay = context.getColor(R.color.clay)
    private val line = context.getColor(R.color.line_strong)
    private val faint = context.getColor(R.color.line)
    private val fog = context.getColor(R.color.fog_500)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        val d = resources.displayMetrics.density
        val open = mode == Mode.OPEN || mode == Mode.WARN
        val accent = when (mode) {
            Mode.OPEN -> lantern
            Mode.WARN, Mode.ERROR -> clay
            Mode.CLOSED -> fog
        }

        // Outer housing.
        stroke.color = faint
        stroke.strokeWidth = d
        canvas.drawCircle(cx, cy, r - d, stroke)

        // Aperture ring.
        stroke.color = if (mode == Mode.CLOSED) line else accent
        stroke.strokeWidth = 1.5f * d
        val ring = r * 0.72f
        canvas.drawCircle(cx, cy, ring, stroke)

        // Ticks.
        stroke.strokeWidth = 1.2f * d
        stroke.color = if (mode == Mode.CLOSED) line else withAlpha(accent, 0.7f)
        for (i in 0 until 8) {
            if (i % 4 == 0) continue
            val a = Math.toRadians(i * 45.0 - 90.0)
            val x1 = cx + cos(a).toFloat() * ring * 0.8f
            val y1 = cy + sin(a).toFloat() * ring * 0.8f
            val x2 = cx + cos(a).toFloat() * ring * 0.92f
            val y2 = cy + sin(a).toFloat() * ring * 0.92f
            canvas.drawLine(x1, y1, x2, y2, stroke)
        }

        if (open) {
            // Inner iris and a glowing core: the only warm light on screen.
            stroke.color = withAlpha(accent, 0.6f)
            stroke.strokeWidth = d
            canvas.drawCircle(cx, cy, ring * 0.55f, stroke)
            val core = ring * 0.42f
            fill.shader = glow(cx, cy, core, accent)
            canvas.drawCircle(cx, cy, core, fill)
            fill.shader = null
        } else {
            // Closed shutter: one horizontal blade and a 6 % core.
            stroke.color = if (mode == Mode.ERROR) clay else fog
            stroke.strokeWidth = 1.5f * d
            canvas.drawLine(cx - ring, cy, cx + ring, cy, stroke)
            fill.color = withAlpha(if (mode == Mode.ERROR) clay else lantern, 0.06f)
            canvas.drawCircle(cx, cy, ring * 0.3f, fill)
            fill.color = fog
            canvas.drawCircle(cx, cy, 2f * d, fill)
        }
    }

    private var glowKey: Triple<Float, Float, Int>? = null
    private var glowShader: Shader? = null

    /** The core gradient, rebuilt only when size or colour changes. */
    private fun glow(cx: Float, cy: Float, radius: Float, color: Int): Shader {
        val key = Triple(cx + cy * 10_000f, radius, color)
        glowShader?.takeIf { glowKey == key }?.let { return it }
        return RadialGradient(cx, cy, radius, color, withAlpha(color, 0f), Shader.TileMode.CLAMP).also {
            glowShader = it
            glowKey = key
        }
    }

    private fun withAlpha(c: Int, a: Float) = Color.argb((a * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))
}
