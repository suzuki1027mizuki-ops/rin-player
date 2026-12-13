package com.rin.audioeditor.audio

import com.rin.audioeditor.edit.LoopInfo
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** ループ検出用の読み出し口。 */
interface MonoReader {
    val frames: Long
    val sampleRate: Int

    /** start から n フレームをモノラル（-1〜1）で out[0 until n] に読む。範囲外は 0。 */
    fun read(start: Long, out: FloatArray, n: Int)
}

/**
 * ループ（ある区間の直後に同じ内容がもう一度続く部分）を検出する。
 *
 * 1. 約12kHz・約6kHzに間引き、6kHz側の帯域エネルギーの増減から 32bit の指紋を約21msごとに作る
 *    （MP3の誤差やサンプル単位で割り切れないずれに強い）。
 * 2. すべての遅れ（周期の候補）について指紋のビット誤り率を調べ、周期程度の長さで一致が続く区間を拾う（ゆるめ）。
 * 3. 元のサンプルレートで相互相関を取り、周期を小数サンプル精度で求める。
 * 4. 区間の「全体」を帯域ごとのスペクトルで比べ、伴奏だけ同じ・途中だけ違うものを除く。
 * 5. 境界を 5ms 単位の波形比較で詰める。
 * 6. 倍数の周期・ほぼ同じものを除き、外側のループの2周目に現れた同じ繰り返しに印を付ける。
 *
 * strictness: 0=ゆるい 1=標準 2=厳しい
 */
