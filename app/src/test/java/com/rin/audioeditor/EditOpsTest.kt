package com.rin.audioeditor

import com.rin.audioeditor.edit.Clip
import com.rin.audioeditor.edit.EditOps
import com.rin.audioeditor.edit.Fade
import com.rin.audioeditor.edit.FileNames
import com.rin.audioeditor.edit.LoopInfo
import com.rin.audioeditor.edit.Markers
import com.rin.audioeditor.edit.Peaks
import com.rin.audioeditor.edit.Silence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditOpsTest {
    private fun clip(id: Long, ss: Long, se: Long, ts: Long) = Clip(id, ss, se, ts)

    @Test
    fun joinClosesGap() {
        // A: 0-9, B: 10-17, C: 17- → A と B をつなげると B=9, C=16
        val cs = listOf(clip(1, 0, 9, 0), clip(2, 100, 107, 10), clip(3, 200, 210, 17))
        val r = EditOps.join(cs, 2)
        assertEquals(listOf(0L, 9L, 16L), r.map { it.tlStart })
    }

    @Test
    fun joinRemovesOverlap() {
        // A: 0-11, B: 10-17, C: 17- → B=11, C=18
        val cs = listOf(clip(1, 0, 11, 0), clip(2, 100, 107, 10), clip(3, 200, 210, 17))
        val r = EditOps.join(cs, 2)
        assertEquals(listOf(0L, 11L, 18L), r.map { it.tlStart })
    }

    @Test
    fun splitAndDelete() {
        var next = 10L
        val cs = listOf(clip(1, 0, 100, 0))
        val s = EditOps.split(cs, 40, null) { next++ }!!
        assertEquals(2, s.size)
        assertEquals(40L, s[0].length)
        assertEquals(40L, s[1].tlStart)
        assertEquals(40L, s[1].srcStart)
        val d = EditOps.delete(s, s[0].id)
        assertEquals(1, d.size)
        assertEquals(0L, d[0].tlStart)
        assertEquals(40L, d[0].srcStart)
        assertNull(EditOps.split(cs, 0, null) { next++ })
    }

    @Test
    fun splitKeepsFadeShape() {
        val c = Clip(1, 0, 100, 0, fadeOut = Fade(50.0, 100.0))
        val (l, r) = EditOps.splitClip(c, 75, 2)
        assertEquals(c.gainAt(60.0), l.gainAt(60.0), 1e-9)
        assertEquals(c.gainAt(80.0), r.gainAt(5.0), 1e-9)
        val (l2, _) = EditOps.splitClip(c, 30, 3)
        assertNull(l2.fadeOut)
    }

    @Test
    fun fadeOutTrimsAndCloses() {
        val cs = listOf(clip(1, 0, 1000, 0), clip(2, 5000, 5100, 1000))
        val r = EditOps.fadeOutFrom(cs, 1, 300.0, 200)!!
        val a = r.clips[0]
        assertEquals(500L, a.length)
        assertEquals(1.0, a.gainAt(300.0), 1e-9)
        assertEquals(0.5, a.gainAt(400.0), 1e-9)
        assertEquals(0.0, a.gainAt(500.0), 1e-9)
        assertEquals(500L, r.clips[1].tlStart)
    }

    @Test
    fun fadeInTrimsFront() {
        val cs = listOf(clip(1, 0, 1000, 0), clip(2, 5000, 5100, 1000))
        val r = EditOps.fadeInTo(cs, 1, 600.0, 200)!!
        val a = r.clips[0]
        assertEquals(400L, a.srcStart)
        assertEquals(0L, a.tlStart)
        assertEquals(0.0, a.gainAt(0.0), 1e-9)
        assertEquals(1.0, a.gainAt(200.0), 1e-9)
        assertEquals(200.0, r.cursor, 1e-9)
        assertEquals(600L, r.clips[1].tlStart)
        // クリップより長いフェードは先頭からカーソルまで
        val r2 = EditOps.fadeInTo(cs, 1, 100.0, 500)!!
        assertEquals(0L, r2.clips[0].srcStart)
        assertEquals(0.5, r2.clips[0].gainAt(50.0), 1e-9)
    }

    @Test
    fun sanitizeFileNames() {
        assertEquals("a⦑1⦒b⦑2⦒c⦑3⦒d⦑4⦒e⦑5⦒f⦑6⦒g⦑7⦒h⦑8⦒i⦑9⦒j", FileNames.sanitize("a\\b/c:d*e?f\"g<h>i|j"))
        assertEquals("⦑10⦒x⦑11⦒", FileNames.sanitize("⦑x⦒"))
        assertEquals("⦑0⦒abc.d⦑0⦒", FileNames.sanitize(".abc.d."))
        assertEquals("⦑0⦒", FileNames.sanitize("."))
        val exists = setOf("song_edit.mp3", "song_edit_1.mp3", "x.m4a")
        assertEquals("song_edit_2.mp3", FileNames.outputName("", "song", "mp3") { it in exists })
        assertEquals("x_1.m4a", FileNames.outputName("x", "song", "m4a") { it in exists })
        assertEquals("y.m4a", FileNames.outputName("y", "song", "m4a") { it in exists })
    }

    @Test
    fun silenceAndMarkers() {
        val sr = 25600 // 100 ブロック = 1 秒
        // 2秒の音声: 前半1秒は音あり、後半1秒は無音
        val n = 200
        val mn = ShortArray(n) { if (it < 100) (-10000).toShort() else 0 }
        val mx = ShortArray(n) { if (it < 100) 10000.toShort() else 0 }
        val peaks = Peaks.build(mn, mx)
        val clips = listOf(Clip(1, 0, n * 256L, 0))
        val s = Silence.compute(clips, peaks, sr, -60.0, -40.0, 0.125)
        assertEquals(1, s.silent.size)
        assertEquals(100L * 256, s.silent[0].start)
        assertEquals(200L * 256, s.silent[0].end)
        val loops = listOf(LoopInfo(start = 1000.0, period = 5000.0, count = 2, score = 1.0))
        val m = Markers.build(clips, loops, s, sr)
        assertTrue(m.any { it.label.startsWith("ループ1の開始") && it.frame == 1000L })
        assertTrue(m.any { it.label == "ループ1の2回目終了" && it.frame == 11000L })
        assertTrue(m.any { it.label == "無音1の開始" && it.frame == 25600L })
        assertTrue(m.any { it.label == "クリップ1の始点" })
        // 先頭を捨てるとループ開始の印は移動する
        var next = 5L
        val sp = EditOps.split(clips, 500, null) { next++ }!!
        val after = EditOps.delete(sp, sp[0].id)
        val m2 = Markers.build(after, loops, null, sr)
        assertTrue(m2.any { it.label.startsWith("ループ1の開始") && it.frame == 500L })
    }

    @Test
    fun partialLoopMarkers() {
        val sr = 1000
        val clips = listOf(Clip(1, 0, 60_000, 0))
        // 2.8周: 3回目は途中で終わる
        val l = LoopInfo(start = 4000.0, period = 10_000.0, count = 2, score = 1.0, end = 32_000.0)
        val m = Markers.build(clips, listOf(l), null, sr)
        assertTrue(m.any { it.label == "ループ1の2回目終了" && it.frame == 24_000L })
        assertTrue(m.any { it.label == "ループ1の3回目途中終了" && it.frame == 32_000L })
        // ちょうど2周なら途中終了は出さない
        val m2 = Markers.build(clips, listOf(l.copy(end = 24_020.0)), null, sr)
        assertTrue(m2.none { it.label.contains("途中終了") })
        assertEquals(2, LoopInfo.fullCount(4000.0, 10_000.0, 23_950.0, sr))
    }

    @Test
    fun sameLoopInLaterRoundsAllShown() {
        val sr = 1000
        val inner1 = LoopInfo(start = 4000.0, period = 6000.0, count = 2, score = 1.0, group = 1)
        val inner2 = inner1.copy(start = 24_000.0, end = 36_000.0)
        val outer = LoopInfo(start = 4000.0, period = 20_000.0, count = 2, score = 1.0, group = 0)
        val all = listOf(outer, inner1, inner2)
        val m = Markers.build(listOf(Clip(1, 0, 60_000, 0)), all, null, sr)
        // 外側のループの各周に、同じ番号で出る
        assertEquals(listOf(4000L, 24_000L), m.filter { it.label.startsWith("ループ2の開始") }.map { it.frame }.sorted())
        // 1周目を捨てたら、2周目のほうだけが同じ番号で出る
        val m2 = Markers.build(listOf(Clip(1, 20_000, 60_000, 0)), all, null, sr)
        assertEquals(listOf(4000L), m2.filter { it.label.startsWith("ループ2の開始") }.map { it.frame })
        assertTrue(m2.none { it.label.startsWith("ループ3") })
    }

    @Test
    fun clipGain() {
        val c = Clip(1, 0, 1000, 0, fadeOut = Fade(500.0, 1000.0))
        val g = EditOps.setGain(listOf(c), 1, 0.5)[0]
        assertEquals(0.5, g.gainAt(100.0), 1e-9)
        assertEquals(0.25, g.gainAt(750.0), 1e-9)
        assertEquals(-6.0206, g.gainDb, 1e-3)
        // 切っても両方に引き継がれる
        val (a, b) = EditOps.splitClip(g, 400, 2)
        assertEquals(0.5, a.gain, 1e-9)
        assertEquals(0.5, b.gain, 1e-9)
        // 無音判定にも効く
        val peaks = Peaks.build(ShortArray(100) { -10000 }, ShortArray(100) { 10000 })
        val one = listOf(Clip(1, 0, 25600, 0, gain = 0.0001))
        assertEquals(1, Silence.compute(one, peaks, 25600, -60.0, -40.0, 0.125).silent.size)
    }

    /** 印の位置（端数つき）で切って後ろを捨てても、その印は残る。 */
    @Test
    fun markerSurvivesCutAtItsPosition() {
        val l = LoopInfo(start = 100.4, period = 5000.3, count = 2, score = 1.0)
        var next = 5L
        val sp = EditOps.split(listOf(Clip(1, 0, 60_000, 0)), Math.round(100.4 + 2 * 5000.3), null) { next++ }!!
        for (cs in listOf(sp, listOf(sp[0]), listOf(sp[1]))) {
            assertEquals(1, Markers.build(cs, listOf(l), null, 1000).count { it.label == "ループ1の2回目終了" })
        }
    }
}
