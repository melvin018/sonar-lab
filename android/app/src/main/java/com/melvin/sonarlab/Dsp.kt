package com.melvin.sonarlab

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Pure-Kotlin signal processing (no Android classes) so it can be unit-tested on a PC. */
object Dsp {
    const val FS = 48_000
    const val C = 343.0
    const val BAND_LO = 17_000.0
    const val BAND_HI = 23_000.0
    const val LISTEN_S = 0.05
    const val MAX_RANGE = 3.0
    const val BLANK_M = 0.25
    var EPS = 0.001

    // ---------- waveforms ----------
    fun fade(x: DoubleArray, ms: Double): DoubleArray {
        val n = max(1, min(x.size / 2, (FS * ms / 1000).toInt()))
        val y = x.copyOf()
        for (i in 0 until n) {
            val w = 0.5 - 0.5 * cos(PI * i / max(1, n - 1))
            y[i] *= w
            y[x.size - 1 - i] *= w
        }
        return y
    }

    fun sweep(f0: Double, f1: Double, dur: Double): DoubleArray {
        val n = (FS * dur).toInt()
        val t1 = (n - 1).toDouble() / FS
        return DoubleArray(n) {
            val t = it.toDouble() / FS
            cos(2 * PI * (f0 * t + (f1 - f0) / (2 * t1) * t * t))
        }
    }

    fun plainChirp(): DoubleArray = fade(sweep(18_000.0, 22_000.0, 0.010), 0.5)

