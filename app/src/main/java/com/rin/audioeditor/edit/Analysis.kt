package com.rin.audioeditor.edit

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 波形表示・無音判定用のピーク。level0 は BLOCK フレームごとの最小・最大値（全チャンネルまとめて、-32768〜32767）。
 * 上のレベルは4ブロックずつまとめたもの。
 */
class Peaks(val mins: Array<ShortArray>, val maxs: Array<ShortArray>) {
    val levels: Int get() = mins.size

    fun blockOf(level: Int): Long = BLOCK.toLong() shl (2 * level)

    /** [s0, s1) の最小・最大を out[0], out[1] に（-1〜1）。範囲が BLOCK 未満なら false（生データを読むこと）。 */
    fun minMax(s0: Long, s1: Long, out: FloatArray): Boolean {
        val span = s1 - s0
        if (span < BLOCK) return false
        var lv = 0
        while (lv + 1 < levels && blockOf(lv + 1) * 2 <= span) lv++
        val bs = blockOf(lv)
        val arrMin = mins[lv]
        val arrMax = maxs[lv]
        val b0 = (s0 / bs).toInt().coerceIn(0, arrMin.size)
        val b1 = ((s1 + bs - 1) / bs).toInt().coerceIn(0, arrMin.size)
        var mn = 0
        var mx = 0
        var any = false
        for (b in b0 until b1) {
            val a = arrMin[b].toInt()
            val c = arrMax[b].toInt()
            if (!any) {
                mn = a; mx = c; any = true
            } else {
                if (a < mn) mn = a
                if (c > mx) mx = c
            }
        }
        out[0] = mn / 32768f
        out[1] = mx / 32768f
        return true
    }

    /** [s0, s1) の絶対値最大（0〜1）。level0 で求める。 */
    fun absMax(s0: Long, s1: Long): Float {
        val arrMin = mins[0]
        val arrMax = maxs[0]
        if (s1 <= s0) return 0f
        val b0 = (s0 / BLOCK).toInt().coerceIn(0, arrMin.size)
        val b1 = ((s1 + BLOCK - 1) / BLOCK).toInt().coerceIn(0, arrMin.size)
        var m = 0
        for (b in b0 until b1) {
            m = max(m, max(abs(arrMin[b].toInt()), abs(arrMax[b].toInt())))
        }
        return m / 32768f
    }

    companion object {
        const val BLOCK = 256

        /** level0 から上のレベルを作る。 */
        fun build(min0: ShortArray, max0: ShortArray): Peaks {
            val mins = ArrayList<ShortArray>()
            val maxs = ArrayList<ShortArray>()
            mins += min0; maxs += max0
            while (mins.last().size > 4) {
                val pm = mins.last()
                val px = maxs.last()
                val n = (pm.size + 3) / 4
                val nm = ShortArray(n)
                val nx = ShortArray(n)
                for (i in 0 until n) {
                    var a = Short.MAX_VALUE.toInt()
                    var c = Short.MIN_VALUE.toInt()
                    for (j in i * 4 until min(pm.size, i * 4 + 4)) {
                        a = min(a, pm[j].toInt()); c = max(c, px[j].toInt())
                    }
                    nm[i] = a.toShort(); nx[i] = c.toShort()
                }
                mins += nm; maxs += nx
            }
            return Peaks(mins.toTypedArray(), maxs.toTypedArray())
        }
    }
}

data class Region(val start: Long, val end: Long)

data class SilenceResult(val silent: List<Region>, val near: List<Region>, val levels: FloatArray)

object Silence {
    const val BLOCK = Peaks.BLOCK

    fun dbToLin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    /** 編集後のタイムラインについて、BLOCK フレームごとのピーク音量（0〜1、重なりは足し算）を求める。 */
    fun timelineLevels(clips: List<Clip>, peaks: Peaks, length: Long): FloatArray {
        val n = ((length + BLOCK - 1) / BLOCK).toInt()
        val lv = FloatArray(n)
        for (c in clips) {
            if (c.length <= 0) continue
            val b0 = (c.tlStart / BLOCK).toInt()
            val b1 = ((c.tlEnd - 1) / BLOCK).toInt()
            for (b in b0..min(b1, n - 1)) {
                val t0 = max(b.toLong() * BLOCK, c.tlStart)
                val t1 = min((b + 1L) * BLOCK, c.tlEnd)
                if (t1 <= t0) continue
                val l0 = t0 - c.tlStart
                val l1 = t1 - c.tlStart
                val a = peaks.absMax(c.srcStart + l0, c.srcStart + l1)
                lv[b] += a * c.maxGainIn(l0.toDouble(), l1.toDouble()).toFloat()
            }
        }
        return lv
    }

