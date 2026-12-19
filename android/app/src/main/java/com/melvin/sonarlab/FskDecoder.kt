package com.melvin.sonarlab

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Blind 2-FSK decoder (port of decode_fsk.py): finds the two tones, measures the
 * symbol rate, syncs on the 1010... preamble and reads 8-bit ASCII.
 * Only decodes Sonar Lab's own test format; real beacons use proprietary encodings.
 */
object FskDecoder {
    data class Result(val ok: Boolean, val text: String = "", val f0: Double = 0.0, val f1: Double = 0.0,
                      val baud: Double = 0.0, val why: String = "")

    private val PREAMBLE = List(16) { if (it % 2 == 0) 1 else 0 }

    private fun findTones(x: DoubleArray): Pair<Double, Double>? {
        val seg = 8192
        val win = DoubleArray(seg) { 0.5 - 0.5 * cos(2 * PI * it / (seg - 1)) }
        val p = DoubleArray(seg / 2 + 1)
        var i = 0; var cnt = 0
        while (i + seg <= x.size) {
            val re = DoubleArray(seg) { x[i + it] * win[it] }; val im = DoubleArray(seg)
            Dsp.fft(re, im, false)
            for (k in p.indices) p[k] += re[k] * re[k] + im[k] * im[k]
            i += seg / 2; cnt++
        }
        if (cnt == 0) return null
        val hz = Dsp.FS.toDouble() / seg
        val idx = p.indices.filter { it * hz >= Dsp.BAND_LO && it * hz <= Dsp.BAND_HI }
        val floorP = idx.map { p[it] }.sorted()[idx.size / 2]
        val i1 = idx.maxByOrNull { p[it] } ?: return null
        val far = idx.filter { abs(it - i1) * hz > 300 }
        val i2 = far.maxByOrNull { p[it] } ?: return null
        if (p[i1] < 30 * floorP || p[i2] < 30 * floorP || p[i2] < p[i1] * 0.05) return null
        val a = i1 * hz; val b = i2 * hz
        return Pair(min(a, b), max(a, b))
    }

    private fun power(x: DoubleArray, f: Double, win: Int): DoubleArray {
        val ci = DoubleArray(x.size + 1); val cq = DoubleArray(x.size + 1)
        for (n in x.indices) {
            val ph = 2 * PI * f * n / Dsp.FS
            ci[n + 1] = ci[n] + x[n] * cos(ph); cq[n + 1] = cq[n] + x[n] * sin(ph)
        }
        return DoubleArray(x.size) { n ->
            val a = max(0, n - win + 1)
            val i = (ci[n + 1] - ci[a]) / win; val q = (cq[n + 1] - cq[a]) / win
            i * i + q * q
        }
    }

    fun decode(raw: DoubleArray): Result {
        val x = Dsp.bandpass(raw)
        val (f0, f1) = findTones(x) ?: return Result(false, why = "No two-tone FSK signal found in 17–23 kHz")
        val p0 = power(x, f0, 96); val p1 = power(x, f1, 96)
        val tot = DoubleArray(x.size) { p0[it] + p1[it] }
        val sorted = tot.sortedArray()
        val thr = min(10 * sorted[sorted.size / 10], 0.05 * sorted[(sorted.size * 99) / 100]) + 1e-12
        val active = BooleanArray(x.size) { tot[it] > thr }
        val track = IntArray(x.size) { if (p1[it] > p0[it]) 1 else -1 }

        val s = track.indices.filter { active[it] }.map { track[it] }
        val edges = (1 until s.size).filter { s[it] != s[it - 1] }
        val runs = edges.zipWithNext { a, b -> (b - a).toDouble() }.filter { it > 48 }
        if (runs.size < 8) return Result(false, f0 = f0, f1 = f1, why = "Tones found but no clear symbol timing")
        val short = runs.sorted().take(max(4, runs.size / 3))
        val n0 = short[short.size / 2]
        val n = runs.sum() / runs.sumOf { max(1.0, (it / n0).roundToInt().toDouble()) }
        val start = active.indexOfFirst { it }.coerceAtLeast(0)

        var bestScore = -1; var bestText: String? = null
        val step = max(1, n.toInt() / 8)
        var off = 0
        while (off < n.toInt()) {
            val bits = ArrayList<Int>()
            var k = 0
            while (true) {
                val c = (start + off + n / 2 + n * k).toInt()
                if (c >= x.size) break
                if (active[c]) bits.add(if (track[c] > 0) 1 else 0)
                k++
            }
            for (i in 0..bits.size - PREAMBLE.size) {
                if (bits.subList(i, i + PREAMBLE.size) == PREAMBLE) {
                    val body = bits.subList(i + PREAMBLE.size, bits.size)
                    val sb = StringBuilder()
                    var b = 0
                    while (b + 8 <= body.size) {
                        var v = 0; for (j in 0 until 8) v = (v shl 1) or body[b + j]
                        if (v == 0b10101010) break
                        sb.append(if (v in 32..126) v.toChar() else '?')
                        b += 8
                    }
                    val score = sb.count { it != '?' }
                    if (score > bestScore) { bestScore = score; bestText = sb.toString() }
                    break
                }
            }
            off += step
        }
        val text = bestText ?: return Result(false, f0 = f0, f1 = f1, baud = Dsp.FS / n, why = "No preamble found (not Sonar Lab's format)")
        return Result(true, text, f0, f1, Dsp.FS / n)
    }
}