    /** 32 x 1 ms segments; HMAC-SHA256(key, counter) picks sub-band, direction, polarity. */
    fun keyedChirp(key: ByteArray, counter: Long): DoubleArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val msg = ByteArray(8) { i -> (counter ushr (56 - 8 * i)).toByte() }
        val d = mac.doFinal(msg)
        fun bit(i: Int) = (d[i / 8].toInt() shr (7 - i % 8)) and 1
        val out = ArrayList<Double>(32 * 48)
        for (s in 0 until 32) {
            val lo = 18_000.0 + (bit(4 * s) * 2 + bit(4 * s + 1)) * 1000
            var seg = if (bit(4 * s + 2) == 1) sweep(lo, lo + 1000, 0.001) else sweep(lo + 1000, lo, 0.001)
            if (bit(4 * s + 3) == 0) seg = DoubleArray(seg.size) { -seg[it] }
            fade(seg, 0.1).forEach { out.add(it) }
        }
        return out.toDoubleArray()
    }

    fun buildTx(ref: DoubleArray): DoubleArray = ref.copyOf(ref.size + (FS * LISTEN_S).toInt())

    // ---------- FFT ----------
    fun nextPow2(n: Int): Int { var p = 1; while (p < n) p = p shl 1; return p }

    fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * (if (inverse) 1 else -1)
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = re[i + k]; val ai = im[i + k]
                    val br = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val bi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ar + br; im[i + k] = ai + bi
                    re[i + k + len / 2] = ar - br; im[i + k + len / 2] = ai - bi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr; cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }

    /** Complex response, normalised so the direct speaker->mic path = 1 at index 0. */
    class Response(val re: DoubleArray, val im: DoubleArray) {
        fun mag() = DoubleArray(re.size) { hypot(re[it], im[it]) }
    }

    /**
     * Channel estimate by band-limited Wiener deconvolution: H = X·R* / (|R|² + eps),
     * keeping only positive 17-23 kHz bins (analytic signal). Unlike a plain matched
     * filter, the result no longer depends on which pulse was sent, so keyed pulses
     * leave no code-dependent sidelobes, and the room can be subtracted coherently.
     */
    fun response(rec: DoubleArray, ref: DoubleArray): Response? {
        val m = rec.size - ref.size + 1
        if (m <= 0) return null
        val n = nextPow2(rec.size + ref.size)
        val xr = rec.copyOf(n); val xi = DoubleArray(n)
        val rr = ref.copyOf(n); val ri = DoubleArray(n)
        fft(xr, xi, false); fft(rr, ri, false)
        // Fixed 18-22 kHz Hann window: every pulse, plain or keyed, yields the SAME
        // effective filter, so per-ping code differences can't leave residue.
        val lo = ceil(18_000.0 * n / FS).toInt(); val hi = min(floor(22_000.0 * n / FS).toInt(), n / 2 - 1)
        var pm = 0.0
        for (k in lo..hi) pm += rr[k] * rr[k] + ri[k] * ri[k]
        val eps = EPS * pm / (hi - lo + 1) + 1e-12
        val yr = DoubleArray(n); val yi = DoubleArray(n)
        for (k in lo..hi) {
            val p2 = rr[k] * rr[k] + ri[k] * ri[k]
            val win = 0.5 - 0.5 * cos(2 * PI * (k - lo) / (hi - lo))
            val g = 2 * win / (p2 + eps)
            yr[k] = (xr[k] * rr[k] + xi[k] * ri[k]) * g
            yi[k] = (xi[k] * rr[k] - xr[k] * ri[k]) * g
        }
        val zr = yr.copyOf(); val zi = yi.copyOf()          // keep the spectrum for the fine shift
        fft(yr, yi, true)
        var d = 0; var best = -1.0
        for (i in 0 until m) { val v = yr[i] * yr[i] + yi[i] * yi[i]; if (v > best) { best = v; d = i } }
        if (best <= 1e-18) return null
        // Sub-sample timing: Android's speaker and mic clocks drift by fractions of a sample
        // between pings. Find the direct path's exact (fractional) arrival and shift it to 0,
        // so the strong close-range echoes line up with the calibration every time.
        val a = hypot(yr[max(0, d - 1)], yi[max(0, d - 1)]); val b = hypot(yr[d], yi[d]); val c = hypot(yr[d + 1], yi[d + 1])
        val den2 = a - 2 * b + c
        val tau = d + if (abs(den2) > 1e-12) (0.5 * (a - c) / den2).coerceIn(-0.5, 0.5) else 0.0
        for (k in 0 until n) {
            if (zr[k] == 0.0 && zi[k] == 0.0) continue
            val ph = 2 * PI * k * tau / n
            val cr = cos(ph); val ci = sin(ph)
            val r0 = zr[k] * cr - zi[k] * ci; val i0 = zr[k] * ci + zi[k] * cr
            zr[k] = r0; zi[k] = i0
        }
        fft(zr, zi, true)
        val dr = zr[0]; val di = zi[0]; val dd = dr * dr + di * di
        if (dd <= 1e-18) return null
        val len = profileLen()
        val gr = DoubleArray(len); val gi = DoubleArray(len)
        for (i in 0 until len) if (i < n / 2) {
            val p = zr[i]; val q = zi[i]
            gr[i] = (p * dr + q * di) / dd; gi[i] = (q * dr - p * di) / dd
        }
        return Response(gr, gi)
    }

    fun profileLen() = (2 * MAX_RANGE / C * FS).toInt()
    fun binToMeters(i: Int) = i.toDouble() / FS * C / 2

    /** Empty room: mean response, plus how much each range normally wobbles between pings. */
    class Baseline(val mean: Response, val noise: DoubleArray)

    fun calibrate(rs: List<Response>): Baseline {
        // Per-range MEDIAN (real and imaginary parts separately), so a few pings disturbed
        // by a hand that was still near the phone can't skew the empty-room snapshot.
        val n = profileLen(); val mr = DoubleArray(n); val mi = DoubleArray(n)
        val col = DoubleArray(rs.size)
        for (i in 0 until n) {
            for (k in rs.indices) col[k] = rs[k].re[i]; col.sort(); mr[i] = col[rs.size / 2]
            for (k in rs.indices) col[k] = rs[k].im[i]; col.sort(); mi[i] = col[rs.size / 2]
        }
        val mean = Response(mr, mi)
        val noise = DoubleArray(n)
        for (i in 0 until n) {
            for (k in rs.indices) col[k] = hypot(rs[k].re[i] - mr[i], rs[k].im[i] - mi[i])
            col.sort(); noise[i] = 1.25 * col[rs.size / 2]
        }
        // smooth over ~2 cm so one lucky bin can't hide a target
        val w = 6
        val sm = DoubleArray(n) { i -> var mx = 0.0; for (k in max(0, i - w)..min(n - 1, i + w)) mx = max(mx, noise[k]); mx }
        return Baseline(mean, sm)
    }

    /** Let the background slowly absorb whatever stays still (alpha per reading). */
    fun adapt(b: Baseline, rs: List<Response>, alpha: Double) {
        val n = profileLen()
        for (i in 0 until n) {
            var r = 0.0; var q = 0.0
            for (x in rs) { r += x.re[i]; q += x.im[i] }
            r /= rs.size; q /= rs.size
            b.mean.re[i] += alpha * (r - b.mean.re[i]); b.mean.im[i] += alpha * (q - b.mean.im[i])
        }
    }

    /** Mean of the calibration responses (complex): the empty room. */
    fun averageResponse(rs: List<Response>): Response {
        val n = profileLen(); val re = DoubleArray(n); val im = DoubleArray(n)
        for (r in rs) for (i in 0 until n) { re[i] += r.re[i] / rs.size; im[i] += r.im[i] / rs.size }
        return Response(re, im)
    }

    /** What changed vs the empty room: |g - g_base|, averaged over pings. */
    fun changeProfile(rs: List<Response>, base: Response?): DoubleArray {
        val n = profileLen(); val out = DoubleArray(n)
        for (r in rs) for (i in 0 until n) {
            val a = r.re[i] - (base?.re?.get(i) ?: 0.0); val b = r.im[i] - (base?.im?.get(i) ?: 0.0)
            out[i] += hypot(a, b) / rs.size
        }
        return out
    }

    data class Target(val meters: Double?, val snr: Double, val diff: DoubleArray)

    /**
     * With a calibration noise profile: report the range where the change most exceeds
     * that range's normal ping-to-ping wobble (a per-range CFAR test).
     */
    fun findTarget(change: DoubleArray, base: Baseline, minRatio: Double = 3.0, minLevel: Double = 0.004, blankM: Double = BLANK_M): Target {
        val blank = (2 * blankM / C * FS).toInt()
        val floorAll = base.noise.drop(blank).sorted().let { it[it.size / 2] } + 1e-9
        val diff = DoubleArray(change.size) { if (it < blank) 0.0 else max(0.0, change[it] - base.noise[it]) }
        var best = -1; var bestR = 0.0
        for (i in blank until change.size) {
            val r = change[i] / (base.noise[i] + 0.25 * floorAll)
            if (r > bestR && diff[i] >= minLevel) { bestR = r; best = i }
        }
        val ok = best >= 0 && bestR >= minRatio
        if (!ok) return Target(null, bestR, diff)
        // detection by ratio, but report where that echo is strongest (its true arrival)
        val win = (2 * 0.15 / C * FS).toInt()
        var peak = best
        for (i in max(blank, best - win)..min(change.size - 1, best + win)) if (change[i] > change[peak]) peak = i
        return Target(binToMeters(peak), bestR, diff)
    }

    fun findTarget(change: DoubleArray, minSnr: Double = 6.0, minLevel: Double = 0.004, blankM: Double = BLANK_M): Target {
        val blank = (2 * blankM / C * FS).toInt()
        val tail = change.drop(blank).sorted()
        val med = tail.getOrNull(tail.size / 2) ?: 0.0
        val sigma = 1.4826 * (tail.map { abs(it - med) }.sorted().getOrNull(tail.size / 2) ?: 0.0) + 1e-9
        val diff = DoubleArray(change.size) { if (it < blank) 0.0 else max(0.0, change[it] - med) }
        var best = blank
        for (i in blank until diff.size) if (diff[i] > diff[best]) best = i
        val snr = diff[best] / sigma
        val ok = snr >= minSnr && diff[best] >= minLevel
        return Target(if (ok) binToMeters(best) else null, snr, diff)
    }

    /** Zero everything outside 17-23 kHz (removes speech before anything is saved). */
    fun bandpass(x: DoubleArray): DoubleArray {
        val n = nextPow2(x.size)
        val re = x.copyOf(n); val im = DoubleArray(n)
        fft(re, im, false)
        val lo = ceil(BAND_LO * n / FS).toInt(); val hi = floor(BAND_HI * n / FS).toInt()
        for (k in 0 until n) {
            val kk = if (k <= n / 2) k else n - k
            if (kk < lo || kk > hi) { re[k] = 0.0; im[k] = 0.0 }
        }
        fft(re, im, true)
        return re.copyOf(x.size)
    }

    // ---------- test-signal emitter ----------
    fun tone(freq: Double, secs: Double): DoubleArray =
        fade(DoubleArray((FS * secs).toInt()) { sin(2 * PI * freq * it / FS) }, 20.0)

    fun fsk(secs: Double, f0: Double = 18_500.0, f1: Double = 20_500.0, baud: Double = 25.0): DoubleArray {
        val bits = ArrayList<Int>()
        repeat(8) { bits.add(1); bits.add(0) }
        for (ch in "SONARLAB-TEST-0000") for (b in 7 downTo 0) bits.add((ch.code shr b) and 1)
        val total = (FS * secs).toInt(); val n = (FS / baud).toInt()
        val out = DoubleArray(total); var phase = 0.0; var pos = 0
        while (pos < total) for (b in bits) {
            val f = if (b == 1) f1 else f0
            for (i in 0 until n) { if (pos >= total) break; out[pos++] = sin(phase + 2 * PI * f * i / FS) }
            phase += 2 * PI * f * n / FS
            if (pos >= total) break
        }
        return fade(out, 20.0)
    }

    fun sonarPulses(secs: Double, interval: Double = 0.25): DoubleArray {
        val sig = DoubleArray((FS * secs).toInt()); val c = plainChirp()
        var i = 0
        while (i + c.size < sig.size) { for (k in c.indices) sig[i + k] += c[k]; i += (FS * interval).toInt() }
        return sig
    }
}

