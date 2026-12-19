package com.melvin.sonarlab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object Theme {
    val BG = Color.BLACK
    val FG = Color.rgb(240, 240, 240)
    val DIM = Color.rgb(140, 140, 140)
    val FAINT = Color.rgb(38, 38, 38)
    val RED = Color.rgb(215, 25, 33)          // Nothing-style red accent
    val MONO: Typeface = Typeface.MONOSPACE
}

/** Big dot-matrix readout, drawn dot by dot (5x7 glyphs). */
class DotMatrixView(ctx: Context) : View(ctx) {
    private val font = mapOf(
        '0' to "01110100011001110101110011000101110", '1' to "00100011000010000100001000010001110",
        '2' to "01110100010000100010001000100011111", '3' to "11111000100010000010000011000101110",
        '4' to "00010001100101010010111110001000010", '5' to "11111100001111000001000011000101110",
        '6' to "00110010001000011110100011000101110", '7' to "11111000010001000100010000100001000",
        '8' to "01110100011000101110100011000101110", '9' to "01110100011000101111000010001001100",
        '.' to "00000000000000000000000000110001100", '-' to "00000000000000011111000000000000000",
        'm' to "00000000001101010101101011000110001", ' ' to "00000000000000000000000000000000000"
    )
    private var text = "--.--m"
    private var hot = false
    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.FG }
    private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.RED }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.FAINT }

    fun show(s: String, highlight: Boolean) { text = s; hot = highlight; invalidate() }

    override fun onDraw(c: Canvas) {
        val cols = text.length * 6 - 1
        val pitch = min(width.toFloat() / cols, height.toFloat() / 7)
        val r = pitch * 0.36f
        val x0 = (width - pitch * cols) / 2; val y0 = (height - pitch * 7) / 2
        text.forEachIndexed { ci, ch ->
            val g = font[ch] ?: font[' ']!!
            for (row in 0 until 7) for (col in 0 until 5) {
                val lit = g[row * 5 + col] == '1'
                val p = if (!lit) off else if (hot && ch == 'm') red else on
                c.drawCircle(x0 + (ci * 6 + col + 0.5f) * pitch, y0 + (row + 0.5f) * pitch, r, p)
            }
        }
    }
}

/** What changed vs the empty room, 0-3 m, with the detected target marked. */
class EchoView(ctx: Context) : View(ctx) {
    private var data: DoubleArray? = null
    private var target: Double? = null
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.FG; strokeWidth = 3f; style = Paint.Style.STROKE }
    private val grid = Paint().apply { color = Theme.FAINT; strokeWidth = 2f }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.DIM; textSize = 28f; typeface = Theme.MONO }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.RED }

    fun show(diff: DoubleArray?, meters: Double?) { data = diff; target = meters; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val l = 10f; val b = h - 40f; val t = 24f; val pw = w - 2 * l
        for (m in 0..3) {
            val x = l + m / 3f * pw
            c.drawLine(x, t, x, b, grid)
            c.drawText("${m}M", min(x + 6, w - 60), h - 8, text)
        }
        val d = data ?: run { c.drawText("CALIBRATE, THEN PING", l + 20, h / 2, text); return }
        val mx = max(d.maxOrNull() ?: 0.0, 1e-9)
        var px = 0f; var py = 0f
        for (i in d.indices) {
            val x = l + (Dsp.binToMeters(i) / Dsp.MAX_RANGE).toFloat() * pw
            val y = b - (d[i] / mx).toFloat() * (b - t)
            if (i > 0) c.drawLine(px, py, x, y, line)
            px = x; py = y
        }
        target?.let {
            val x = l + (it / Dsp.MAX_RANGE).toFloat() * pw
            c.drawCircle(x, t, 12f, dot)
            c.drawLine(x, t, x, b, dot.apply { strokeWidth = 2f })
        }
    }
}

