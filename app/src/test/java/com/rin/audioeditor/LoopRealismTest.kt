package com.rin.audioeditor

import com.rin.audioeditor.audio.LoopDetector
import com.rin.audioeditor.audio.MonoReader
import com.rin.audioeditor.edit.LoopInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/** ドラム・ベース・和音・メロディを重ねた、実際のゲーム曲に近い合成音。 */
class Song(val sr: Int = 32000, val bar: Double = 2.00137) {
    val data = ArrayList<Float>()
    class Ev(val t: Double, val kind: Int, val f: Double, val dur: Double, val amp: Double, val seed: Int)

    /** 8小節の断片。backing が同じなら伴奏が同じ、melody が同じならメロディも同じ。 */
    fun phrase(backing: Int, melody: Int, melAmp: Double, bars: Int = 4, fillSeed: Int = 0, alter: Int = -1): List<Ev> {
        val out = ArrayList<Ev>()
        val rb = Random(backing * 1000 + 1)
        val rm = Random(melody * 1000 + 2)
        val scale = intArrayOf(0, 2, 4, 5, 7, 9, 11)
        var noteNo = 0
        for (b in 0 until bars) {
            val t0 = b * bar
            val root = scale[rb.nextInt(7)]
            for (s in 0 until 8) out += Ev(t0 + s * bar / 8, 0, 55.0 * 2.0.pow(root / 12.0), bar / 8, 0.22, 0)
            for (k in intArrayOf(0, 4, 7)) out += Ev(t0, 1, 220.0 * 2.0.pow((root + k) / 12.0), bar, 0.06, 0)
            for (s in 0 until 16) {
                val amp = if (s % 4 == 0) 0.12 else 0.06
                out += Ev(t0 + s * bar / 16, 2, 0.0, 0.05, amp, 5)
                if (s % 8 == 0) out += Ev(t0 + s * bar / 16, 3, 60.0, 0.2, 0.4, 0)
                if (s % 8 == 4) out += Ev(t0 + s * bar / 16, 2, 0.0, 0.15, 0.3, 9)
            }
            var t = 0.0
            while (t < bar - 0.01) {
                var f = 440.0 * 2.0.pow((scale[rm.nextInt(7)] + 12 * rm.nextInt(2)) / 12.0)
                val d = listOf(1, 2, 2, 4)[rm.nextInt(4)] * bar / 16
                // alter 番目の音だけ高さを変える（1音だけ違う繰り返し）
                if (noteNo++ == alter) f *= 2.0.pow(3 / 12.0)
                out += Ev(t0 + t, 1, f, d, melAmp, 0)
                t += d
            }
            if (fillSeed != 0 && b == bars - 1) {
                val rf = Random(fillSeed)
                for (s in 8 until 16) out += Ev(t0 + s * bar / 16, 1, 300.0 * 2.0.pow(rf.nextInt(24) / 12.0), bar / 16, 0.2, 0)
            }
        }
        return out
    }

    /** 断片を len 秒ぶん末尾に足す（小数サンプル位置を保つため全体の時刻で評価する）。 */
    private val events = ArrayList<Ev>()
    var len = 0.0
    fun add(p: List<Ev>, d: Double) {
        for (e in p) if (e.t < d) events += Ev(e.t + len, e.kind, e.f, minOf(e.dur, d - e.t), e.amp, e.seed)
        len += d
    }