/** Acoustic IDS: steady tone -> beacon, 2+ alternating tones -> FSK data, pulsed broadband -> sonar. */
class Detector(private val snrDb: Double = 15.0, private val cooldownS: Double = 5.0) {
    companion object {
        const val BLOCK = 4096
        const val WINDOW = 24
        const val LEARN_FRAMES = 12
        const val MIN_FRAMES = 8
        const val FLOOR_MIN = 1e-5
    }

    data class Event(val t: Double, val type: String, val freqs: List<Int>, val snr: Double) {
        val label get() = when (type) {
            "tone_beacon" -> "Ultrasonic tone (possible beacon)"
            "steady_tone" -> "Constant tone 10 s+ (likely electronics)"
            "fsk_data_like" -> "FSK data (possible exfil)"
            else -> "Active sonar"
        }
        val mitre get() = when (type) {
            "fsk_data_like" -> "T1011 Exfiltration Over Other Network Medium (closest fit)"
            "tone_beacon" -> "Cross-device tracking (privacy threat)"
            "steady_tone" -> "Usually coil whine from chargers/amps; move the phone to find the source"
            else -> "Reconnaissance / sensing"
        }
    }

    private val binHz = Dsp.FS.toDouble() / BLOCK
    private val lo = ceil(Dsp.BAND_LO / binHz).toInt()
    private val hi = floor(Dsp.BAND_HI / binHz).toInt()
    val nBins = hi - lo + 1
    private val win = DoubleArray(BLOCK) { 0.5 - 0.5 * cos(2 * PI * it / (BLOCK - 1)) }
    private var floorP: DoubleArray? = null
    private val learn = ArrayList<DoubleArray>()
    private var frames = 0
    private val peaks = ArrayDeque<List<Int>>()
    private val bursts = ArrayDeque<Boolean>()
    private val last = HashMap<String, Double>()
    private var toneFreq: Int? = null
    private var toneFrames = 0
    private val steadyFrames = (10.0 * Dsp.FS / BLOCK).toInt()
    private val steadySeen = ArrayList<Int>()
    /** Latest per-bin SNR (dB) across 17-23 kHz, for the waterfall display. */
    var lastSnr: DoubleArray = DoubleArray(nBins)
        private set

