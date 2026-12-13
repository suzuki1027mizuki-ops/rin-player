package com.rin.audioeditor.download

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/** yt-dlp と一緒に入っている ffmpeg を直接使う（タグの書き換え・歌詞の読み取りなど）。 */
object Tools {
    class Result(val code: Int, val out: String)

    /** ffmpeg を実行する。バックグラウンドで呼ぶこと。 */
    fun ffmpeg(ctx: Context, args: List<String>, timeoutSec: Long = 120): Result {
        Downloads.ensureInit(ctx)
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val pkg = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        val pb = ProcessBuilder(listOf(bin.absolutePath, "-hide_banner", "-nostdin") + args).redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = "${pkg.absolutePath}/python/usr/lib:${pkg.absolutePath}/ffmpeg/usr/lib"
        pb.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
        val p = pb.start()
        val out = StringBuilder()
        // 改行コードはそのまま残す（歌詞タグの CR+LF を行の区切りと取り違えないよう、行単位では読まない）
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(8192)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        if (out.length < 400_000) out.appendRange(buf, 0, n)
                    }
                }
            }
        }
        reader.start()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroy()
            reader.join(1000)
            return Result(-1, out.toString())
        }
        reader.join(2000)
        return Result(p.exitValue(), out.toString())
    }

    /**
     * src のタグを書き換えて dst に書き出す（音声は再エンコードしない）。空文字のタグは消す。
     * 成功したら true。
     */
    fun writeTags(ctx: Context, src: File, dst: File, tags: Map<String, String>): Boolean {
        val ext = src.extension.lowercase()
        // MP3 は ffmpeg を通すと歌詞（USLT）などが消えるので、ID3 を直接書き換える
        if (ext == "mp3") {
            dst.delete()
            if (runCatching { Id3.rewrite(src, dst, tags) }.getOrDefault(false) && dst.length() > 0) return true
        }
        val args = ArrayList<String>()
        args += listOf("-y", "-loglevel", "error", "-i", src.absolutePath, "-map", "0", "-c", "copy", "-map_metadata", "0")
        val perStream = ext == "opus" || ext == "ogg"
        if (perStream) args += listOf("-map_metadata:s:a", "0:s:a")
        for ((k, v) in tags) {
            args += listOf("-metadata", "$k=$v")
            if (perStream) args += listOf("-metadata:s:a:0", "$k=$v")
        }
        if (ext == "mp3") args += listOf("-id3v2_version", "3")
        if (ext == "m4a" || ext == "mp4") args += listOf("-movflags", "+faststart")
        args += dst.absolutePath
        dst.delete()
        val r = runCatching { ffmpeg(ctx, args) }.getOrNull()
        return r != null && r.code == 0 && dst.length() > 0
    }

    /** ファイルのタグ（小文字のキー → 値）を読む。 */
    fun readTags(ctx: Context, src: String): Map<String, String> {
        val r = runCatching { ffmpeg(ctx, listOf("-loglevel", "error", "-i", src, "-f", "ffmetadata", "-"), 30) }.getOrNull() ?: return emptyMap()
        if (r.code != 0) return emptyMap()
        val map = LinkedHashMap<String, String>()
        var key: String? = null
        val value = StringBuilder()
        fun flush() {
            key?.let { map[it.lowercase()] = value.toString().replace("\r\n", "\n").trimEnd('\r') }
            key = null
            value.clear()
        }
        // ffmetadata 形式: key=value。改行は「\」でつながる。= ; # \ は \ でエスケープされる
        for (raw in r.out.split('\n')) {
            if (key != null) {
                val cont = raw.endsWith("\\") && !raw.endsWith("\\\\")
                value.append(unescape(if (cont) raw.dropLast(1) else raw))
                if (cont) value.append('\n') else flush()
                continue
            }
            if (raw.startsWith(";") || raw.startsWith("[") || !raw.contains('=')) continue
            val i = indexOfUnescaped(raw, '=')
            if (i <= 0) continue
            key = unescape(raw.substring(0, i))
            val rest = raw.substring(i + 1)
            val cont = rest.endsWith("\\") && !rest.endsWith("\\\\")
            value.append(unescape(if (cont) rest.dropLast(1) else rest))
            if (cont) value.append('\n') else flush()
        }
        flush()
        return map
    }

    private fun indexOfUnescaped(s: String, c: Char): Int {
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\') { i += 2; continue }
            if (s[i] == c) return i
            i++
        }
        return -1
    }

    private fun unescape(s: String): String {
        val b = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) { b.append(s[i + 1]); i += 2 } else { b.append(s[i]); i++ }
        }
        return b.toString()
    }
}
