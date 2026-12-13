package com.rin.audioeditor.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel

/**
 * デコード済み音声（16bit リトルエンディアン、チャンネル交互）をメモリマップして読む。
 * Java ヒープを使わないので長い音声でも大丈夫。絶対位置の get だけ使うので複数スレッドから読んでよい。
 */
class PcmFile(file: File, val channels: Int, val sampleRate: Int) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    private val buf: ShortBuffer
    val frames: Long

    init {
        val size = raf.length()
        frames = size / (2L * channels)
        buf = if (size == 0L) {
            ShortBuffer.allocate(0)
        } else {
            raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
                .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        }
    }

    fun sample(frame: Long, ch: Int): Int =
        if (frame < 0 || frame >= frames) 0 else buf.get((frame * channels + ch).toInt()).toInt()

    /** [s0, s1) の最小・最大（-1〜1）。 */
    fun minMaxRaw(s0: Long, s1: Long, out: FloatArray) {
        val a = maxOf(0L, s0)
        val b = minOf(frames, maxOf(s1, s0 + 1))
        var mn = 0
        var mx = 0
        var any = false
        var f = a
        while (f < b) {
            val base = (f * channels).toInt()
            for (c in 0 until channels) {
                val v = buf.get(base + c).toInt()
                if (!any) {
                    mn = v; mx = v; any = true
                } else {
                    if (v < mn) mn = v
                    if (v > mx) mx = v
                }
            }
            f++
        }
        out[0] = mn / 32768f
        out[1] = mx / 32768f
    }

    fun monoReader(): MonoReader = object : MonoReader {
        override val frames: Long get() = this@PcmFile.frames
        override val sampleRate: Int get() = this@PcmFile.sampleRate
        override fun read(start: Long, out: FloatArray, n: Int) {
            val inv = 1f / (32768f * channels)
            for (i in 0 until n) {
                val f = start + i
                if (f < 0 || f >= this@PcmFile.frames) {
                    out[i] = 0f
                } else {
                    val base = (f * channels).toInt()
                    var s = 0
                    for (c in 0 until channels) s += buf.get(base + c)
                    out[i] = s * inv
                }
            }
        }
    }

    override fun close() {
        raf.close()
    }
}