    fun learning() = frames <= LEARN_FRAMES

    private fun medianFilter(x: DoubleArray, size: Int): DoubleArray {
        val h = size / 2
        return DoubleArray(x.size) { i ->
            val w = DoubleArray(size) { j -> x[(i - h + j).coerceIn(0, x.size - 1)] }
            w.sort(); w[h]
        }
    }

    fun process(block: DoubleArray, t: Double): List<Event> {
        val re = DoubleArray(BLOCK) { block[it] * win[it] }; val im = DoubleArray(BLOCK)
        Dsp.fft(re, im, false)
        val band = DoubleArray(nBins) { re[lo + it] * re[lo + it] + im[lo + it] * im[lo + it] + 1e-20 }
        frames++
        if (frames <= LEARN_FRAMES) {
            learn.add(medianFilter(band, 91))
            if (frames == LEARN_FRAMES) floorP = DoubleArray(nBins) { k ->
                val v = learn.map { it[k] }.sorted(); max(v[v.size / 2], FLOOR_MIN)
            }
            return emptyList()
        }
        val fl = floorP!!
        val snr = DoubleArray(nBins) { 10 * log10(band[it] / fl[it]) }
        lastSnr = snr
        val excess = DoubleArray(nBins) { max(0.0, band[it] - fl[it]) }
        val top = excess.indices.sortedByDescending { excess[it] }.take(3)
        val near = BooleanArray(nBins)
        for (i in top) for (k in max(0, i - 10)..min(nBins - 1, i + 10)) near[k] = true
        val tot = excess.sum() + 1e-20
        val conc = excess.indices.filter { near[it] }.sumOf { excess[it] } / tot
        val broadband = snr.count { it > snrDb / 2 }.toDouble() / nBins > 0.3 && conc < 0.5

        val freqs = ArrayList<Int>()
        if (!broadband) {
            val dist = max(1, (200 / binHz).toInt())
            val cand = (1 until nBins - 1).filter { snr[it] >= snrDb && snr[it] >= snr[it - 1] && snr[it] >= snr[it + 1] }
                .sortedByDescending { snr[it] }
            val kept = ArrayList<Int>()
            for (c in cand) if (kept.none { abs(it - c) < dist }) kept.add(c)
            for (k in kept.take(3)) freqs.add(((lo + k) * binHz / 50).roundToInt() * 50)
        }
        peaks.addLast(freqs); if (peaks.size > WINDOW) peaks.removeFirst()
        bursts.addLast(broadband); if (bursts.size > WINDOW) bursts.removeFirst()
        for (k in 0 until nBins) if (snr[k] <= snrDb && !broadband) fl[k] = max(0.98 * fl[k] + 0.02 * band[k], FLOOR_MIN)
        // how long has the same single tone been on, uninterrupted?
        val tf = toneFreq
        if (tf != null && freqs.any { abs(it - tf) <= 100 }) toneFrames++
        else if (freqs.size == 1) { toneFreq = freqs[0]; toneFrames = 1 }
        else { toneFreq = null; toneFrames = 0 }
        if (peaks.size < MIN_FRAMES) return emptyList()
        return classify(t, snr.max())
    }