    fun render(noiseDb: Double = -60.0, fadeOut: Double = 0.0): FloatArray {
        val n = (len * sr).toInt()
        val o = FloatArray(n)
        for (e in events) {
            val i0 = kotlin.math.ceil(e.t * sr).toInt()
            val i1 = minOf(n, ((e.t + e.dur) * sr).toInt())
            val noise = if (e.kind == 2) Random(e.seed).let { r -> FloatArray(4096) { (r.nextFloat() * 2 - 1) } } else null
            for (i in i0 until i1) {
                val dt = i.toDouble() / sr - e.t
                val env = minOf(1.0, dt / 0.004) * minOf(1.0, (e.dur - dt) / 0.004)
                o[i] += (e.amp * env * when (e.kind) {
                    0 -> sin(2 * PI * e.f * dt) + 0.4 * sin(4 * PI * e.f * dt)
                    1 -> exp(-1.5 * dt) * (sin(2 * PI * e.f * dt) + 0.5 * sin(4 * PI * e.f * dt) + 0.3 * sin(6 * PI * e.f * dt))
                    2 -> {
                        val p = dt * 16000; val k = p.toInt(); val fr = p - k
                        exp(-dt * 25) * (noise!![k % 4096] * (1 - fr) + noise[(k + 1) % 4096] * fr)
                    }
                    else -> exp(-dt * 15) * sin(2 * PI * e.f * dt)
                } * 0.5).toFloat()
            }
        }
        val rnd = Random(3)
        val nl = 10.0.pow(noiseDb / 20).toFloat()
        for (i in 0 until n) {
            val left = (n - i).toDouble() / sr
            val g = if (fadeOut > 0 && left < fadeOut) (left / fadeOut).toFloat() else 1f
            o[i] = (o[i] * 0.8f + (rnd.nextFloat() * 2 - 1) * nl) * g
        }
        return o
    }
}

class ArrayMono(val data: FloatArray, override val sampleRate: Int) : MonoReader {
    override val frames: Long get() = data.size.toLong()
    override fun read(start: Long, out: FloatArray, n: Int) {
        for (i in 0 until n) {
            val p = start + i
            out[i] = if (p < 0 || p >= data.size) 0f else data[p.toInt()]
        }
    }
}

class LoopRealismTest {
    private fun run(name: String, s: Song, d: FloatArray, strictness: Int = 1): List<LoopInfo> {
        val t = System.currentTimeMillis()
        val l = LoopDetector(5.0, strictness).detect(ArrayMono(d, s.sr))
        println("[$name] len=${s.len} ${System.currentTimeMillis() - t}ms")
        l.forEach { println("   start=%.3f period=%.4f count=%d end=%.3f group=%d score=%.3f".format(it.start / s.sr, it.period / s.sr, it.count, it.end / s.sr, it.group, it.score)) }
        return l
    }

    private fun expect(name: String, s: Song, d: FloatArray, vararg ex: DoubleArray, tol: Double = 0.03) {
        val l = run(name, s, d)
        assertEquals("$name 件数", ex.size, l.size)
        for ((e, g) in ex.zip(l)) {
            assertEquals("$name 開始", e[0], g.start / s.sr, tol)
            assertEquals("$name 周期", e[1], g.period / s.sr, 0.001)
            assertEquals("$name 終わり", e[2], g.end / s.sr, tol)
        }
    }

    /** jump3r で実際に圧縮→展開する。 */
    private fun mp3(d: FloatArray, sr: Int, kbps: Int): FloatArray {
        val f = java.io.File.createTempFile("roundtrip", ".mp3")
        com.rin.audioeditor.audio.Mp3Writer.write(f, sr, 2, kbps, d.size.toLong(), { start, n, out ->
            for (i in 0 until n) {
                val p = start + i
                val v = if (p < d.size) (d[p.toInt()] * 32767).toInt().coerceIn(-32768, 32767).toShort() else 0
                out[2 * i] = v; out[2 * i + 1] = v
            }
        })
        val dec = de.sciss.jump3r.lowlevel.LameDecoder(f.path)
        fun <T> field(name: String): T {
            val fl = dec.javaClass.getDeclaredField(name); fl.isAccessible = true
            @Suppress("UNCHECKED_CAST") return fl.get(dec) as T
        }
        val gaud = field<de.sciss.jump3r.mp3.GetAudio>("gaud")
        val gfp = field<de.sciss.jump3r.mp3.LameGlobalFlags>("gfp")
        val buf = field<Array<ShortArray>>("buffer")
        val pcm = ArrayList<Float>()
        while (true) {
            val n = gaud.get_audio16(gfp, buf)
            if (n <= 0) break
            for (i in 0 until n) pcm += buf[0][i] / 32768f
        }
        dec.close(); f.delete()
        return pcm.toFloatArray()
    }

