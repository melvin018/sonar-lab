package com.melvin.sonarlab

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioRecord
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), SensorEventListener {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var volume = 0.6f
    @Volatile private var keyed = false
    private val baselines = HashMap<Boolean, Dsp.Baseline>()
    private lateinit var key: ByteArray
    private lateinit var glyph: GlyphCtl
    private lateinit var sensors: SensorManager
    @Volatile private var heading = 0.0
    @Volatile private var currentTab = 0
    @Volatile private var calibrating = false
    @Volatile private var saveClips = true
    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    private val panels = ArrayList<View>()
    private val tabs = ArrayList<TextView>()
    private lateinit var dots: DotMatrixView
    private lateinit var sonarStatus: TextView
    private lateinit var echo: EchoView
    private lateinit var liveBtn: Button
    private lateinit var radar: RadarView
    private lateinit var radarBtn: Button
    private lateinit var radarStatus: TextView
    private lateinit var detBtn: Button
    private lateinit var detStatus: TextView
    private lateinit var waterfall: WaterfallView
    private lateinit var alerts: TextView
    private lateinit var emitStatus: TextView
    private lateinit var glyphStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK; window.navigationBarColor = Color.BLACK
        key = loadKey()
        for (k in listOf(false, true)) loadBaseline(k)?.let { baselines[k] = it }
        glyph = GlyphCtl(this)
        sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        setContentView(buildUi())
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onResume() {
        super.onResume()
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        sonarStatus.postDelayed({ updateGlyphStatus() }, 1500)
    }
    override fun onPause() { super.onPause(); stopWorker(); sensors.unregisterListener(this); glyph.off() }
    override fun onDestroy() { glyph.close(); super.onDestroy() }

    private val rot = FloatArray(9); private val ori = FloatArray(3)
    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
            // Picked up or bumped while in Sonar: the empty-room snapshot is no longer valid.
            val a = kotlin.math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
            if (a > 2.5f && currentTab == 0 && !calibrating && baselines.isNotEmpty()) {
                baselines.clear(); baselineFile(false).delete(); baselineFile(true).delete()
                glyph.off()
                runOnUiThread { dots.show("--.--m", false); echo.show(null, null); sonarStatus.text = statusLine("PHONE MOVED · CALIBRATE AGAIN") }
            }
            return
        }
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        SensorManager.getOrientation(rot, ori)
        heading = ori[0] + Math.PI     // azimuth of the top edge; the speaker is on the bottom edge
        if (::radar.isInitialized) radar.heading = heading
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    // ---------------- UI ----------------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun label(s: String, size: Float = 14f, color: Int = Theme.FG) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); typeface = Theme.MONO
        setPadding(0, dp(4), 0, dp(4))
    }
    private fun pill(s: String, filled: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = true; typeface = Theme.MONO; textSize = 13f
        setTextColor(if (filled) Color.BLACK else Theme.FG)
        background = GradientDrawable().apply {
            cornerRadius = dp(40).toFloat()
            if (filled) setColor(Theme.FG) else { setColor(Color.TRANSPARENT); setStroke(dp(1), Theme.FG) }
        }
        stateListAnimator = null
        setOnClickListener { onClick() }
    }
    private fun row(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEach { addView(it, LinearLayout.LayoutParams(0, dp(46), 1f).apply { setMargins(dp(4), dp(6), dp(4), dp(6)) }) }
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun full(v: View, h: Int = dp(46)) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h).apply { setMargins(dp(4), dp(6), dp(4), dp(6)) }

    private fun buildUi(): View {
        val root = column().apply { setBackgroundColor(Theme.BG); setPadding(dp(16), dp(28), dp(16), dp(24)) }
        root.addView(label("SONAR LAB", 28f))
        root.addView(label("ACOUSTIC SENSING · COUNTER-SURVEILLANCE · 17–23 KHZ", 11f, Theme.DIM))

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, dp(8)) }
        listOf("SONAR", "RADAR", "DETECT", "EMIT").forEachIndexed { i, n ->
            val t = label(n, 14f, Theme.DIM).apply { gravity = Gravity.CENTER; setOnClickListener { show(i) } }
            tabs.add(t); tabRow.addView(t, LinearLayout.LayoutParams(0, dp(40), 1f))
        }
        root.addView(tabRow)

        // ---- SONAR ----
        val sonar = column()
        dots = DotMatrixView(this)
        sonar.addView(dots, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(96)))
        sonarStatus = label(statusLine(), 11f, Theme.DIM)
        sonar.addView(sonarStatus)
        echo = EchoView(this)
        sonar.addView(echo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(170)))
        liveBtn = pill("Live", true) { toggleLive() }
        sonar.addView(row(pill("Calibrate") { calibrate() }, pill("Ping") { pingOnce() }, liveBtn))
        sonar.addView(Switch(this).apply {
            text = "KEYED PULSES (HMAC ANTI-SPOOF)"; typeface = Theme.MONO; textSize = 12f; setTextColor(Theme.FG); isChecked = keyed
            setOnCheckedChangeListener { _, c -> keyed = c; stopWorker(); sonarStatus.text = statusLine(); echo.show(null, null); dots.show("--.--m", false) }
        })
        sonar.addView(label("VOLUME", 11f, Theme.DIM))
        sonar.addView(SeekBar(this).apply {
            max = 100; progress = (volume * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { volume = p.coerceAtLeast(5) / 100f }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        glyphStatus = label("", 11f, Theme.DIM)
        sonar.addView(glyphStatus)
        sonar.addView(label("Lay the phone flat, bottom edge facing open space. Calibrate with nothing in front, then move your hand 20–100 cm away. Re-calibrate when you move the phone.", 11f, Theme.DIM))

        // ---- RADAR ----
        val rad = column()
        rad.addView(label("Lay the phone flat, bottom edge facing out. Tap SWEEP, then turn the phone slowly in a full circle (about 30 s). Echoes build a rough top-down sketch. North is up.", 11f, Theme.DIM))
        radar = RadarView(this)
        rad.addView(radar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        radarBtn = pill("Sweep", true) { toggleRadar() }
        rad.addView(row(radarBtn, pill("Clear") { radar.clear(); radarStatus.text = "CLEARED" }))
        radarStatus = label("IDLE", 11f, Theme.DIM)
        rad.addView(radarStatus)

        // ---- DETECT ----
        val det = column()
        detBtn = pill("Start listening", true) { toggleDetector() }
        det.addView(detBtn, full(detBtn))
        val decBtn = pill("Decode FSK · record 10 s") { decodeFsk() }
        det.addView(decBtn, full(decBtn))
        det.addView(Switch(this).apply {
            text = "SAVE CLIPS TO ${Saver.FOLDER} (17–23 KHZ ONLY, NO SPEECH)"; typeface = Theme.MONO; textSize = 11f; setTextColor(Theme.FG); isChecked = saveClips
            setOnCheckedChangeListener { _, c -> saveClips = c }
        })
        detStatus = label("IDLE", 11f, Theme.DIM)
        det.addView(detStatus)
        waterfall = WaterfallView(this, 64)
        det.addView(waterfall, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(170)))
        alerts = label("", 12f)
        det.addView(ScrollView(this).apply { addView(alerts) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(240)))

        // ---- EMIT ----
        val emit = column()
        emit.addView(label("Fires known test signals at YOUR OWN detector (e.g. detector.py / decode_fsk.py on your laptop). Pets can hear 17–23 kHz.", 11f, Theme.DIM))
        listOf("Beacon · 19.5 kHz · 5 s" to "beacon", "FSK test message · 8 s" to "fsk", "Sonar pulses · 5 s" to "sonar").forEach { (n, k) ->
            val b = pill(n) { emit(k) }; emit.addView(b, full(b))
        }
        val stop = pill("Stop", true) { stopWorker(); emitStatus.text = "STOPPED" }
        emit.addView(stop, full(stop))
        emitStatus = label("", 11f, Theme.DIM)
        emit.addView(emitStatus)

        listOf(sonar, rad, det, emit).forEach { panels.add(it); root.addView(it) }
        show(0)
        return ScrollView(this).apply { setBackgroundColor(Theme.BG); addView(root) }
    }

    private fun show(i: Int) {
        stopWorker(); glyph.off(); currentTab = i
        panels.forEachIndexed { k, v -> v.visibility = if (k == i) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { k, t ->
            t.setTextColor(if (k == i) Theme.FG else Theme.DIM)
            t.text = (if (k == i) "● " else "") + listOf("SONAR", "RADAR", "DETECT", "EMIT")[k]
            if (k == i) t.setTextColor(Theme.FG)
        }
        tabs.getOrNull(i)?.let { it.text = it.text.toString() }
    }

    private fun statusLine(extra: String = ""): String {
        val mode = if (keyed) "KEYED" else "PLAIN"
        val cal = if (baselines[keyed] != null) "CALIBRATED" else "NOT CALIBRATED"
        return "$mode · $cal · MIC ${AudioIO.sourceName}" + if (extra.isNotEmpty()) " · $extra" else ""
    }

    private fun updateGlyphStatus() {
        glyphStatus.text = if (glyph.ready) "GLYPH ON · bottom strip = distance, all lights flash on alerts"
        else "GLYPH OFF · to enable, on the PC run: adb shell settings put global nt_glyph_interface_debug_enable 1 (lasts 48 h), then reopen the app"
    }

    // ---------------- workers ----------------
    private fun hasMic(): Boolean {
        val ok = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!ok) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        return ok
    }

    private fun startWorker(body: () -> Unit) {
        stopWorker()
        running = true
        worker = Thread {
            try { body() } catch (e: Exception) {
                runOnUiThread { sonarStatus.text = "ERROR: ${e.message}"; detStatus.text = "ERROR: ${e.message}"; radarStatus.text = "ERROR: ${e.message}" }
            } finally {
                if (worker === Thread.currentThread()) running = false
                runOnUiThread { liveBtn.text = "Live"; detBtn.text = "Start listening"; radarBtn.text = "Sweep" }
            }
        }.apply { start() }
    }

    private fun stopWorker() { running = false; worker?.join(1500); worker = null }

    private var counter = System.currentTimeMillis()
    private fun ref(k: Boolean): DoubleArray = if (k) Dsp.keyedChirp(key, counter++) else Dsp.plainChirp()

    private fun pings(n: Int, k: Boolean, progress: ((Int) -> Unit)? = null): List<Dsp.Response> {
        val out = ArrayList<Dsp.Response>()
        for (i in 0 until n) {
            if (!running) break
            val r = ref(k)
            Dsp.response(AudioIO.pingRecord(this, Dsp.buildTx(r), volume), r)?.let { out.add(it) }
            progress?.invoke(i + 1)
        }
        return out
    }

    private fun calibrate() {
        if (!hasMic()) return
        startWorker {
            val k = keyed
            calibrating = true
            try {
            for (c in 3 downTo 1) {
                if (!running) return@startWorker
                runOnUiThread { dots.show("    $c ", false); sonarStatus.text = "STEP AWAY FROM THE PHONE · $c" }
                Thread.sleep(1000)
            }
            runOnUiThread { dots.show("-----m", false); sonarStatus.text = "CALIBRATING · keep the space in front clear" }
            val rs = pings(16, k) { i -> runOnUiThread { sonarStatus.text = "CALIBRATING $i/16 · keep it clear" } }
            if (rs.size < 8) { runOnUiThread { sonarStatus.text = statusLine("NO ECHO · raise volume") }; return@startWorker }
            val b = Dsp.calibrate(rs); baselines[k] = b; saveBaseline(k, b)
            runOnUiThread { dots.show("--.--m", false); sonarStatus.text = statusLine("BASELINE SAVED") }
            } finally { calibrating = false }
        }
    }

    private fun reading(): Boolean {
        val k = keyed
        val rs = pings(if (k) 8 else 4, k)
        if (rs.isEmpty()) return false
        val b = baselines[k]
        val t = if (b != null) Dsp.findTarget(Dsp.changeProfile(rs, b.mean), b) else Dsp.findTarget(Dsp.changeProfile(rs, null))
        // slowly absorb things that stay still, so the sonar reacts to movement (intrusion-style)
        if (b != null) Dsp.adapt(b, rs, 0.03)
        glyph.distance(t.meters)
        runOnUiThread {
            dots.show(t.meters?.let { String.format(Locale.US, "%.2fm", it) } ?: "--.--m", t.meters != null)
            sonarStatus.text = statusLine(String.format(Locale.US, if (b != null) "SIGNAL %.1fx" else "SNR %.1f", t.snr))
            echo.show(t.diff, t.meters)
        }
        return true
    }

    private fun pingOnce() { if (hasMic()) startWorker { if (!reading()) runOnUiThread { sonarStatus.text = statusLine("NO ECHO · raise volume") } } }

    private fun toggleLive() {
        if (running) { stopWorker(); glyph.off(); return }
        if (!hasMic()) return
        startWorker {
            runOnUiThread { liveBtn.text = "Stop" }
            while (running) if (!reading()) Thread.sleep(200)
        }
    }

    /** Radar: subtract what every direction has in common (the phone's own ringing, the table). */
    private fun toggleRadar() {
        if (running) { stopWorker(); return }
        if (!hasMic()) return
        startWorker {
            runOnUiThread { radarBtn.text = "Stop" }
            val n = Dsp.profileLen(); val mr = DoubleArray(n); val mi = DoubleArray(n); val nz = DoubleArray(n); var cnt = 0
            while (running) {
                val h = heading
                val rs = pings(2, keyed)
                if (rs.isEmpty()) continue
                // what every direction has in common (phone ringing, table) = running mean;
                // how much each range normally wobbles = running noise
                val prof = Dsp.changeProfile(rs, Dsp.Response(mr.copyOf(), mi.copyOf()))
                for (r in rs) {
                    val w = 1.0 / minOf(++cnt, 40)
                    for (i in 0 until n) { mr[i] += (r.re[i] - mr[i]) * w; mi[i] += (r.im[i] - mi[i]) * w }
                }
                for (i in 0 until n) nz[i] = if (cnt <= 2) prof[i] else 0.95 * nz[i] + 0.05 * prof[i]
                if (cnt < 6) continue
                // keep only echoes that clearly stand out from their range's normal wobble
                val med = nz.sorted()[n / 2] + 1e-9
                val clean = DoubleArray(n) { i -> maxOf(0.0, prof[i] / (nz[i] + 0.25 * med) - 2.0) }
                radar.add(h, clean, Dsp.BLANK_M)
                val deg = ((Math.toDegrees(h) % 360) + 360) % 360
                runOnUiThread { radarStatus.text = String.format(Locale.US, "SWEEPING · HEADING %03.0f° · %d READINGS · keep turning slowly", deg, radar.readings) }
            }
        }
    }

    private fun toggleDetector() {
        if (running) { stopWorker(); detStatus.text = "STOPPED"; return }
        if (!hasMic()) return
        startWorker {
            runOnUiThread { detBtn.text = "Stop"; detStatus.text = "LEARNING ROOM NOISE (1 s) · don't touch the phone" }
            val det = Detector()
            val rec = AudioIO.newRecorder(this, Detector.BLOCK * 4)
            val buf = FloatArray(Detector.BLOCK)
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
            val ring = DoubleArray(Dsp.FS * 6); var ringPos = 0; var filled = 0
            var t = 0.0
            try {
                rec.startRecording()
                while (running) {
                    var got = 0
                    while (got < Detector.BLOCK && running) {
                        val n = rec.read(buf, got, Detector.BLOCK - got, AudioRecord.READ_BLOCKING)
                        if (n <= 0) break
                        got += n
                    }
                    if (got < Detector.BLOCK) break
                    for (v in buf) { ring[ringPos] = v.toDouble(); ringPos = (ringPos + 1) % ring.size }
                    filled = minOf(ring.size, filled + Detector.BLOCK)
                    val events = det.process(DoubleArray(Detector.BLOCK) { buf[it].toDouble() }, t)
                    t += Detector.BLOCK.toDouble() / Dsp.FS
                    if (events.isNotEmpty()) {
                        glyph.alert()
                        if (saveClips) {
                            val clip = DoubleArray(filled) { ring[(ringPos - filled + it + ring.size) % ring.size] }
                            val e = events[0]
                            val name = "alert_${stamp.format(Date())}_${e.type}" + (if (e.freqs.isNotEmpty()) "_${e.freqs[0]}Hz" else "") + ".wav"
                            Thread {
                                val ok = Saver.saveBandLimitedWav(this, name, clip)
                                runOnUiThread { alerts.text = (if (ok) "   saved ${Saver.FOLDER}/$name\n" else "   (clip not saved)\n") + alerts.text }
                            }.start()
                        }
                    }
                    val learning = det.learning(); val snr = det.lastSnr.copyOf()
                    runOnUiThread {
                        if (!learning) {
                            waterfall.push(snr, events.isNotEmpty())
                            detStatus.text = "LISTENING ON 17–23 KHZ · MIC ${AudioIO.sourceName}"
                        }
                        for (e in events) {
                            val f = if (e.freqs.isEmpty()) "" else " · " + e.freqs.joinToString { String.format(Locale.US, "%.1f kHz", it / 1000.0) }
                            alerts.text = "[${fmt.format(Date())}] ${e.label}$f\n   ${e.mitre}\n" + alerts.text
                        }
                    }
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
        }
    }

    /** Records 10 s, decodes, and (if enabled) saves a 17-23 kHz-only copy. */
    private fun decodeFsk() {
        if (!hasMic()) return
        startWorker {
            val total = Dsp.FS * 10
            val rec = AudioIO.newRecorder(this, Detector.BLOCK * 4)
            val buf = FloatArray(total)
            runOnUiThread { detStatus.text = "RECORDING 10 s · start the FSK transmission now" }
            try {
                rec.startRecording()
                var got = 0
                while (got < total && running) {
                    val n = rec.read(buf, got, minOf(4096, total - got), AudioRecord.READ_BLOCKING)
                    if (n <= 0) break
                    got += n
                }
            } finally { try { rec.stop() } catch (_: Exception) {}; rec.release() }
            if (!running) return@startWorker
            runOnUiThread { detStatus.text = "DECODING…" }
            val audio = DoubleArray(total) { buf[it].toDouble() }
            val r = FskDecoder.decode(audio)
            val saved = if (saveClips) "fsk_${stamp.format(Date())}" + (if (r.ok) "_decoded" else "_nodecode") + ".wav" else null
            val savedOk = saved != null && Saver.saveBandLimitedWav(this, saved, audio)
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
            runOnUiThread {
                if (savedOk) alerts.text = "   saved ${Saver.FOLDER}/$saved\n" + alerts.text
                if (r.ok) {
                    glyph.alert()
                    detStatus.text = "DECODED"
                    alerts.text = String.format(Locale.US, "[%s] DECODED: %s\n   tones %.0f / %.0f Hz · %.1f baud\n", fmt.format(Date()), r.text, r.f0, r.f1, r.baud) + alerts.text
                } else {
                    detStatus.text = "NOTHING DECODED"
                    alerts.text = "[${fmt.format(Date())}] Decode failed: ${r.why}\n" + alerts.text
                }
            }
        }
    }

    private fun emit(kind: String) {
        startWorker {
            val sig = when (kind) { "beacon" -> Dsp.tone(19_500.0, 5.0); "fsk" -> Dsp.fsk(8.0); else -> Dsp.sonarPulses(5.0) }
            runOnUiThread { emitStatus.text = "EMITTING ${kind.uppercase()}…" }
            AudioIO.playBlocking(sig, volume) { !running }
            runOnUiThread { emitStatus.text = "DONE" }
        }
    }

    // ---------------- storage ----------------
    private fun loadKey(): ByteArray {
        val f = File(filesDir, "sonar.key")
        if (f.exists() && f.length() >= 16) return f.readBytes()
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        f.writeBytes(k)
        return k
    }

    private fun baselineFile(k: Boolean) = File(filesDir, if (k) "baseline3_keyed.bin" else "baseline3_plain.bin")
    private fun saveBaseline(k: Boolean, b: Dsp.Baseline) = DataOutputStream(baselineFile(k).outputStream()).use { o ->
        o.writeInt(b.noise.size)
        b.mean.re.forEach { o.writeDouble(it) }; b.mean.im.forEach { o.writeDouble(it) }; b.noise.forEach { o.writeDouble(it) }
    }
    private fun loadBaseline(k: Boolean): Dsp.Baseline? = try {
        DataInputStream(baselineFile(k).inputStream()).use { i ->
            val n = i.readInt()
            if (n != Dsp.profileLen()) null
            else Dsp.Baseline(Dsp.Response(DoubleArray(n) { i.readDouble() }, DoubleArray(n) { i.readDouble() }), DoubleArray(n) { i.readDouble() })
        }
    } catch (_: Exception) { null }
}
