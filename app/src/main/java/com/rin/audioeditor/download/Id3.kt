package com.rin.audioeditor.download

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * MP3 の ID3v2 タグを書き換える。指定した文字のタグ（曲名など）だけを差し替え、
 * それ以外のフレーム（歌詞・ジャケットなど）と音声部分はバイト単位でそのまま残す。
 * 扱えない形式（v2.2・非同期化つきなど）のときは false を返す。
 */
object Id3 {
    private class Frame(val id: String, val flags: ByteArray, val data: ByteArray)

    private fun frameIds(key: String, major: Int): List<String> = when (key) {
        "title" -> listOf("TIT2")
        "artist" -> listOf("TPE1")
        "album" -> listOf("TALB")
        "album_artist" -> listOf("TPE2")
        "track" -> listOf("TRCK")
        "genre" -> listOf("TCON")
        "date" -> if (major == 4) listOf("TDRC", "TYER") else listOf("TYER", "TDRC", "TDAT")
        else -> emptyList()
    }

    private fun syncsafe(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0x7f) shl 21) or ((b[o + 1].toInt() and 0x7f) shl 14) or ((b[o + 2].toInt() and 0x7f) shl 7) or (b[o + 3].toInt() and 0x7f)

    private fun be(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    private fun putSyncsafe(out: ByteArrayOutputStream, v: Int) {
        out.write((v shr 21) and 0x7f); out.write((v shr 14) and 0x7f); out.write((v shr 7) and 0x7f); out.write(v and 0x7f)
    }

    private fun putBe(out: ByteArrayOutputStream, v: Int) {
        out.write((v shr 24) and 0xff); out.write((v shr 16) and 0xff); out.write((v shr 8) and 0xff); out.write(v and 0xff)
    }

    private fun textData(value: String, major: Int): ByteArray {
        val o = ByteArrayOutputStream()
        if (major == 4) {
            o.write(3) // UTF-8
            o.write(value.toByteArray(Charsets.UTF_8))
        } else {
            o.write(1) // UTF-16（BOM つき）
            o.write(0xFF); o.write(0xFE)
            o.write(value.toByteArray(Charsets.UTF_16LE))
            o.write(0); o.write(0)
        }
        return o.toByteArray()
    }

    fun rewrite(src: File, dst: File, tags: Map<String, String>): Boolean {
        RandomAccessFile(src, "r").use { f ->
            val len = f.length()
            val h = ByteArray(10)
            var major = 3
            var audioStart = 0L
            val frames = ArrayList<Frame>()
            if (len >= 10) f.readFully(h)
            if (len >= 10 && h[0] == 'I'.code.toByte() && h[1] == 'D'.code.toByte() && h[2] == '3'.code.toByte()) {
                major = h[3].toInt()
                if (major != 3 && major != 4) return false
                val flags = h[5].toInt() and 0xff
                if (flags and 0x80 != 0) return false // 非同期化
                val size = syncsafe(h, 6)
                audioStart = 10L + size + if (major == 4 && flags and 0x10 != 0) 10 else 0
                if (audioStart > len) return false
                val body = ByteArray(size)
                f.seek(10)
                f.readFully(body)
                var p = 0
                if (flags and 0x40 != 0) {
                    // 拡張ヘッダーは読み飛ばす（書き出すときは付けない）
                    p = if (major == 4) syncsafe(body, 0) else be(body, 0) + 4
                }
                while (p + 10 <= body.size) {
                    if (body[p].toInt() == 0) break // ここから先は詰め物
                    val id = String(body, p, 4, Charsets.ISO_8859_1)
                    if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) return false
                    val fsize = if (major == 4) syncsafe(body, p + 4) else be(body, p + 4)
                    if (fsize < 0 || p + 10 + fsize > body.size) return false
                    frames += Frame(id, body.copyOfRange(p + 8, p + 10), body.copyOfRange(p + 10, p + 10 + fsize))
                    p += 10 + fsize
                }
            }
            // 指定されたタグを差し替える（空なら消す）
            for ((k, v) in tags) {
                val ids = frameIds(k, major)
                if (ids.isEmpty()) continue
                frames.removeAll { it.id in ids }
                if (v.isNotEmpty()) frames += Frame(ids[0], byteArrayOf(0, 0), textData(v, major))
            }
            val body = ByteArrayOutputStream()
            for (fr in frames) {
                body.write(fr.id.toByteArray(Charsets.ISO_8859_1))
                if (major == 4) putSyncsafe(body, fr.data.size) else putBe(body, fr.data.size)
                body.write(fr.flags)
                body.write(fr.data)
            }
            body.write(ByteArray(1024)) // 次に書き換えるときのための余白
            val out = ByteArrayOutputStream()
            out.write("ID3".toByteArray(Charsets.ISO_8859_1))
            out.write(major); out.write(0); out.write(0)
            putSyncsafe(out, body.size())
            body.writeTo(out)
            dst.outputStream().buffered().use { o ->
                out.writeTo(o)
                f.seek(audioStart)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = f.read(buf)
                    if (n < 0) break
                    o.write(buf, 0, n)
                }
            }
            return true
        }
    }
}