    private fun partialSong(): Song {
        val s = Song(); val L = 8 * s.bar
        s.add(s.phrase(9, 9, 0.2), 4 * s.bar)
        repeat(2) { s.add(s.phrase(1, 1, 0.15, 8), L) }
        s.add(s.phrase(1, 1, 0.15, 8), 0.8 * L)
        s.add(s.phrase(5, 6, 0.2), 3 * s.bar)
        return s
    }

    /** 伴奏が同じでもメロディが違えば、別の内容として扱う。 */
    @Test
    fun sameBackingDifferentMelody() {
        for (amp in listOf(0.25, 0.12, 0.06)) for (kbps in listOf(0, 128, 64)) {
            val s = Song(); val l = 4 * s.bar
            repeat(2) { s.add(s.phrase(1, 1, amp), l); s.add(s.phrase(1, 2, amp), l) }
            val d = s.render()
            expect("伴奏だけ同じ amp=$amp mp3=$kbps", s, if (kbps == 0) d else mp3(d, s.sr, kbps), doubleArrayOf(0.0, 2 * l, 4 * l), tol = 0.25)
        }
        val s2 = Song()
        for (i in 1..6) s2.add(s2.phrase(1, i + 20, 0.1), 4 * s2.bar)
        expect("メロディが毎回違う", s2, s2.render())
        val s3 = Song()
        for (i in 1..8) s3.add(s3.phrase(i, i + 20, 0.15), 4 * s3.bar)
        expect("ループなし", s3, s3.render())
    }

    /** 最後の1秒だけ違う2つの区間を「同じ」とみなさない。 */
    @Test
    fun differentFill() {
        val s = Song(); val l = 4 * s.bar
        repeat(2) { s.add(s.phrase(1, 1, 0.15, fillSeed = 11), l); s.add(s.phrase(1, 1, 0.15, fillSeed = 22), l) }
        expect("最後の1秒だけ違う", s, s.render(), doubleArrayOf(0.0, 2 * l, 4 * l))
    }

    @Test
    fun partialEnd() {
        val s = partialSong()
        val ex = doubleArrayOf(4 * s.bar, 16.01096, 4 * s.bar + 2.8 * 16.01096)
        for (nd in listOf(-60.0, -35.0)) expect("2.8周 雑音$nd", s, s.render(nd), ex)
        for (k in listOf(320, 128, 96, 64)) expect("2.8周 MP3 $k", s, mp3(s.render(), s.sr, k), ex, tol = 0.06)
        val l = run("2.8周", s, s.render()).single()
        assertEquals(2, l.count)
        assertTrue(l.hasPartial(s.sr))
        // 短い効果音が1回重なっただけなら途切れない
        val d = s.render()
        for (i in 0 until 6000) d[(30.0 * s.sr).toInt() + i] += (0.15 * sin(2 * PI * 1800.0 * i / s.sr)).toFloat()
        // 効果音で途切れたものをつなぐのは「ゆるい」のときだけ
        val g = run("2.8周＋効果音 ゆるい", s, d, 0)
        assertEquals(1, g.size); assertEquals(ex[2], g[0].end / s.sr, 0.03)
    }