/** Scrolling spectrogram of 17-23 kHz, newest column on the right; red ticks = alerts. */
class WaterfallView(ctx: Context, private val rows: Int) : View(ctx) {
    private val cols = 240
    private val bmp = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(12, 12, 12)) }
    private val px = IntArray(cols * rows)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.DIM; textSize = 26f; typeface = Theme.MONO }
    private val alertCols = ArrayList<Int>()
    private val red = Paint().apply { color = Theme.RED; strokeWidth = 3f }

    fun push(snrDb: DoubleArray, alert: Boolean) {
        bmp.getPixels(px, 0, cols, 0, 0, cols, rows)
        for (r in 0 until rows) System.arraycopy(px, r * cols + 1, px, r * cols, cols - 1)
        val per = snrDb.size.toDouble() / rows
        for (r in 0 until rows) {
            var v = -99.0
            val a = (r * per).toInt(); val e = min(snrDb.size, ((r + 1) * per).toInt().coerceAtLeast(a + 1))
            for (k in a until e) v = max(v, snrDb[k])
            val g = (12 + 228 * ((v - 3) / 35).coerceIn(0.0, 1.0)).toInt()
            px[(rows - 1 - r) * cols + cols - 1] = Color.rgb(g, g, g)
        }
        bmp.setPixels(px, 0, cols, 0, 0, cols, rows)
        for (i in alertCols.indices) alertCols[i] -= 1
        alertCols.removeAll { it < 0 }
        if (alert) alertCols.add(cols - 1)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawBitmap(bmp, null, Rect(76, 0, width, height), null)
        val pw = width - 76f
        for (a in alertCols) { val x = 76 + a / cols.toFloat() * pw; c.drawLine(x, 0f, x, height.toFloat(), red) }
        c.drawText("23K", 0f, 26f, text); c.drawText("20K", 0f, height / 2f + 9, text); c.drawText("17K", 0f, height - 6f, text)
    }
}

/**
 * Radar room map. Each sonar reading is drawn along the direction the phone's bottom
 * edge is facing (from the rotation sensor), building a rough top-down sketch as you
 * turn. North is up. Range 0-2 m.
 */
class RadarView(ctx: Context) : View(ctx) {
    companion object { const val RANGE_M = 2.0 }
    private val aBins = 72; private val rBins = 80
    private val grid = FloatArray(aBins * rBins)
    var heading = 0.0   // radians, direction of the bottom edge, 0 = north, clockwise
        set(v) { field = v; postInvalidate() }
    var readings = 0
        private set

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.FAINT; style = Paint.Style.STROKE; strokeWidth = 2f }
    private val sweep = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.RED; strokeWidth = 4f }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.DIM; textSize = 26f; typeface = Theme.MONO }

    fun clear() { grid.fill(0f); readings = 0; postInvalidate() }

    /** profile = echo strength per sonar bin (index -> metres via Dsp.binToMeters). */
    fun add(headingRad: Double, profile: DoubleArray, blankM: Double) {
        var a = (((headingRad / (2 * Math.PI)) * aBins).toInt() % aBins + aBins) % aBins
        for (r in 0 until rBins) {
            val m0 = r * RANGE_M / rBins; val m1 = (r + 1) * RANGE_M / rBins
            if (m1 <= blankM) continue
            var v = 0.0
            for (i in profile.indices) { val m = Dsp.binToMeters(i); if (m in m0..m1) v = max(v, profile[i]) }
            val idx = a * rBins + r
            grid[idx] = max(grid[idx] * 0.6f, v.toFloat())
        }
        readings++
        postInvalidate()
    }

    override fun onMeasure(w: Int, h: Int) { val s = MeasureSpec.getSize(w); setMeasuredDimension(s, s) }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val R = min(cx, cy) - 30f
        for (k in 1..4) c.drawCircle(cx, cy, R * k / 4, ring)
        c.drawLine(cx - R, cy, cx + R, cy, ring); c.drawLine(cx, cy - R, cx, cy + R, ring)
        c.drawText("N", cx - 8, 24f, text)
        c.drawText("1M", cx + R / 2 + 4, cy - 6, text); c.drawText("2M", cx + R - 40, cy - 6, text)
        var mx = 0f; for (v in grid) mx = max(mx, v)
        if (mx > 0) for (a in 0 until aBins) for (r in 0 until rBins) {
            val v = grid[a * rBins + r] / mx
            if (v < 0.3f) continue
            val ang = (a + 0.5) / aBins * 2 * Math.PI
            val rr = (r + 0.5f) / rBins * R
            val x = cx + (rr * sin(ang)).toFloat(); val y = cy - (rr * cos(ang)).toFloat()
            dot.color = if (v > 0.7f) Theme.RED else Theme.FG
            dot.alpha = (80 + 175 * v).toInt().coerceAtMost(255)
            c.drawCircle(x, y, 5f + 4f * v, dot)
        }
        val x = cx + (R * sin(heading)).toFloat(); val y = cy - (R * cos(heading)).toFloat()
        c.drawLine(cx, cy, x, y, sweep)
        c.drawCircle(cx, cy, 8f, sweep)
    }
}
