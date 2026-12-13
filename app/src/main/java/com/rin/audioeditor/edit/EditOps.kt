package com.rin.audioeditor.edit

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** 編集操作。すべて純粋関数で、新しいクリップ列を返す（元の列は変更しない）。 */
object EditOps {

    fun sorted(clips: List<Clip>): List<Clip> =
        clips.sortedWith(compareBy<Clip>({ it.tlStart }, { it.id }))

    fun length(clips: List<Clip>): Long = clips.maxOfOrNull { it.tlEnd } ?: 0L

    /** pos を含むクリップ（後ろにあるものほど上に描かれる）。 */
    fun clipsAt(clips: List<Clip>, pos: Double): List<Clip> =
        sorted(clips).filter { pos >= it.tlStart && pos < it.tlEnd }

    fun topClipAt(clips: List<Clip>, pos: Double): Clip? = clipsAt(clips, pos).lastOrNull()

    /** クリップをクリップ内位置 p で2つに分ける。 */
    fun splitClip(c: Clip, p: Long, newId: Long): Pair<Clip, Clip> {
        val left = c.copy(srcEnd = c.srcStart + p).normalized()
        val right = c.copy(
            id = newId,
            srcStart = c.srcStart + p,
            tlStart = c.tlStart + p,
            fadeIn = c.fadeIn?.shifted(-p.toDouble()),
            fadeOut = c.fadeOut?.shifted(-p.toDouble()),
        ).normalized()
        return left to right
    }

    /**
     * 「切る」: pos の位置でクリップを2つに分ける。
     * 選択中のクリップが pos を含むならそれだけ、そうでなければ pos を含むすべてのクリップを分ける。
     * 何も分けられなければ null。
     */
    fun split(clips: List<Clip>, pos: Long, selectedId: Long?, nextId: () -> Long): List<Clip>? {
        val p = pos.toDouble()
        val sel = clips.firstOrNull { it.id == selectedId && it.containsTl(p) }
        val targets = if (sel != null) listOf(sel) else clips.filter { it.containsTl(p) }
        if (targets.isEmpty()) return null
        val ids = targets.map { it.id }.toSet()
        val out = ArrayList<Clip>()
        for (c in clips) {
            if (c.id in ids) {
                val (l, r) = splitClip(c, pos - c.tlStart, nextId())
                out += l; out += r
            } else out += c
        }
        return sorted(out)
    }

    /** 「捨てる」: クリップを削除し、後ろのクリップを詰める。 */
    fun delete(clips: List<Clip>, id: Long): List<Clip> {
        val s = sorted(clips)
        val idx = s.indexOfFirst { it.id == id }
        if (idx < 0) return clips
        val r = s[idx]
        val out = ArrayList<Clip>()
        for ((i, c) in s.withIndex()) {
            if (i == idx) continue
            out += if (i > idx) c.copy(tlStart = max(r.tlStart, c.tlStart - r.length)) else c
        }
        return sorted(out)
    }

    /**
     * 「つなげる」: 選択クリップ B の始点を直前のクリップ A の終点に合わせ、B 以降をまとめてずらす。
     * B が先頭ならタイムラインの 0 に合わせる。
     */
    fun join(clips: List<Clip>, id: Long): List<Clip> {
        val s = sorted(clips)
        val idx = s.indexOfFirst { it.id == id }
        if (idx < 0) return clips
        val b = s[idx]
        val target = if (idx == 0) 0L else s[idx - 1].tlEnd
        val delta = target - b.tlStart
        if (delta == 0L) return clips
        return sorted(s.mapIndexed { i, c -> if (i >= idx) c.copy(tlStart = c.tlStart + delta) else c })
    }

    fun move(clips: List<Clip>, id: Long, newStart: Long): List<Clip> =
        sorted(clips.map { if (it.id == id) it.copy(tlStart = max(0L, newStart)) else it })

    fun replace(clips: List<Clip>, c: Clip): List<Clip> = sorted(clips.map { if (it.id == c.id) c else it })

    fun fadeWholeIn(clips: List<Clip>, id: Long): List<Clip> = clips.map {
        if (it.id == id) it.copy(fadeIn = Fade(0.0, it.length.toDouble())) else it
    }

    fun fadeWholeOut(clips: List<Clip>, id: Long): List<Clip> = clips.map {
        if (it.id == id) it.copy(fadeOut = Fade(0.0, it.length.toDouble())) else it
    }

    fun clearFades(clips: List<Clip>, id: Long): List<Clip> = clips.map {
        if (it.id == id) it.copy(fadeIn = null, fadeOut = null) else it
    }

    fun setGain(clips: List<Clip>, id: Long, gain: Double): List<Clip> =
        clips.map { if (it.id == id) it.copy(gain = gain) else it }

    data class Result(val clips: List<Clip>, val cursor: Double)

    /**
     * カーソル位置で終わる dur フレームのフェードイン。フェード開始より前のクリップ部分は削除して詰める。
     * クリップがそれより短ければ、クリップ先頭からカーソルまでのフェードになる。
     */
    fun fadeInTo(clips: List<Clip>, id: Long, cursor: Double, dur: Long): Result? {
        val s = sorted(clips)
        val idx = s.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val c = s[idx]
        val local = (cursor - c.tlStart).roundToLong()
        if (local <= 0 || local > c.length) return null
        val cut = max(0L, local - dur)
        val trimmed = c.copy(
            srcStart = c.srcStart + cut,
            fadeIn = Fade(0.0, (local - cut).toDouble()),
            fadeOut = c.fadeOut?.shifted(-cut.toDouble()),
        ).normalized()
        val out = s.mapIndexed { i, o ->
            when {
                i == idx -> trimmed
                i > idx && cut > 0 -> o.copy(tlStart = max(c.tlStart, o.tlStart - cut))
                else -> o
            }
        }
        return Result(sorted(out), (c.tlStart + local - cut).toDouble())
    }

    /**
     * カーソル位置から dur フレームのフェードアウト。フェード終了より後のクリップ部分は削除して詰める。
     */
    fun fadeOutFrom(clips: List<Clip>, id: Long, cursor: Double, dur: Long): Result? {
        val s = sorted(clips)
        val idx = s.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val c = s[idx]
        val local = (cursor - c.tlStart).roundToLong()
        if (local < 0 || local >= c.length) return null
        val end = min(c.length, local + dur)
        val removed = c.length - end
        val trimmed = c.copy(
            srcEnd = c.srcStart + end,
            fadeOut = Fade(local.toDouble(), end.toDouble()),
        ).normalized()
        val out = s.mapIndexed { i, o ->
            when {
                i == idx -> trimmed
                i > idx && removed > 0 -> o.copy(tlStart = max(c.tlStart, o.tlStart - removed))
                else -> o
            }
        }
        return Result(sorted(out), cursor)
    }
}
