package com.melvin.sonarlab

import android.content.ComponentName
import android.content.Context
import com.nothing.ketchum.Common
import com.nothing.ketchum.Glyph
import com.nothing.ketchum.GlyphManager

/**
 * Glyph lights on the back of the Phone (1):
 *  - D strip (the bottom bar) fills up as an object gets closer
 *  - all Glyphs flash when the detector raises an alert
 * Needs Glyph debug mode:  adb shell settings put global nt_glyph_interface_debug_enable 1
 * (Nothing turns it off again after 48 hours.) Silently does nothing on other phones.
 */
class GlyphCtl(ctx: Context) {
    @Volatile var ready = false
        private set
    private var gm: GlyphManager? = null
    private var lastProgress = -100

    init {
        try {
            val m = GlyphManager.getInstance(ctx.applicationContext)
            gm = m
            m.init(object : GlyphManager.Callback {
                override fun onServiceConnected(name: ComponentName?) {
                    try {
                        if (Common.is20111()) m.register(Glyph.DEVICE_20111) else m.register()
                        m.openSession()
                        ready = true
                    } catch (_: Throwable) { ready = false }
                }
                override fun onServiceDisconnected(name: ComponentName?) { ready = false }
            })
        } catch (_: Throwable) { gm = null }
    }

    /** null = nothing in range (lights off). */
    fun distance(meters: Double?) {
        val m = gm ?: return
        if (!ready) return
        try {
            if (meters == null) {
                if (lastProgress != -1) { m.turnOff(); lastProgress = -1 }
                return
            }
            val p = ((1 - meters.coerceIn(0.0, 2.0) / 2.0) * 100).toInt().coerceIn(5, 100)
            if (kotlin.math.abs(p - lastProgress) < 5) return
            m.displayProgress(m.glyphFrameBuilder.buildChannelD().build(), p)
            lastProgress = p
        } catch (_: Throwable) {}
    }

    fun alert() {
        val m = gm ?: return
        if (!ready) return
        try {
            val f = m.glyphFrameBuilder.buildChannelA().buildChannelB().buildChannelC().buildChannelE()
                .buildPeriod(300).buildCycles(4).buildInterval(60).build()
            m.animate(f)
            lastProgress = -100
        } catch (_: Throwable) {}
    }

    fun off() { try { gm?.turnOff() } catch (_: Throwable) {}; lastProgress = -100 }

    fun close() {
        try { gm?.closeSession() } catch (_: Throwable) {}
        try { gm?.unInit() } catch (_: Throwable) {}
        ready = false
    }
}
