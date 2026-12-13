package com.rin.audioeditor

import com.rin.audioeditor.audio.Mp3Writer
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 動作確認用の MP3 を作る道具（通常のテストでは何もしない）。
 * 環境変数 RIN_WAV_IN（16bit ステレオ 44.1kHz の WAV）と RIN_MP3_OUT を指定したときだけ動く。
 */
class Mp3SampleTool {
    @Test
    fun convert() {
        val inPath = System.getenv("RIN_WAV_IN")
        val outPath = System.getenv("RIN_MP3_OUT")
        assumeTrue(inPath != null && outPath != null)
        val bytes = File(inPath!!).readBytes()
        val pcm = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = pcm.remaining() / 2
        Mp3Writer.write(File(outPath!!), 44100, 2, 192, frames.toLong(), { start, n, out ->
            for (i in 0 until n * 2) {
                val p = (start * 2 + i).toInt()
                out[i] = if (p < frames * 2) pcm.get(p) else 0
            }
        })
    }
}