    /** メロディが1音だけ違う繰り返しはループではない（伴奏・ほかの音は全部同じ）。 */
    @Test
    fun oneNoteDifferent() {
        for (amp in listOf(0.15, 0.08, 0.03, 0.012)) for (kbps in listOf(0, 128).filter { amp > 0.02 || it == 0 }) for (note in listOf(9, 20)) {
            val s = Song(); val l = 4 * s.bar
            s.add(s.phrase(9, 9, 0.2), 2 * s.bar)
            s.add(s.phrase(1, 1, amp), l)
            s.add(s.phrase(1, 1, amp, alter = note), l)
            s.add(s.phrase(5, 6, 0.2), 3 * s.bar)
            val d = s.render()
            expect("1音だけ違う amp=$amp mp3=$kbps note=$note", s, if (kbps == 0) d else mp3(d, s.sr, kbps))
        }
        // 1音違いの2周の後にちゃんと同じ周が来るなら、その2周だけがループ
        val s = Song(); val l = 4 * s.bar
        s.add(s.phrase(9, 9, 0.2), 2 * s.bar)
        s.add(s.phrase(1, 1, 0.12), l)
        s.add(s.phrase(1, 1, 0.12, alter = 14), l)
        s.add(s.phrase(1, 1, 0.12, alter = 14), l)
        s.add(s.phrase(5, 6, 0.2), 3 * s.bar)
        // 1周目の、変えた音より後ろは2周目以降と同じなので、ループはその音の直後から始まる
        val alt = s.phrase(1, 1, 0.12, alter = 14).zip(s.phrase(1, 1, 0.12)).first { (x, y) -> x.f != y.f }.first
        val st = 2 * s.bar + alt.t + alt.dur
        expect("1音違い→同じ", s, s.render(), doubleArrayOf(st, l, 2 * s.bar + 3 * l), tol = 0.05)
    }

    /** 外側のループの2周目に現れる同じ繰り返しは、1周目のものと同じ番号（group）になる。 */
    @Test
    fun nestedLoopsShareNumber() {
        val s = Song(); val a = 4 * s.bar
        s.add(s.phrase(9, 9, 0.2), 2 * s.bar)
        repeat(2) {
            repeat(2) { s.add(s.phrase(1, 1, 0.15), a) }
            s.add(s.phrase(3, 4, 0.15), a)
        }
        val t = 2 * s.bar
        val ex = arrayOf(doubleArrayOf(t, 3 * a, t + 6 * a), doubleArrayOf(t, a, t + 2 * a), doubleArrayOf(t + 3 * a, a, t + 5 * a))
        for (k in listOf(0, 128, 64)) expect("AAB AAB mp3=$k", s, if (k == 0) s.render() else mp3(s.render(), s.sr, k), *ex, tol = 0.06)
        assertEquals(listOf(0, 1, 1), run("AAB AAB", s, s.render()).map { it.group })
    }

    @Test
    fun wholeLoops() {
        val s = Song(); val l = 4 * s.bar
        repeat(4) { s.add(s.phrase(1, 1, 0.15), l) }
        s.add(s.phrase(1, 1, 0.15), 0.5 * l)
        val r = run("4.5周・最後フェード", s, s.render(fadeOut = 6.0)).single()
        assertEquals(4, r.count)
        val s4 = Song()
        s4.add(s4.phrase(9, 9, 0.2), 2 * s4.bar)
        repeat(2) { s4.add(s4.phrase(1, 1, 0.15), l) }
        s4.add(emptyList(), 3.0)
        expect("2.0周＋無音", s4, s4.render(-90.0), doubleArrayOf(2 * s4.bar, l, 2 * s4.bar + 2 * l))
        val s5 = Song()
        s5.add(s5.phrase(9, 9, 0.2), 2 * s5.bar)
        repeat(3) { s5.add(s5.phrase(1, 1, 0.15), l) }
        s5.add(s5.phrase(1, 1, 0.15), 0.4)
        s5.add(s5.phrase(5, 6, 0.2), 3 * s5.bar)
        expect("3.05周", s5, s5.render(), doubleArrayOf(2 * s5.bar, l, 2 * s5.bar + 3 * l + 0.4))
    }

    /** 5分の曲でも現実的な時間で終わるか（目安の表示だけ）。 */
    @Test
    fun longSongTiming() {
        val s = Song(sr = 48000)
        s.add(s.phrase(9, 9, 0.2, 4), 4 * s.bar)
        repeat(3) { for (p in 1..11) s.add(s.phrase(p % 5, p, 0.15), 4 * s.bar) }
        run("長い曲", s, s.render())
    }
}
