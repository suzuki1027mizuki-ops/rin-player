package com.rin.audioeditor

import com.rin.audioeditor.audio.LoopDetector
import com.rin.audioeditor.audio.MonoReader
import com.rin.audioeditor.audio.Mp3Writer
import de.sciss.jump3r.lowlevel.LameDecoder
import de.sciss.jump3r.mp3.GetAudio
import de.sciss.jump3r.mp3.LameGlobalFlags
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class LoopDetectorTest {

    private class Note(val t: Double, val f: Double, val dur: Double, val amp: Double)

    private class ArrayReader(val data: FloatArray, override val sampleRate: Int) : MonoReader {
        override val frames: Long get() = data.size.toLong()
        override fun read(start: Long, out: FloatArray, n: Int) {
            for (i in 0 until n) {
                val p = start + i
                out[i] = if (p < 0 || p >= data.size) 0f else data[p.toInt()]
            }
        }
    }

    private fun randomNotes(rnd: Random, len: Double): List<Note> {
        val out = ArrayList<Note>()
        var t = 0.0
        while (t < len) {
            val semis = rnd.nextInt(0, 30)
            out += Note(t, 110.0 * Math.pow(2.0, semis / 12.0), rnd.nextDouble(0.25, 0.8), rnd.nextDouble(0.1, 0.25))
            if (rnd.nextDouble() < 0.4) {
                out += Note(t, 55.0 * Math.pow(2.0, rnd.nextInt(0, 12) / 12.0), 0.4, 0.2)
            }
            t += listOf(0.125, 0.25, 0.25, 0.375)[rnd.nextInt(4)]
        }
        return out.filter { it.t < len }
    }

    /** 連続時間の楽譜を評価する（ループは小数サンプル周期で厳密に同じ内容になる）。 */
    private fun eval(notes: List<Note>, tau: Double, len: Double): Double {
        var v = 0.0
        for (n in notes) {
            val dt = tau - n.t
            if (dt < 0 || dt > n.dur || tau >= len) continue
            val env = minOf(1.0, dt / 0.005) * exp(-dt * 4.0)
            val ph = 2 * PI * n.f * dt
            v += n.amp * env * (sin(ph) + 0.5 * sin(2 * ph) + 0.25 * sin(3 * ph))
        }
        return v
    }

    private fun render(
        sr: Int,
        intro: List<Note>, introLen: Double,
        body: List<Note>, bodyLen: Double,
        repeats: Double,
        noiseDb: Double,
    ): FloatArray {
        val total = introLen + bodyLen * repeats
        val n = (total * sr).toInt()
        val rnd = Random(7)
        val noise = Math.pow(10.0, noiseDb / 20.0)
        val introSorted = intro.sortedBy { it.t }
        val bodySorted = body.sortedBy { it.t }
        return FloatArray(n) { i ->
            val t = i.toDouble() / sr
            val v = if (t < introLen) {
                eval(introSorted.filter { abs(it.t - t) < 1.0 }, t, introLen)
            } else {
                val tau = (t - introLen) % bodyLen
                eval(bodySorted.filter { abs(it.t - tau) < 1.0 }, tau, bodyLen)
            }
            (v * 0.5 + (rnd.nextDouble() * 2 - 1) * noise).toFloat()
        }
    }

    @Test
    fun detectsFractionalLoop() {
        val sr = 48000
        val rnd = Random(1)
        val introLen = 8.3
        val bodyLen = 13.37777 // 642133.0 + 1/3 サンプル程度の小数周期
        val data = render(sr, randomNotes(rnd, introLen), introLen, randomNotes(rnd, bodyLen), bodyLen, 2.6, -40.0)
        val t0 = System.currentTimeMillis()
        val loops = LoopDetector(5.0).detect(ArrayReader(data, sr))
        println("time ${System.currentTimeMillis() - t0} ms")
        loops.forEach { println("start=${it.start / sr} period=${it.period} (${it.period / sr}s) count=${it.count} score=${it.score}") }
        val main = loops.minByOrNull { abs(it.period - bodyLen * sr) }
        assertTrue("no loop", main != null)
        main!!
        assertEquals(bodyLen * sr, main.period, 2.0)
        assertEquals(introLen * sr, main.start, 0.03 * sr)
        assertEquals(2, main.count)
    }

    @Test
    fun detectsSubLoops() {
        val sr = 44100
        val rnd = Random(2)
        val introLen = 6.0
        val aLen = 5.5
        val bLen = 7.2
        val a = randomNotes(rnd, aLen)
        val b = randomNotes(rnd, bLen)
        val body = a + a.map { Note(it.t + aLen, it.f, it.dur, it.amp) } + b.map { Note(it.t + 2 * aLen, it.f, it.dur, it.amp) }
        // A の末尾の音が A の2回目にかからないよう、境界をまたぐ音は切る
        val bodyLen = 2 * aLen + bLen
        val data = render(sr, randomNotes(rnd, introLen), introLen, body.filter {
            val seg = if (it.t < aLen) aLen else if (it.t < 2 * aLen) 2 * aLen else bodyLen
            it.t + it.dur <= seg
        }, bodyLen, 2.3, -45.0)
        val loops = LoopDetector(5.0).detect(ArrayReader(data, sr))
        loops.forEach { println("start=${it.start / sr} period=${it.period / sr}s count=${it.count}") }
        assertTrue("main loop", loops.any { abs(it.period - bodyLen * sr) < 3 && abs(it.start - introLen * sr) < 0.05 * sr })
        assertTrue("sub loop 1", loops.any { abs(it.period - aLen * sr) < 3 && abs(it.start - introLen * sr) < 0.05 * sr })
        assertTrue("sub loop 2", loops.any { abs(it.period - aLen * sr) < 3 && abs(it.start - (introLen + bodyLen) * sr) < 0.05 * sr })
    }

    /** 実際に MP3 に圧縮して戻した音声でも、小数周期のループを見つけられるか。 */
    @Test
    fun detectsLoopAfterMp3RoundTrip() {
        val sr = 44100
        val rnd = Random(3)
        val introLen = 7.1
        val bodyLen = 11.11113
        val data = render(sr, randomNotes(rnd, introLen), introLen, randomNotes(rnd, bodyLen), bodyLen, 2.4, -70.0)
        val mp3 = File.createTempFile("roundtrip", ".mp3")
        val t0 = System.currentTimeMillis()
        Mp3Writer.write(mp3, sr, 2, 128, data.size.toLong(), { start, n, out ->
            for (i in 0 until n) {
                val p = start + i
                val v = if (p < data.size) (data[p.toInt()] * 32767).toInt().coerceIn(-32768, 32767).toShort() else 0
                out[2 * i] = v; out[2 * i + 1] = v
            }
        })
        println("mp3 encode ${System.currentTimeMillis() - t0} ms, size=${mp3.length()}")
        val head = mp3.readBytes().copyOf(400).toString(Charsets.ISO_8859_1)
        assertTrue("info frame", head.contains("Info") || head.contains("Xing"))
        assertTrue("no id3", !head.startsWith("ID3"))

        // jump3r のデコーダで戻す（公開 API が貧弱なので内部を直接呼ぶ）
        val dec = LameDecoder(mp3.path)
        fun <T> field(name: String): T {
            val f = LameDecoder::class.java.getDeclaredField(name); f.isAccessible = true
            @Suppress("UNCHECKED_CAST") return f.get(dec) as T
        }
        val gaud = field<GetAudio>("gaud")
        val gfp = field<LameGlobalFlags>("gfp")
        val buf = field<Array<ShortArray>>("buffer")
        val pcm = ArrayList<Float>()
        while (true) {
            val n = gaud.get_audio16(gfp, buf)
            if (n <= 0) break
            for (i in 0 until n) pcm += buf[0][i] / 32768f
        }
        dec.close()
        mp3.delete()
        val decoded = pcm.toFloatArray()
        println("decoded ${decoded.size} frames (orig ${data.size})")
        assertTrue(decoded.size > data.size * 0.95)

        val loops = LoopDetector(5.0).detect(ArrayReader(decoded, sr))
        loops.forEach { println("mp3: start=${it.start / sr} period=${it.period} (${it.period / sr}s) count=${it.count}") }
        val main = loops.minByOrNull { abs(it.period - bodyLen * sr) }!!
        assertEquals(bodyLen * sr, main.period, 3.0)
        assertEquals(introLen * sr, main.start, 0.06 * sr)
        assertEquals(2, main.count)
    }
}
