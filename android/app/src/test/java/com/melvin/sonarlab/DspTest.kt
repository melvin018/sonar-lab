package com.melvin.sonarlab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp

/**
 * Simulated room. Unlike v0.1's tests, the "speaker" now smears every pulse with a
 * 2 ms resonant ring, which is what broke keyed mode on the real Phone (1).
 */
class DspTest {
    private val key = ByteArray(32) { (it * 7 + 3).toByte() }
    private val speaker = DoubleArray(96) { exp(-it / 38.0) * cos(2 * PI * 19_500.0 * it / Dsp.FS) }

    private fun conv(x: DoubleArray, h: DoubleArray): DoubleArray {
        val y = DoubleArray(x.size + h.size - 1)
        for (i in x.indices) if (x[i] != 0.0) for (j in h.indices) y[i + j] += x[i] * h[j]
        return y
    }

    /** Shift a signal by a fractional number of samples (FFT phase ramp). */
    private fun fracDelay(x: DoubleArray, d: Double): DoubleArray {
        val n = Dsp.nextPow2(x.size * 2); val re = x.copyOf(n); val im = DoubleArray(n)
        Dsp.fft(re, im, false)
        for (k in 0 until n) {
            val f = if (k <= n / 2) k.toDouble() else (k - n).toDouble()
            val ph = -2 * PI * f * d / n; val c = cos(ph); val s = kotlin.math.sin(ph)
            val r0 = re[k] * c - im[k] * s; im[k] = re[k] * s + im[k] * c; re[k] = r0
        }
        Dsp.fft(re, im, true)
        return re.copyOf(x.size)
    }

    private fun simRec(tx: DoubleArray, dist: Double?, spoof: Boolean, seed: Long, hand: Double? = null): DoubleArray {
        val rng = Random(seed)
        val lat = 300
        val out = conv(tx, speaker)
        val rec = DoubleArray(tx.size + lat + 6000)
        fun add(sig: DoubleArray, delayS: Double, amp: Double) {
            val d = lat + Math.round(delayS * Dsp.FS).toInt()
            for (i in sig.indices) if (d + i < rec.size) rec[d + i] += amp * sig[i]
        }
        add(out, 0.0, 1.0)
        add(out, 2 * 1.9 / Dsp.C, 0.03)
        add(out, 2 * 2.6 / Dsp.C, 0.02)
        add(out, 2 * 0.18 / Dsp.C, 0.25)            // strong close reflector (keyboard tray / table edge)
        if (dist != null) add(out, 2 * dist / Dsp.C, 0.08)
        if (hand != null) add(out, 2 * hand / Dsp.C, 0.15)   // hand still near the phone
        if (spoof) add(conv(Dsp.plainChirp(), speaker), 2 * 0.35 / Dsp.C, 0.25)   // attacker's own speaker
        // real phones: speaker/mic timing wobbles by a fraction of a sample, and level by a few %
        val jittered = fracDelay(rec, rng.nextDouble() - 0.5)
        val g = 1 + 0.03 * rng.nextGaussian()
        for (i in jittered.indices) jittered[i] = jittered[i] * g + rng.nextGaussian() * 0.01 + 0.2 * Math.sin(2 * Math.PI * 220 * i / Dsp.FS)
        return jittered
    }

    private fun responses(keyed: Boolean, dist: Double?, spoof: Boolean, n: Int, seed: Long) = List(n) { k ->
        val ref = if (keyed) Dsp.keyedChirp(key, 1000L + k + seed * 100) else Dsp.plainChirp()
        Dsp.response(simRec(Dsp.buildTx(ref), dist, spoof, seed * 31 + k), ref)!!
    }

    private fun reading(keyed: Boolean, dist: Double?, spoof: Boolean): Double? {
        val base = Dsp.calibrate(responses(keyed, null, false, 16, 1))
        return Dsp.findTarget(Dsp.changeProfile(responses(keyed, dist, spoof, if (keyed) 8 else 4, 7), base.mean), base).meters
    }

