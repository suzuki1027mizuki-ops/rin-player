package com.rin.audioeditor.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class EqTest {
    private fun sine(freq: Double, amp: Double, frames: Int, sr: Int = 44100): ShortArray =
        ShortArray(frames * 2) { i -> (amp * sin(2 * PI * freq * (i / 2) / sr)).toInt().toShort() }

    private fun run(p: EqProcessor, input: ShortArray): ShortArray {
        val buf = ByteBuffer.allocateDirect(input.size * 2).order(ByteOrder.nativeOrder())
        input.forEach { buf.putShort(it) }
        buf.flip()
        p.queueInput(buf)
        val out = p.output
        return ShortArray(out.remaining() / 2) { out.getShort() }
    }

    private fun rms(a: ShortArray, from: Int): Double {
        var s = 0.0
        for (i in from until a.size) s += a[i].toDouble() * a[i]
        return sqrt(s / (a.size - from))
    }

    private fun processor(): EqProcessor = EqProcessor().also {
        it.configure(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
        it.flush()
    }

    @Test
    fun offPassesThroughUnchanged() {
        Eq.setEnabled(false)
        Eq.setBands(10)
        Eq.usePreset(Eq.presets.first())
        val input = sine(100.0, 8000.0, 4410)
        assertArrayEquals(input, run(processor(), input))
    }

    @Test
    fun boostsTheBandAndLeavesOthers() {
        Eq.setBands(10)
        Eq.flat()
        Eq.setGain(5, 6f) // 1kHz +6dB
        Eq.setEnabled(true)
        val p = processor()
        val lo = sine(1000.0, 4000.0, 44100)
        val out = run(p, lo)
        val ratio = rms(out, 8820) / rms(lo, 8820)
        assertEquals(2.0, ratio, 0.1)
        // 遠い周波数はほぼそのまま
        val far = sine(60.0, 4000.0, 44100)
        val r2 = rms(run(p, far), 8820) / rms(far, 8820)
        assertEquals(1.0, r2, 0.05)
        Eq.setEnabled(false)
    }

    @Test
    fun flatIsUnity() {
        Eq.setBands(31)
        Eq.flat()
        Eq.setEnabled(true)
        val input = sine(440.0, 10000.0, 4410)
        val out = run(processor(), input)
        for (i in input.indices) assertTrue(kotlin.math.abs(input[i] - out[i]) <= 1)
        Eq.setEnabled(false)
    }

    @Test
    fun limiterNeverWraps() {
        var prev = Short.MIN_VALUE.toInt()
        var v = -2_000_000.0
        while (v <= 2_000_000.0) {
            val y = EqProcessor.soft(v).toInt()
            assertTrue(y >= prev) // 大きくすると小さくならない（折り返さない）
            prev = y
            v += if (kotlin.math.abs(v) < 40000) 7.0 else 997.0
        }
        assertTrue(EqProcessor.soft(1e7) >= 32760)
        assertTrue(EqProcessor.soft(-1e7) <= -32760)
        assertEquals(12345, EqProcessor.soft(12345.0).toInt())
    }

    @Test
    fun loudBoostStaysFinite() {
        Eq.setBands(5)
        Eq.flat()
        for (b in 0 until 5) Eq.setGain(b, 12f)
        Eq.setEnabled(true)
        val out = run(processor(), sine(250.0, 30000.0, 22050))
        assertTrue(out.maxOf { kotlin.math.abs(it.toInt()) } in 30000..32767)
        Eq.flat()
        Eq.setEnabled(false)
    }

    @Test
    fun changingBandCountKeepsTheCurve() {
        Eq.setBands(10)
        Eq.flat()
        Eq.setGain(0, 6f); Eq.setGain(1, 6f)
        Eq.setBands(31)
        assertEquals(6f, Eq.gain(0), 0.01f) // 20Hz
        assertEquals(0f, Eq.gain(30), 0.01f) // 20kHz
        Eq.setBands(5)
        assertEquals(6f, Eq.gain(0), 0.6f) // 60Hz
        Eq.flat()
    }
}