    private fun clusters(): Map<Int, Int> {
        val counts = LinkedHashMap<Int, Int>()
        for (fr in peaks) for (f in fr.toSet()) {
            val key = counts.keys.firstOrNull { abs(it - f) <= 100 } ?: f
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts.filterValues { it >= 3 }
    }

    private fun classify(t: Double, peakSnr: Double): List<Event> {
        val ev = ArrayList<Event>()
        // Sonar = at least 4 pulses at a steady rhythm. A single tap, a set-down
        // or a crinkle is one or two irregular bursts and doesn't qualify.
        val b = bursts.toList()
        val onsets = b.indices.filter { b[it] && (it == 0 || !b[it - 1]) }
        val gaps = onsets.zipWithNext { a, c -> (c - a).toDouble() }
        val regular = gaps.size >= 3 && gaps.average() >= 2.0 && run {
            val m = gaps.average(); kotlin.math.sqrt(gaps.sumOf { (it - m) * (it - m) } / gaps.size) / m < 0.35
        }
        if (regular) ev.add(Event(t, "active_sonar", emptyList(), peakSnr))
        else {
            val cl = clusters()
            if (cl.size >= 2) ev.add(Event(t, "fsk_data_like", cl.keys.sorted(), peakSnr))
            else if (cl.size == 1 && cl.values.first() >= 8) {   // ~0.7 s of one tone, so FSK's 2nd tone has had time to show
                val f0 = cl.keys.first(); val recent = peaks.toList().takeLast(3)
                if (recent.size == 3 && recent.all { fr -> fr.any { abs(it - f0) <= 100 } })
                    ev.add(Event(t, "tone_beacon", listOf(f0), peakSnr))
            }
        }
        if (toneFrames == steadyFrames) toneFreq?.let { steadySeen.add(it); ev.add(Event(t, "steady_tone", listOf(it), peakSnr)) }
        ev.removeAll { e -> e.type == "tone_beacon" && steadySeen.any { f -> abs(f - e.freqs[0]) <= 100 } }
        return ev.filter { e ->
            val ok = t - (last[e.type] ?: -1e9) >= cooldownS
            if (ok) last[e.type] = t
            ok
        }
    }
}