    fun regions(levels: FloatArray, threshold: Float, minFrames: Long, length: Long): List<Region> {
        val out = ArrayList<Region>()
        var i = 0
        while (i < levels.size) {
            if (levels[i] < threshold) {
                var j = i
                while (j < levels.size && levels[j] < threshold) j++
                val s = i.toLong() * BLOCK
                val e = min(length, j.toLong() * BLOCK)
                if (e - s >= minFrames) out += Region(s, e)
                i = j
            } else i++
        }
        return out
    }

    fun compute(
        clips: List<Clip>,
        peaks: Peaks,
        sampleRate: Int,
        silentDb: Double,
        nearDb: Double,
        minSec: Double,
    ): SilenceResult {
        val length = EditOps.length(clips)
        val lv = timelineLevels(clips, peaks, length)
        val minFrames = (minSec * sampleRate).toLong()
        return SilenceResult(
            silent = regions(lv, dbToLin(silentDb), minFrames, length),
            near = regions(lv, dbToLin(nearDb), minFrames, length),
            levels = lv,
        )
    }
}

enum class MarkerKind { CLIP, LOOP, SILENT, NEAR }

data class Marker(val frame: Long, val label: String, val kind: MarkerKind, val group: Int)

object Markers {
    fun fmt(frames: Double, sampleRate: Int): String =
        String.format(Locale.US, "%.3f秒", frames / sampleRate)

    /** 元音声の位置 s がタイムライン上で現れる位置（クリップに含まれていなければ空）。 */
    fun mapSource(clips: List<Clip>, s: Double): List<Double> =
        // 印の位置で切ると、1サンプル未満の端数でどちらのクリップからも外れることがあるので1サンプルだけ余裕を見る
        clips.filter { s >= it.srcStart - 1 && s <= it.srcEnd + 1 }
            .map { it.tlStart + (s - it.srcStart).coerceIn(0.0, it.length.toDouble()) }

    /** ループの印。kind 0=開始 1=round 回目の終了 2=round 回目の途中で一致が終わった所。 */
    class LoopPoint(val pos: Double, val kind: Int, val round: Int)

    fun points(l: LoopInfo, sampleRate: Int): List<LoopPoint> {
        val out = ArrayList<LoopPoint>()
        out += LoopPoint(l.start, 0, 0)
        for (k in 1..l.count) out += LoopPoint(l.start + k * l.period, 1, k)
        if (l.hasPartial(sampleRate)) out += LoopPoint(l.end, 2, l.count + 1)
        return out
    }

    /** 今のクリップに少しでも残っているループ（外側のループの各周に出てくる写しも、それぞれ表示する）。 */
    fun visibleLoops(clips: List<Clip>, loops: List<LoopInfo>): List<LoopInfo> =
        loops.filter { l -> (0..l.count).any { mapSource(clips, l.start + it * l.period).isNotEmpty() } || mapSource(clips, l.end).isNotEmpty() }

    fun build(
        clips: List<Clip>,
        loops: List<LoopInfo>,
        silence: SilenceResult?,
        sampleRate: Int,
    ): List<Marker> {
        val out = ArrayList<Marker>()
        val sorted = EditOps.sorted(clips)
        for ((i, c) in sorted.withIndex()) {
            out += Marker(c.tlStart, "クリップ${i + 1}の始点", MarkerKind.CLIP, i)
            out += Marker(c.tlEnd, "クリップ${i + 1}の終点", MarkerKind.CLIP, i)
        }
        for (l in visibleLoops(sorted, loops)) {
            for (p in points(l, sampleRate)) {
                val n = l.group + 1
                val label = when (p.kind) {
                    0 -> "ループ${n}の開始（周期 ${fmt(l.period, sampleRate)}）"
                    1 -> "ループ${n}の${p.round}回目終了"
                    else -> "ループ${n}の${p.round}回目途中終了"
                }
                for (t in mapSource(sorted, p.pos)) out += Marker(Math.round(t), label, MarkerKind.LOOP, l.group)
            }
        }
        silence?.let { sres ->
            for ((i, r) in sres.silent.withIndex()) {
                out += Marker(r.start, "無音${i + 1}の開始", MarkerKind.SILENT, i)
                out += Marker(r.end, "無音${i + 1}の終了", MarkerKind.SILENT, i)
            }
            for ((i, r) in sres.near.withIndex()) {
                out += Marker(r.start, "ほぼ無音${i + 1}の開始", MarkerKind.NEAR, i)
                out += Marker(r.end, "ほぼ無音${i + 1}の終了", MarkerKind.NEAR, i)
            }
        }
        return out.distinctBy { it.frame to it.label }.sortedWith(compareBy({ it.frame }, { it.kind.ordinal }))
    }
}