    /** v0.3 bug on the real phone: the user was still near / walking away during the first calibration pings. */
    @Test fun handDuringCalibrationIsIgnored() {
        for (keyed in listOf(false, true)) {
            val cal = List(16) { k ->
                val ref = if (keyed) Dsp.keyedChirp(key, 2000L + k) else Dsp.plainChirp()
                Dsp.response(simRec(Dsp.buildTx(ref), null, false, 900L + k, hand = if (k < 5) 0.30 + 0.05 * k else null), ref)!!
            }
            val base = Dsp.calibrate(cal)
            val t = Dsp.findTarget(Dsp.changeProfile(responses(keyed, null, false, if (keyed) 8 else 4, 7), base.mean), base)
            assertNull("keyed=$keyed", t.meters)
        }
    }

    @Test fun plainRanges() { for (d in listOf(0.3, 0.4, 0.8, 1.5)) assertEquals(d, reading(false, d, false)!!, 0.03) }
    @Test fun keyedRanges() { for (d in listOf(0.3, 0.8, 1.5)) assertEquals(d, reading(true, d, false)!!, 0.03) }
    @Test fun spoofFoolsPlain() { assertEquals(0.35, reading(false, 0.8, true)!!, 0.05) }
    @Test fun spoofRejectedByKeyed() { assertEquals(0.8, reading(true, 0.8, true)!!, 0.03) }
    @Test fun emptyRoomNoTargetPlain() { assertNull(reading(false, null, false)) }
    @Test fun emptyRoomNoTargetKeyed() { assertNull(reading(true, null, false)) }

    // ---------- detector ----------
    private val rng = Random(5)
    private fun room(secs: Double) = DoubleArray((Dsp.FS * secs).toInt()) {
        rng.nextGaussian() * 0.003 + 0.3 * Math.sin(2 * Math.PI * 220 * it / Dsp.FS)
    }
    private fun detect(sig: DoubleArray): Set<String> {
        val d = Detector(); val out = HashSet<String>()
        var i = 0
        while (i + Detector.BLOCK <= sig.size) {
            d.process(sig.copyOfRange(i, i + Detector.BLOCK), i.toDouble() / Dsp.FS).forEach { out.add(it.type) }
            i += Detector.BLOCK
        }
        return out
    }
    private fun withSig(s: DoubleArray, scale: Double, lead: Double = 1.5): DoubleArray {
        val x = room(lead + s.size.toDouble() / Dsp.FS + 1.0); val off = (lead * Dsp.FS).toInt()
        for (k in s.indices) x[off + k] += s[k] * scale
        return x
    }
    /** Broadband click/crinkle: short burst of white noise. */
    private fun clicks(times: List<Double>, len: Double = 0.15): DoubleArray {
        val x = room(4.0); val r = Random(9)
        for (t in times) { val a = (t * Dsp.FS).toInt(); for (k in 0 until (len * Dsp.FS).toInt()) x[a + k] += r.nextGaussian() * 0.3 }
        return x
    }

    @Test fun quietRoom() { repeat(3) { assertTrue(detect(room(8.0)).isEmpty()) } }
    @Test fun beacon() { assertEquals(setOf("tone_beacon"), detect(withSig(Dsp.tone(19_500.0, 4.0), 0.05))) }
    @Test fun steadyTone() { assertEquals(setOf("tone_beacon", "steady_tone"), detect(withSig(Dsp.tone(19_500.0, 13.0), 0.05))) }
    @Test fun fskData() { assertEquals(setOf("fsk_data_like"), detect(withSig(Dsp.fsk(5.0), 0.05))) }
    @Test fun sonar() { assertEquals(setOf("active_sonar"), detect(withSig(Dsp.sonarPulses(4.0), 0.2))) }
    @Test fun setDownIsNotSonar() { assertTrue(detect(clicks(listOf(1.6))).isEmpty()) }
    @Test fun fewTapsAreNotSonar() { assertTrue(detect(clicks(listOf(1.6, 1.9, 2.6), 0.05)).isEmpty()) }

    // ---------- FSK decoder ----------
    @Test fun decodesFsk() {
        for (baud in listOf(10.0, 25.0, 50.0)) {
            val secs = 170 / baud + 1
            val r = FskDecoder.decode(withSig(Dsp.fsk(secs, baud = baud), 0.05, 1.0))
            assertEquals("baud $baud", "SONARLAB-TEST-0000", r.text)
        }
    }
    @Test fun noFskInNoise() { assertTrue(!FskDecoder.decode(room(5.0)).ok) }
}
