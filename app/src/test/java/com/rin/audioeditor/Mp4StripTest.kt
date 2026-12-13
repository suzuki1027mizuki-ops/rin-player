package com.rin.audioeditor

import com.rin.audioeditor.audio.AacWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

class Mp4StripTest {
    private fun box(type: String, body: ByteArray): ByteArray {
        val bo = ByteArrayOutputStream()
        DataOutputStream(bo).apply { writeInt(8 + body.size); writeBytes(type); write(body) }
        return bo.toByteArray()
    }

    @Test
    fun metaBoxBecomesFree() {
        val moov = box("moov", box("mvhd", ByteArray(20)) + box("meta", "com.android.version".toByteArray()) + box("trak", ByteArray(12)))
        val data = box("ftyp", "mp42".toByteArray()) + moov + box("mdat", ByteArray(32))
        val f = File.createTempFile("strip", ".m4a")
        f.writeBytes(data)
        AacWriter.stripMp4Metadata(f)
        val out = f.readBytes()
        f.delete()
        assertEquals(data.size, out.size)
        val s = out.toString(Charsets.ISO_8859_1)
        assertFalse(s.contains("meta"))
        assertTrue(s.contains("free") && s.contains("trak") && s.contains("mdat"))
    }

    private fun full(type: String, version: Int, vararg ints: Int): ByteArray {
        val bo = ByteArrayOutputStream()
        DataOutputStream(bo).apply { writeInt(version shl 24); ints.forEach { writeInt(it) } }
        return box(type, bo.toByteArray())
    }

    /** 先頭のエンコーダ遅延と末尾の詰め物を飛ばす編集リストを、音声トラックに入れる。 */
    @Test
    fun editListSkipsEncoderDelay() {
        // mvhd: 作成, 変更, timescale=1000, duration ／ tkhd: 作成, 変更, track, 予約, duration ／ mdhd: 作成, 変更, timescale=48000, duration
        val trak = box("trak", full("tkhd", 0, 0, 0, 1, 0, 23130) + box("mdia", full("mdhd", 0, 0, 0, 48000, 1107968)))
        val moov = box("moov", full("mvhd", 0, 0, 0, 1000, 23130) + trak)
        val head = box("ftyp", "mp42".toByteArray()) + box("mdat", ByteArray(64))
        val f = File.createTempFile("elst", ".m4a")
        f.writeBytes(head + moov)
        assertTrue(AacWriter.addEditList(f, 2048, 1105632, 48000))
        val out = f.readBytes()
        assertFalse(AacWriter.addEditList(f, 2048, 1105632, 48000)) // 2回目は入れない
        f.delete()
        val bb = java.nio.ByteBuffer.wrap(out)
        // 音声データの位置は変わらない
        assertEquals(head.toList(), out.copyOf(head.size).toList())
        val moovAt = head.size
        assertEquals(out.size - moovAt, bb.getInt(moovAt))
        val s = out.toString(Charsets.ISO_8859_1)
        val e = s.indexOf("elst") - 4
        assertTrue(e > 0 && s.indexOf("edts") == e - 4)
        assertEquals(1, bb.getInt(e + 12)) // 項目数
        assertEquals(23034, bb.getInt(e + 16)) // 1105632 / 48000 秒 = 23034ms
        assertEquals(2048, bb.getInt(e + 20))
        // trak の大きさも増えている
        val t = s.indexOf("trak") - 4
        assertEquals(trak.size + 36, bb.getInt(t))
        // 長さの表示も飛ばした後の長さ
        val mv = s.indexOf("mvhd") - 4
        assertEquals(23034, bb.getInt(mv + 8 + 16))
    }
}