class LoopDetector(
    private val minPeriodSec: Double = 5.0,
    private val strictness: Int = 1,
    private val threads: Int = max(1, Runtime.getRuntime().availableProcessors()),
) {
    private class Cand(val lag: Int, val s: Int, val e: Int, val ber: Double)

    fun detect(
        src: MonoReader,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): List<LoopInfo> {
        val sr = src.sampleRate
        val d12 = max(1, (sr / 12000.0).roundToInt())
        val rate12 = sr.toDouble() / d12
        val d = d12 * 2
        val rate = sr.toDouble() / d

        // ---- 1. 間引き ----
        val dec12 = decimate(src, d12, { progress(0.15f * it) }, cancelled) ?: return emptyList()
        val dec = decimate(ArrayReader(dec12, rate12.roundToInt()), 2, { progress(0.15f + 0.05f * it) }, cancelled) ?: return emptyList()

        // ---- 2. 指紋 ----
        val nF = if (dec.size < FL) 0 else (dec.size - FL) / HOP + 1
        val minLag = kotlin.math.ceil(minPeriodSec * rate / HOP).toInt()
        val tol = (1.0 * rate / HOP).roundToInt()
        if (nF < 2 * minLag - tol) return emptyList()
        val (fp, mask, valid) = fingerprints(dec, rate, nF, cancelled) ?: return emptyList()
        progress(0.4f)
        val maxLag = nF / 2 + tol
        val cands = scanLags(fp, mask, valid, nF, minLag, maxLag, tol, progress, cancelled) ?: return emptyList()
        progress(0.8f)
        if (cancelled()) return emptyList()

        // ---- 3〜5. 精密化 ----
        val picked = suppress(cluster(cands))
        val refined = ArrayList<LoopInfo>()
        val next = AtomicInteger(0)
        val done = AtomicInteger(0)
        val workers = (0 until min(threads, 6)).map {
            Thread {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= picked.size || cancelled()) break
                    val r = refine(src, dec12, d12, picked[i], d)
                    synchronized(refined) { refined.addAll(r) }
                    progress(0.8f + 0.2f * done.incrementAndGet() / picked.size)
                }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        if (cancelled()) return emptyList()

        // ---- 6. 整理 ----
        val out = LoopCleanup.run(refined, sr)
        progress(1f)
        return out
    }

    // ------------------------------------------------------------------

    private class ArrayReader(val v: FloatArray, override val sampleRate: Int) : MonoReader {
        override val frames: Long get() = v.size.toLong()
        override fun read(start: Long, out: FloatArray, n: Int) {
            for (i in 0 until n) {
                val p = start + i
                out[i] = if (p < 0 || p >= v.size) 0f else v[p.toInt()]
            }
        }
    }

    /**
     * 折り返しを防ぐ低域フィルタ（Blackman 窓の sinc）をかけて d 分の1に間引く。
     * 周期が間引き後のサンプルで割り切れないと、折り返し雑音は周回ごとに変わってしまい比較の邪魔になる。
     */
    private fun decimate(src: MonoReader, d: Int, progress: (Float) -> Unit, cancelled: () -> Boolean): FloatArray? {
        val n = (src.frames / d).toInt()
        val out = FloatArray(n)
        if (d == 1) {
            src.read(0, out, n)
            return out
        }
        val half = 8 * d
        val fc = 0.45 / d
        val h = FloatArray(2 * half + 1) { i ->
            val t = (i - half).toDouble()
            val sinc = if (t == 0.0) 2 * fc else sin(2 * PI * fc * t) / (PI * t)
            val win = 0.42 + 0.5 * cos(PI * t / (half + 1)) + 0.08 * cos(2 * PI * t / (half + 1))
            (sinc * win).toFloat()
        }
        val chunkOut = 16384
        val next = AtomicInteger(0)
        val done = AtomicInteger(0)
        val chunks = (n + chunkOut - 1) / chunkOut
        val workers = (0 until threads).map {
            Thread {
                val buf = FloatArray(chunkOut * d + 2 * half)
                while (true) {
                    val ci = next.getAndIncrement()
                    if (ci >= chunks || cancelled()) break
                    val o = ci * chunkOut
                    val cnt = min(chunkOut, n - o)
                    src.read(o.toLong() * d - half, buf, cnt * d + 2 * half)
                    for (i in 0 until cnt) {
                        var s = 0f
                        val base = i * d
                        for (j in h.indices) s += buf[base + j] * h[j]
                        out[o + i] = s
                    }
                    progress(done.incrementAndGet().toFloat() / chunks)
                }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        return if (cancelled()) null else out
    }

    private fun fingerprints(
        dec: FloatArray,
        rate: Double,
        nF: Int,
        cancelled: () -> Boolean,
    ): Triple<IntArray, IntArray, BooleanArray>? {
        val nb = 33
        val fLo = 300.0
        val fHi = min(2800.0, 0.45 * rate)
        val edges = IntArray(nb + 1) { m ->
            val f = fLo * (fHi / fLo).pow(m.toDouble() / nb)
            (f / rate * FL).roundToInt()
        }
        for (m in 1..nb) if (edges[m] <= edges[m - 1]) edges[m] = edges[m - 1] + 1
        val window = FloatArray(FL) { (0.5 - 0.5 * cos(2 * PI * it / FL)).toFloat() }
        val energy = FloatArray(nF * nb)
        val rmsOk = BooleanArray(nF)
        val silent2 = SILENCE_RMS * SILENCE_RMS
        val next = AtomicInteger(0)
        val workers = (0 until threads).map {
            Thread {
                val fft = Fft(FL)
                val re = DoubleArray(FL)
                val im = DoubleArray(FL)
                while (true) {
                    val f = next.getAndIncrement()
                    if (f >= nF || cancelled()) break
                    val off = f * HOP
                    var sq = 0.0
                    for (i in 0 until FL) {
                        val v = dec[off + i]
                        sq += v * v
                        re[i] = (v * window[i]).toDouble()
                        im[i] = 0.0
                    }
                    rmsOk[f] = sq / FL > silent2
                    fft.transform(re, im)
                    for (m in 0 until nb) {
                        var e = 0.0
                        for (k in edges[m] until edges[m + 1]) e += re[k] * re[k] + im[k] * im[k]
                        energy[f * nb + m] = e.toFloat()
                    }
                }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        if (cancelled()) return null
        val fp = IntArray(nF)
        val mask = IntArray(nF)
        val valid = BooleanArray(nF)
        for (f in 1 until nF) {
            var bits = 0
            var rel = 0
            val c = f * nb
            val p = (f - 1) * nb
            var maxE = 0f
            for (m in 0 until nb) maxE = max(maxE, max(energy[c + m], energy[p + m]))
            val floor = maxE * BAND_FLOOR
            for (m in 0 until 32) {
                val e0 = energy[c + m]; val e1 = energy[c + m + 1]
                val q0 = energy[p + m]; val q1 = energy[p + m + 1]
                val dd = (e0 - e1) - (q0 - q1)
                if (dd > 0f) bits = bits or (1 shl m)
                // 雑音に埋もれた帯域や、差がほとんどない（符号が揺らぎやすい）ビットは比較に使わない
                val loud = max(max(e0, e1), max(q0, q1)) > floor
                if (loud && abs(dd) > BIT_MARGIN * (e0 + e1 + q0 + q1)) rel = rel or (1 shl m)
            }
            fp[f] = bits
            mask[f] = rel
            valid[f] = rmsOk[f] && rmsOk[f - 1]
        }
        return Triple(fp, mask, valid)
    }

    private fun scanLags(
        fp: IntArray,
        mask: IntArray,
        valid: BooleanArray,
        nF: Int,
        minLag: Int,
        maxLag: Int,
        tol: Int,
        progress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ): List<Cand>? {
        if (maxLag < minLag) return emptyList()
        val total = maxLag - minLag + 1
        val next = AtomicInteger(minLag)
        val done = AtomicInteger(0)
        val results = ArrayList<Cand>()
        val w = WIN
        val minBits = w * 4
        val workers = (0 until threads).map {
            Thread {
                val local = ArrayList<Cand>()
                val ringE = IntArray(w)
                val ringV = IntArray(w)
                while (true) {
                    val lag = next.getAndIncrement()
                    if (lag > maxLag || cancelled()) break
                    val n = nF - lag
                    if (n >= max(w, lag - tol)) {
                        var errSum = 0
                        var bitSum = 0
                        var first = -1
                        var last = -1
                        var matchCnt = 0
                        var berSum = 0.0
                        fun close() {
                            if (first >= 0) {
                                val len = last + w - first
                                val span = last - first + 1
                                if (len >= lag - tol && len >= minLag && matchCnt * 2 >= span) {
                                    local += Cand(lag, first, last + w, berSum / matchCnt)
                                }
                            }
                            first = -1; last = -1; matchCnt = 0; berSum = 0.0
                        }
                        for (t in 0 until n) {
                            val a = valid[t]
                            val b = valid[t + lag]
                            val e: Int
                            val v: Int
                            if (a && b) {
                                val m = mask[t] and mask[t + lag]
                                e = Integer.bitCount((fp[t] xor fp[t + lag]) and m); v = Integer.bitCount(m)
                            } else if (a || b) {
                                // 片方だけ無音 → 明らかに違う
                                e = 16; v = 16
                            } else {
                                e = 0; v = 0
                            }
                            val slot = t % w
                            if (t >= w) {
                                errSum -= ringE[slot]; bitSum -= ringV[slot]
                            }
                            ringE[slot] = e; ringV[slot] = v
                            errSum += e; bitSum += v
                            if (t >= w - 1) {
                                val ws = t - w + 1
                                if (bitSum >= minBits) {
                                    val ber = errSum.toDouble() / bitSum
                                    if (ber <= BER_THRESHOLD) {
                                        if (first < 0) first = ws
                                        last = ws
                                        matchCnt++
                                        berSum += ber
                                    } else if (first >= 0 && ws - last > GAP) close()
                                }
                            }
                        }
                        close()
                    }
                    val dn = done.incrementAndGet()
                    if (dn % 64 == 0) progress(0.4f + 0.4f * dn / total)
                }
                synchronized(results) { results.addAll(local) }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        if (cancelled()) return null
        return results
    }

    /** 隣り合う遅れでほぼ同じ区間が拾われるので、誤り率の低いものだけ残す。 */
    private fun cluster(cands: List<Cand>): List<Cand> {
        val sorted = cands.sortedWith(compareBy<Cand>({ it.ber }, { -(it.e - it.s) }))
        val acc = ArrayList<Cand>()
        for (c in sorted) {
            val clash = acc.any { a ->
                abs(a.lag - c.lag) <= 6 && overlap(a.s, a.e, c.s, c.e) > 0.5 && c.e - c.s <= 1.2 * (a.e - a.s)
            }
            if (!clash) acc += c
            if (acc.size >= 300) break
        }
        return acc
    }

    /** 周期の整数倍で、誤り率も良くない（＝短い周期のほうが正しい）ものを粗く除く。最終判断は LoopCleanup が行う。 */
    private fun suppress(cands: List<Cand>): List<Cand> {
        val out = ArrayList<Cand>()
        for (c in cands.sortedBy { it.lag }) {
            val harmonic = out.any { f ->
                val k = (c.lag.toDouble() / f.lag).roundToInt()
                k >= 2 && abs(c.lag - k * f.lag) <= 3 * k && f.ber <= c.ber + 0.01 && f.ber < 0.1 &&
                    coverage(f.s, f.e + f.lag, c.s, c.e + c.lag) >= 0.98
            }
            if (!harmonic) out += c
        }
        return out.sortedBy { it.ber }.take(MAX_LOOPS)
    }

    private fun overlap(a0: Int, a1: Int, b0: Int, b1: Int): Double {
        val i = min(a1, b1) - max(a0, b0)
        if (i <= 0) return 0.0
        return i.toDouble() / min(a1 - a0, b1 - b0)
    }

    /** [b0,b1) のうち [a0,a1) に覆われている割合。 */
    private fun coverage(a0: Int, a1: Int, b0: Int, b1: Int): Double {
        val i = min(a1, b1) - max(a0, b0)
        if (i <= 0) return 0.0
        return i.toDouble() / (b1 - b0)
    }

    // ------------------------------------------------------------------
    // 精密化

    /** 候補1つから、全体を確かめたうえでループを取り出す（途中に違う所があれば分割され、条件を満たすものだけ残る）。 */
    private fun refine(src: MonoReader, dec12: FloatArray, d12: Int, c: Cand, d: Int): List<LoopInfo> {
        val sr = src.sampleRate
        val hopSrc = HOP.toLong() * d
        val flSrc = FL.toLong() * d
        val (period, coherent) = refinePeriod(src, c.s * hopSrc, (c.e - 1) * hopSrc + flSrc, c.lag * hopSrc, (7 * hopSrc).toInt())
        if (period < (minPeriodSec - 0.02) * sr) return emptyList()

        // 候補区間を前後に広げた範囲で、一致の度合いを調べる
        val hop = (VHOP * d12).toDouble()
        val t0 = max(0.0, c.s * hopSrc - 2.0 * sr)
        val t1 = min(src.frames - period, (c.e - 1) * hopSrc + flSrc + 2.0 * sr)
        val n = ((t1 - t0) / hop).toInt()
        if (n < 8) return emptyList()
        val score = spectralDiff(dec12, sr.toDouble() / d12, t0 / d12, period / d12, n)

        // 曲ごとの下地（MP3 の誤差など）から判定のしきい値を決める
        val used = score.filter { it >= 0f }.sorted()
        if (used.size < 8) return emptyList()
        val base = used[used.size * 3 / 10].toDouble()
        val lv = strictness.coerceIn(0, 2)
        val cap = CAP[lv]
        if (base > cap) return emptyList()
        val thr = (base * MUL[lv]).coerceIn(LOW[lv], cap)

        val same = segment(score, thr)
        bridge(same, (BRIDGE[lv] * sr / hop).toInt(), (1.0 * sr / hop).toInt())
        // スペクトルで「同じ」とした区間を、波形でも全体にわたって確かめる（1音だけ違う、なども見逃さない）
        val ranges = ArrayList<Pair<Double, Double>>()
        var i = 0
        while (i < n) {
            while (i < n && !same[i]) i++
            val a = i
            while (i < n && same[i]) i++
            val b = i
            if (b <= a) continue
            val r0 = t0 + a * hop
            val r1 = t0 + b * hop
            if (r1 - r0 < period - 1.0 * sr) continue
            if (coherent && lv > 0) ranges += waveSplit(src, r0, r1, period, lv) else ranges += r0 to r1
        }
        val out = ArrayList<LoopInfo>()
        for ((rough0, rough1) in ranges) {
            if (rough1 - rough0 < period - 1.0 * sr) continue
            val a = ((rough0 - t0) / hop).toInt().coerceIn(0, n)
            val b = kotlin.math.ceil((rough1 - t0) / hop).toInt().coerceIn(a, n)
            if (b <= a) continue
            val ed = edges(src, rough0, rough1, period, coherent)
            val tol = (0.03 * period).coerceIn(0.15 * sr, 0.5 * sr)
            // 静かで比べられないコマも、前後とつながっていれば一致の続きとみなせる
            var qa = a
            while (qa > 0 && score[qa - 1] < 0f) qa--
            var qb = b
            while (qb < n && score[qb] < 0f) qb++
            val startMin = if (ed.start - rough0 < 0.4 * sr) min(ed.startMin, t0 + qa * hop) else ed.startMin
            val endMax = if (rough1 - ed.end < 0.4 * sr) min(src.frames - period, max(ed.endMax, t0 + qb * hop)) else ed.endMax
            if (endMax - startMin < period - tol) continue
            val s0 = ed.start
            val idx = (a until b).filter { score[it] >= 0f }
            // 音のある部分が十分に無いもの（ほとんど無音）は採らない
            if (idx.size * hop < 0.3 * period) continue
            val mean = idx.sumOf { score[it].toDouble() } / idx.size
            var end = min(src.frames.toDouble(), ed.end + period)
            // 周の終わりが静かで判断がつかないときは、ちょうど周の終わりまで続いたとみなす
            val k = ((end - s0) / period).roundToInt()
            val b0 = s0 + k * period
            if (b0 > end && (b0 <= endMax + period || (k == 2 && b0 <= endMax + period + tol))) end = min(src.frames.toDouble(), b0)
            out += LoopInfo(
                start = s0,
                period = period,
                count = LoopInfo.fullCount(s0, period, end, sr),
                score = 1.0 - mean,
                end = end,
            )
        }
        return out
    }

    /**
     * 波形が揃う（デジタルで同じ音が繰り返される）区間 [r0, r1) を 5ms ごとに比べ、違う部分があれば分ける。
     * MP3 の誤差より明らかに大きい違いが数十ミリ秒以上続いたところで切る。
     */
    private fun waveSplit(src: MonoReader, r0: Double, r1: Double, period: Double, lv: Int): List<Pair<Double, Double>> {
        val blk = max(16, src.sampleRate / 200)
        val from = r0.toLong()
        val nB = ((min(r1, src.frames - period - 2) - from) / blk).toInt()
        if (nB < 40) return listOf(r0 to r1)
        val v = FloatArray(nB)
        val bp = FloatArray(nB)
        var k = 0
        while (k < nB) {
            val m = min(4000, nB - k)
            val pw = FloatArray(m)
            blockErrors(src, from + k.toLong() * blk, m, period, blk, blockPow = pw).copyInto(v, k)
            pw.copyInto(bp, k)
            k += m
        }
        // 違う高さの音どうしはうなりで 5ms ごとの誤差が大きく揺れるので、25ms ぶんを音量で重みづけしてまとめる
        val sm = FloatArray(nB)
        for (q in 0 until nB) {
            var de = 0.0
            var e = 0.0
            for (r in max(0, q - 2)..min(nB - 1, q + 2)) if (v[r] >= 0f) {
                de += v[r].toDouble() * bp[r]; e += bp[r]
            }
            sm[q] = if (e > 0) (de / e).toFloat() else -1f
        }
        sm.copyInto(v)
        // 区間の平均より20dB以上小さいところは、雑音や MP3 の誤差が目立つだけなので判断に使わない
        val avgPow = bp.average()
        val quiet = avgPow * 1e-2
        val used = (0 until nB).filter { v[it] >= 0f && bp[it] >= quiet }.map { v[it] }.sorted()
        if (used.size < 40) return listOf(r0 to r1)
        val base = used[used.size / 2].toDouble()
        val p90 = used[used.size * 9 / 10].toDouble()
        if (base > 0.2) return listOf(r0 to r1)
        val thr = (max(base * 4, p90 * 1.5) * WAVE_MUL[lv]).coerceIn(0.001, 0.25)
        val score = FloatArray(nB) {
            if (v[it] < 0f || bp[it] < quiet) -1f else v[it]
        }
        val same = segment(score, thr, WAVE_SWITCH)
        // 低いビットレートの MP3 では打楽器の所で数十ミリ秒だけ崩れることがあるので、それより短い違いは無視する
        val minDiff = (WAVE_MIN_DIFF * src.sampleRate / blk).toInt()
        var j0 = 0
        while (j0 < nB) {
            val a = j0
            while (j0 < nB && same[j0] == same[a]) j0++
            // 区間の両端の不一致は、あとで境界を詰めるときに扱う（ここで切るのは途中の違いだけ）
            // 音が小さくなっていく所（雑音や響きだけの所）の不一致も、ここでは切らない
            if (!same[a] && (j0 - a < minDiff || a == 0 || j0 == nB || (a until j0).sumOf { bp[it].toDouble() } / (j0 - a) < 0.05 * avgPow)) for (q in a until j0) same[q] = true
        }
        val out = ArrayList<Pair<Double, Double>>()
        var i = 0
        while (i < nB) {
            while (i < nB && !same[i]) i++
            val a = i
            while (i < nB && same[i]) i++
            if (i > a) out += (if (a == 0) r0 else (from + a.toLong() * blk).toDouble()) to (if (i == nB) r1 else (from + i.toLong() * blk).toDouble())
        }
        return out
    }

    /** 「同じ」「違う」の2状態に分ける（切り替えに費用をかけて、単発の乱れでは切り替わらないようにする）。 */
    private fun segment(score: FloatArray, thr: Double, switch: Double = SWITCH): BooleanArray {
        val n = score.size
        val back = Array(2) { ByteArray(n) }
        var same = 0.0
        var diff = 0.0
        for (i in 0 until n) {
            val x = if (score[i] < 0f) 0.0 else ((score[i] - thr) / thr).coerceIn(-1.0, 1.5)
            val toSame = diff - switch
            val toDiff = same - switch
            back[0][i] = if (toSame > same) 1 else 0
            back[1][i] = if (toDiff > diff) 0 else 1
            val ns = max(same, toSame) - x
            val nd = max(diff, toDiff) + x
            same = ns; diff = nd
        }
        val out = BooleanArray(n)
        var st = if (same >= diff) 0 else 1
        for (i in n - 1 downTo 0) {
            out[i] = st == 0
            st = back[st][i].toInt()
        }
        return out
    }

    /** 一致が長く続く中の、ごく短い不一致（効果音など）はつながっているとみなす。 */
    private fun bridge(same: BooleanArray, maxGap: Int, minSide: Int) {
        val n = same.size
        var i = 0
        var prevLen = 0
        while (i < n) {
            val a = i
            while (i < n && same[i] == same[a]) i++
            if (same[a]) {
                prevLen += i - a
            } else {
                var e = i
                while (e < n && same[e]) e++
                if (i - a <= maxGap && prevLen >= minSide && e - i >= minSide) for (k in a until i) same[k] = true
                else prevLen = 0
            }
        }
    }

    /**
     * 12kHz の音で、t0 から VHOP ごとに x(t) と x(t+period) のスペクトルの違いを 0（同じ）〜1（別物）で返す。無音どうしは -1。
     * 帯域ごとに比べて平均するので、大きな伴奏に埋もれたメロディの違いも効く。位相は使わず、全体の音量差は打ち消す。
     */
    private fun spectralDiff(dec: FloatArray, rate: Double, t0: Double, period: Double, n: Int): FloatArray {
        val fft = Fft(VFL)
        val re = DoubleArray(VFL)
        val im = DoubleArray(VFL)
        val win = DoubleArray(VFL) { 0.5 - 0.5 * cos(2 * PI * it / VFL) }
        val nb = 24
        val fLo = 70.0
        val fHi = min(4800.0, 0.42 * rate)
        val edges = IntArray(nb + 1) { m -> (fLo * (fHi / fLo).pow(m.toDouble() / nb) / rate * VFL).roundToInt() }
        for (m in 1..nb) if (edges[m] < edges[m - 1] + 2) edges[m] = edges[m - 1] + 2
        val top = min(VFL / 2, edges[nb])
        val ma = DoubleArray(VFL / 2 + 1)
        val mb = DoubleArray(VFL / 2 + 1)
        val bs = FloatArray(n * nb)
        val bd = FloatArray(n * nb)
        val peak = DoubleArray(n)
        val out = FloatArray(n)
        val silent = SILENCE_RMS.toDouble() * SILENCE_RMS * VFL * 0.1
        for (f in 0 until n) {
            val a0 = (t0 + f * VHOP).roundToInt() - VFL / 2 + VHOP / 2
            val b0 = (t0 + f * VHOP + period).roundToInt() - VFL / 2 + VHOP / 2
            var ea = 0.0
            var eb = 0.0
            for (i in 0 until VFL) {
                val x = if (a0 + i >= 0 && a0 + i < dec.size) dec[a0 + i].toDouble() else 0.0
                val y = if (b0 + i >= 0 && b0 + i < dec.size) dec[b0 + i].toDouble() else 0.0
                ea += x * x; eb += y * y
                re[i] = x * win[i]; im[i] = y * win[i]
            }
            if (ea < silent && eb < silent) {
                out[f] = -1f; continue
            }
            if (min(ea, eb) < 1e-3 * max(ea, eb)) {
                out[f] = 1f; continue
            }
            fft.transform(re, im)
            var sab = 0.0
            var saa = 0.0
            for (k in max(1, edges[0]) until top) {
                // 実部に x、虚部に y を入れた1回の FFT から両方のスペクトルを取り出す
                val r1 = re[k]; val i1 = im[k]; val r2 = re[VFL - k]; val i2 = im[VFL - k]
                ma[k] = 0.5 * sqrt((r1 + r2) * (r1 + r2) + (i1 - i2) * (i1 - i2))
                mb[k] = 0.5 * sqrt((i1 + i2) * (i1 + i2) + (r2 - r1) * (r2 - r1))
                sab += ma[k] * mb[k]; saa += ma[k] * ma[k]
            }
            val g = if (saa > 0) (sab / saa).coerceIn(0.03, 30.0) else 1.0
            var maxE = 0.0
            for (m in 0 until nb) {
                var ss = 0.0
                var dd = 0.0
                for (k in edges[m] until min(edges[m + 1], top)) {
                    val x = g * ma[k]; val y = mb[k]
                    ss += x * x + y * y
                    dd += (x - y) * (x - y)
                }
                bs[f * nb + m] = ss.toFloat(); bd[f * nb + m] = dd.toFloat()
                maxE = max(maxE, ss)
            }
            peak[f] = maxE
        }
        // 曲全体の音量から見て小さすぎる帯域は、雑音どうしの比較になるだけなので使わない
        val floor = peak.average() * QUIET_FLOOR
        for (f in 0 until n) {
            if (out[f] != 0f) continue
            val lim = max(peak[f] * 3e-4, floor)
            var wSum = 0.0
            var sSum = 0.0
            for (m in 0 until nb) {
                val e = bs[f * nb + m].toDouble()
                if (e < lim) continue
                val w = (e / peak[f]).pow(0.2)
                wSum += w
                sSum += w * min(1.0, bd[f * nb + m] / e)
            }
            out[f] = if (wSum > 0) (sSum / wSum).toFloat() else -1f
        }
        return out
    }

    /** start〜end: 一致している区間。startMin・endMax: その外側の「静かで判断できない」部分まで含めた限界。 */
    private class Edges(val start: Double, val end: Double, val startMin: Double = start, val endMax: Double = end)

    /** おおよその区間 [r0, r1) の両端を、波形の 5ms ごとの比較で詰める。 */
    private fun edges(src: MonoReader, r0: Double, r1: Double, period: Double, coherent: Boolean): Edges {
        if (!coherent) return Edges(r0, r1)
        val sr = src.sampleRate
        val blk = max(16, sr / 200)
        val span = 0.45 * sr
        // 中ほどの誤差を下地として、しきい値を決める
        val mids = ArrayList<Float>()
        val pow = DoubleArray(1)
        for (q in 1..7) {
            val at = (r0 + (r1 - r0) * q / 8).toLong()
            for (v in blockErrors(src, at, 24, period, blk, 0.0, pow)) if (v >= 0f) mids += v
        }
        if (mids.size < 10) return Edges(r0, r1)
        mids.sort()
        val quiet = pow[0] / (7 * 24) * 4e-3 // 区間の平均より約24dB小さければ「静か」
        val base = mids[mids.size / 2].toDouble()
        val p90 = mids[mids.size * 9 / 10].toDouble()
        if (base > 0.2) return Edges(r0, r1)
        val thr = max(base * 4, p90 * 1.5).coerceIn(0.01, 0.25)
        fun scoreOf(v: Float): Double = if (v < 0f) 0.0 else (ln(thr / max(v.toDouble(), 1e-6)) / ln(4.0)).coerceIn(-1.0, 1.0)

        // 終わり: 「ここまで一致、ここから不一致」の分かれ目として最も確からしい位置
        val eFrom = max(0.0, r1 - span).toLong()
        val eN = (2 * span / blk).toInt()
        val ev = blockErrors(src, eFrom, eN, period, blk, quiet)
        var acc = 0.0
        var best = 0.0
        var bestK = 0
        for (k in 0 until eN) {
            if (eFrom + k.toLong() * blk + period >= src.frames) break
            acc += scoreOf(ev[k])
            if (acc > best) {
                best = acc; bestK = k + 1
            } else if (best - acc > DRAWDOWN && k > eN / 2) break
        }
        var qe = bestK
        while (qe < eN && ev[qe] < 0f) qe++
        val end = min(src.frames - period, (eFrom + bestK.toLong() * blk).toDouble())

        // 始まり: 同じことを逆向きに
        val sFrom = max(0.0, r0 - span).toLong()
        val sN = ((r0 + span - sFrom) / blk).toInt()
        val sv = blockErrors(src, sFrom, sN, period, blk, quiet)
        acc = 0.0
        best = 0.0
        bestK = sN
        for (k in sN - 1 downTo 0) {
            acc += scoreOf(sv[k])
            if (acc > best) {
                best = acc; bestK = k
            } else if (best - acc > DRAWDOWN && k < sN / 2) break
        }
        var qs = bestK
        while (qs > 0 && sv[qs - 1] < 0f) qs--
        val start = (sFrom + bestK.toLong() * blk).toDouble()
        return if (end > start) Edges(start, end, (sFrom + qs.toLong() * blk).toDouble(), max(end, min(src.frames - period, (eFrom + qe.toLong() * blk).toDouble()))) else Edges(r0, r1)
    }

    /**
     * 相互相関で周期を小数サンプル精度で求める。区間全体から取った多数の断片の相関を足し合わせて山を探す
     * （1つの断片だけだと、拍の繰り返しで隣の山を選んでしまうことがある）。
     * 2つ目は、波形そのものが揃っているか（揃っていなければ境界の詰めに波形比較を使わない）。
     */
    private fun refinePeriod(src: MonoReader, s0: Long, s1: Long, lc: Long, rr: Int): Pair<Double, Boolean> {
        val w = SEG
        val hi = min(s1, src.frames - lc) - w
        if (hi <= s0) return lc.toDouble() to false
        val n2 = Fft.nextPow2(w + 2 * rr)
        val fft = Fft(n2)
        val a = FloatArray(w)
        val b = FloatArray(w + 2 * rr)
        val sum = DoubleArray(2 * rr + 1)
        var used = 0
        for (q in 0 until NSEG) {
            val s = s0 + (hi - s0) * q / (NSEG - 1)
            src.read(s, a, w)
            src.read(s + lc - rr, b, w + 2 * rr)
            var ea = 0.0
            for (v in a) ea += v * v
            if (ea / w < 1e-6) continue
            var eb = 0.0
            for (i in 0 until w) eb += b[i].toDouble() * b[i]
            val are = DoubleArray(n2); val aim = DoubleArray(n2)
            val bre = DoubleArray(n2); val bim = DoubleArray(n2)
            for (i in 0 until w) are[i] = a[i].toDouble()
            for (i in b.indices) bre[i] = b[i].toDouble()
            fft.transform(are, aim)
            fft.transform(bre, bim)
            for (i in 0 until n2) {
                // conj(A) * B
                val re = are[i] * bre[i] + aim[i] * bim[i]
                val im = are[i] * bim[i] - aim[i] * bre[i]
                are[i] = re; aim[i] = im
            }
            fft.transform(are, aim, inverse = true)
            for (j in 0..2 * rr) {
                sum[j] += are[j] / n2 / sqrt(ea * max(eb, 0.0) + 1e-9)
                if (j < 2 * rr) eb += b[j + w].toDouble() * b[j + w] - b[j].toDouble() * b[j]
            }
            used++
        }
        if (used == 0) return lc.toDouble() to false
        var best = 1
        for (j in 1 until 2 * rr) if (sum[j] > sum[best]) best = j
        val y0 = sum[best - 1]; val y1 = sum[best]; val y2 = sum[best + 1]
        val den = y0 - 2 * y1 + y2
        val delta = if (den != 0.0) (0.5 * (y0 - y2) / den).coerceIn(-0.5, 0.5) else 0.0
        val ncc = y1 / used
        return if (ncc > 0.35) (lc - rr + best + delta) to (ncc > 0.6) else lc.toDouble() to false
    }

    /** from から blk フレームごとに、x(t) と x(t+period) の正規化誤差（0〜1程度）。両方とも無音なら -1。 */
    private fun blockErrors(src: MonoReader, from: Long, nBlocks: Int, period: Double, blk: Int, quiet: Double = 0.0, power: DoubleArray? = null, blockPow: FloatArray? = null): FloatArray {
        val len = nBlocks * blk
        val pad = 2
        val x = FloatArray(len + 2 * pad)
        src.read(from - pad, x, x.size)
        val ypos = from + period
        val yi = floor(ypos).toLong()
        val frac = (ypos - yi).toFloat()
        val y = FloatArray(len + 2 * pad + 1)
        src.read(yi - pad, y, y.size)
        val xs = smooth(x)
        val ys = smooth(y)
        val out = FloatArray(nBlocks)
        for (k in 0 until nBlocks) {
            var dot = 0.0
            var xx = 0.0
            var yy = 0.0
            val base = pad + k * blk
            for (i in 0 until blk) {
                val xv = xs[base + i].toDouble()
                val yv = (ys[base + i] * (1 - frac) + ys[base + i + 1] * frac).toDouble()
                dot += xv * yv; xx += xv * xv; yy += yv * yv
            }
            power?.let { it[0] += xx + yy }
            blockPow?.let { it[k] = (xx + yy).toFloat() }
            out[k] = if (xx + yy < max(quiet, 2 * blk * 1e-7)) -1f // 約 -70dB
            else {
                // 音量差は打ち消してから比べる（フェードで小さくなっても同じ内容なら一致とみなす）
                val g = if (xx > 0) (dot / xx).coerceIn(0.03, 30.0) else 1.0
                ((g * g * xx - 2 * g * dot + yy) / (g * g * xx + yy + 1e-12)).toFloat()
            }
        }
        return out
    }

    /** [1,4,6,4,1]/16 の平滑化（高域の補間誤差やMP3の差を抑える）。 */
    private fun smooth(v: FloatArray): FloatArray {
        val o = FloatArray(v.size)
        for (i in v.indices) {
            val a = v[max(0, i - 2)]; val b = v[max(0, i - 1)]; val c = v[i]
            val dd = v[min(v.size - 1, i + 1)]; val e = v[min(v.size - 1, i + 2)]
            o[i] = (a + 4 * b + 6 * c + 4 * dd + e) / 16f
        }
        return o
    }

    companion object {
        private const val FL = 2048
        private const val HOP = 128
        private const val WIN = 48
        private const val GAP = 24
        private const val SEG = 16384
        private const val NSEG = 14
        private const val VFL = 1024
        private const val VHOP = 256
        private const val QUIET_FLOOR = 1e-3
        private const val DRAWDOWN = 20.0
        private const val SWITCH = 5.0
        private const val BER_THRESHOLD = 0.26
        private const val BAND_FLOOR = 1e-4f
        private const val BIT_MARGIN = 0.05f
        private const val MAX_LOOPS = 64

        // スペクトルの違いのしきい値（ゆるい・標準・厳しい）: 下地の何倍か、下限、上限
        private val MUL = doubleArrayOf(6.0, 4.0, 3.0)
        private val LOW = doubleArrayOf(0.12, 0.07, 0.05)
        private val CAP = doubleArrayOf(0.34, 0.24, 0.16)
        // 一致の中の短い途切れ（効果音など）をつなぐ長さ。1音だけ違う繰り返しまでつないでしまうので「ゆるい」だけ
        private val BRIDGE = doubleArrayOf(1.0, 0.0, 0.0)
        private val WAVE_MUL = doubleArrayOf(1.5, 1.0, 0.75)
        private const val WAVE_SWITCH = 8.0
        private const val WAVE_MIN_DIFF = 0.15
        private val SILENCE_RMS = 10.0.pow(-50.0 / 20.0).toFloat()
    }
}

/** 検出結果の整理。 */
object LoopCleanup {
    fun run(found: List<LoopInfo>, sr: Int): List<LoopInfo> {
        // ほぼ同じもの（周期が同じで区間が重なる）は長いほうだけ残す
        val uniq = ArrayList<LoopInfo>()
        for (l in found.sortedWith(compareBy({ -(it.end - it.start) }, { -it.score }))) {
            val same = uniq.any {
                abs(it.period - l.period) < 0.03 * sr && l.start >= it.start - 0.5 * sr && l.end <= it.end + 0.5 * sr
            }
            if (!same) uniq += l
        }
        // 短い周期で覆える整数倍の周期を除く
        val out = ArrayList<LoopInfo>()
        for (l in uniq.sortedBy { it.period }) {
            val harmonic = out.any { f ->
                val k = (l.period / f.period).roundToInt()
                k >= 2 && abs(l.period - k * f.period) < 0.03 * sr * k &&
                    min(l.end, f.end) - max(l.start, f.start) >= 0.97 * (l.end - l.start)
            }
            if (!harmonic) out += l
        }
        // 外側のループの2周目以降に現れる「同じ内側の繰り返し」は、1周目のものと同じ番号にする
        val sorted = out.sortedWith(compareBy({ it.start }, { -it.period }))
        val groups = IntArray(sorted.size) { it }
        for (i in sorted.indices) for (j in 0 until i) {
            val a = sorted[j]
            val b = sorted[i]
            if (groups[j] != j || groups[i] != i || abs(a.period - b.period) > 0.03 * sr) continue
            val copy = sorted.any { o ->
                val k = ((b.start - a.start) / o.period).roundToInt()
                o.period > a.period * 1.5 && k >= 1 && abs(b.start - a.start - k * o.period) < 0.3 * sr &&
                    a.start >= o.start - 0.5 * sr && b.start < o.end
            }
            if (copy) groups[i] = j
        }
        // グループ番号を 0 から詰める
        val ids = LinkedHashMap<Int, Int>()
        return sorted.mapIndexed { i, l -> l.copy(group = ids.getOrPut(groups[i]) { ids.size }) }
    }
}
