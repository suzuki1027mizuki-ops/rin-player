package com.rin.audioeditor.download

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class Id3Test {
    private fun frame(id: String, data: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(id.toByteArray())
        val n = data.size
        o.write(byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()))
        o.write(byteArrayOf(0, 0))
        o.write(data)
        return o.toByteArray()
    }

    private fun tag(vararg frames: ByteArray, padding: Int = 100): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        body.write(ByteArray(padding))
        val n = body.size()
        val o = ByteArrayOutputStream()
        o.write("ID3".toByteArray()); o.write(3); o.write(0); o.write(0)
        o.write(byteArrayOf(((n shr 21) and 0x7f).toByte(), ((n shr 14) and 0x7f).toByte(), ((n shr 7) and 0x7f).toByte(), (n and 0x7f).toByte()))
        body.writeTo(o)
        return o.toByteArray()
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun replacesTextAndKeepsOtherFramesAndAudio() {
        val uslt = byteArrayOf(0) + "eng".toByteArray() + byteArrayOf(0) + "la la la\r\nline 2".toByteArray()
        val apic = byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + ByteArray(500) { (it * 7).toByte() }
        val audio = ByteArray(20_000) { (it * 31 + 5).toByte() }
        val src = File.createTempFile("id3", ".mp3")
        val dst = File.createTempFile("id3out", ".mp3")
        try {
            src.writeBytes(tag(frame("TIT2", byteArrayOf(0) + "Old".toByteArray()), frame("USLT", uslt), frame("APIC", apic), frame("TYER", byteArrayOf(0) + "1999".toByteArray())) + audio)
            assertTrue(Id3.rewrite(src, dst, linkedMapOf("title" to "新しい曲名", "date" to "", "genre" to "Pop")))
            val out = dst.readBytes()
            // 音声はそのまま最後に残る
            assertArrayEquals(audio, out.copyOfRange(out.size - audio.size, out.size))
            assertTrue(indexOf(out, frame("USLT", uslt)) > 0)
            assertTrue(indexOf(out, frame("APIC", apic)) > 0)
            assertFalse(indexOf(out, "Old".toByteArray()) > 0)
            assertFalse(indexOf(out, "TYER".toByteArray()) > 0)
            assertTrue(indexOf(out, "新しい曲名".toByteArray(Charsets.UTF_16LE)) > 0)
            assertTrue(indexOf(out, "TCON".toByteArray()) > 0)
            // もう一度書き換えても壊れない
            val dst2 = File.createTempFile("id3out2", ".mp3")
            assertTrue(Id3.rewrite(dst, dst2, mapOf("title" to "x")))
            val out2 = dst2.readBytes()
            assertArrayEquals(audio, out2.copyOfRange(out2.size - audio.size, out2.size))
            assertTrue(indexOf(out2, frame("USLT", uslt)) > 0)
            dst2.delete()
        } finally {
            src.delete(); dst.delete()
        }
    }

    @Test
    fun addsTagWhenNone() {
        val audio = ByteArray(5000) { (it xor 0x55).toByte() }
        val src = File.createTempFile("noid3", ".mp3")
        val dst = File.createTempFile("noid3out", ".mp3")
        try {
            src.writeBytes(audio)
            assertTrue(Id3.rewrite(src, dst, mapOf("title" to "T", "artist" to "A")))
            val out = dst.readBytes()
            assertEquals('I'.code.toByte(), out[0])
            assertArrayEquals(audio, out.copyOfRange(out.size - audio.size, out.size))
        } finally {
            src.delete(); dst.delete()
        }
    }

    /** 実ファイルでの確認（-Did3.real=パス を付けたときだけ） */
    @Test
    fun realFile() {
        val path = System.getProperty("id3.real") ?: return
        val src = File(path)
        val dst = File.createTempFile("real", ".mp3")
        try {
            val before = src.readBytes()
            assertTrue(Id3.rewrite(src, dst, mapOf("title" to "RinTagTest")))
            val after = dst.readBytes()
            val uslt = indexOf(before, "USLT".toByteArray())
            if (uslt > 0) assertTrue(indexOf(after, "USLT".toByteArray()) > 0)
            assertArrayEquals(before.copyOfRange(before.size - 100_000, before.size), after.copyOfRange(after.size - 100_000, after.size))
        } finally {
            dst.delete()
        }
    }
}
