package com.rin.audioeditor.audio

import com.rin.audioeditor.edit.Clip

/** タイムライン（クリップの並び＋フェード）を PCM に書き出す。重なった部分は足し算。 */
object Renderer {
    fun render(pcm: PcmFile, clips: List<Clip>, start: Long, n: Int, acc: FloatArray, out: ShortArray) {
        val ch = pcm.channels
        val total = n * ch
        java.util.Arrays.fill(acc, 0, total, 0f)
        val end = start + n
        for (c in clips) {
            val s = maxOf(start, c.tlStart)
            val e = minOf(end, c.tlEnd)
            if (e <= s) continue
            val plain = c.fadeIn == null && c.fadeOut == null
            var t = s
            while (t < e) {
                val local = t - c.tlStart
                val g = if (plain) c.gain.toFloat() else c.gainAt(local.toDouble()).toFloat()
                if (g != 0f) {
                    val src = c.srcStart + local
                    val o = ((t - start) * ch).toInt()
                    for (k in 0 until ch) acc[o + k] += pcm.sample(src, k) * g
                }
                t++
            }
        }
        for (i in 0 until total) {
            val v = acc[i]
            out[i] = (if (v > 32767f) 32767f else if (v < -32768f) -32768f else v).toInt().toShort()
        }
    }
}
