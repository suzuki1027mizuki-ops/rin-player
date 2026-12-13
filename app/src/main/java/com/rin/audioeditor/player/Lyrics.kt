package com.rin.audioeditor.player

import android.content.Context
import android.net.Uri
import com.rin.audioeditor.download.Tools
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.math.abs

/**
 * 歌詞。探す順番：
 * 1. このアプリで保存したもの（貼り付け・ファイル・ネットから）
 * 2. 曲ファイルに埋め込まれた歌詞タグ
 * 3. 曲と同じ場所・同じ名前の .lrc ファイル
 */
object Lyrics {
    class Line(val timeMs: Long, val text: String)
    class Doc(val raw: String, val lines: List<Line>, val synced: Boolean, val source: String)

    /** ネット（lrclib.net）で見つかった候補 */
    class Candidate(val title: String, val artist: String, val album: String, val durationSec: Int, val synced: String?, val plain: String?) {
        val text: String get() = synced?.takeIf { it.isNotBlank() } ?: plain.orEmpty()
    }

    private lateinit var dir: File
    private val NONE = Doc("", emptyList(), false, "")
    private val mem = object : LinkedHashMap<Long, Doc>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Doc>?) = size > 50
    }

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "lyrics")
    }

    private fun file(id: Long) = File(dir, "$id.lrc")

    /** 歌詞を探す（バックグラウンドで呼ぶ）。無ければ null。 */
    fun load(ctx: Context, song: Song): Doc? {
        synchronized(mem) { mem[song.id] }?.let { return it.takeIf { d -> d !== NONE } }
        val d = loadSaved(song.id) ?: loadEmbedded(ctx, song) ?: loadSidecar(ctx, song)
        synchronized(mem) { mem[song.id] = d ?: NONE }
        return d
    }

    fun hasSaved(id: Long) = file(id).exists()

    private fun loadSaved(id: Long): Doc? =
        runCatching { file(id).takeIf { it.exists() }?.readText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { parse(it, "保存した歌詞") }

    private fun loadEmbedded(ctx: Context, song: Song): Doc? {
        val path = songPath(ctx, song) ?: return null
        val tags = Tools.readTags(ctx, path)
        val text = tags.entries.firstOrNull { (k, v) ->
            v.isNotBlank() && (k.startsWith("lyrics") || k == "unsyncedlyrics" || k == "uslt" || k == "syncedlyrics")
        }?.value ?: return null
        return parse(text, "曲ファイルの歌詞タグ")
    }

    private fun loadSidecar(ctx: Context, song: Song): Doc? {
        val path = songPath(ctx, song) ?: return null
        val lrc = File(path.substringBeforeLast('.') + ".lrc")
        val bytes = runCatching { lrc.takeIf { it.canRead() }?.readBytes() }.getOrNull() ?: return null
        return decode(bytes).takeIf { it.isNotBlank() }?.let { parse(it, lrc.name) }
    }

    private fun songPath(ctx: Context, song: Song): String? = runCatching {
        ctx.contentResolver.query(song.uri, arrayOf(android.provider.MediaStore.Audio.Media.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    fun save(id: Long, text: String): Doc {
        dir.mkdirs()
        atomicWrite(file(id), text)
        val d = parse(text, "保存した歌詞")
        synchronized(mem) { mem[id] = d }
        return d
    }

    /** 保存した歌詞を消す（埋め込みの歌詞があれば、次からはそちらが出る）。 */
    fun delete(id: Long) {
        file(id).delete()
        synchronized(mem) { mem.remove(id) }
    }

    /** ファイル（.lrc / .txt）から読む。文字コードは UTF-8 か Shift_JIS。 */
    fun readFile(ctx: Context, uri: Uri): String? =
        runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()?.let { decode(it) }

    private fun decode(b: ByteArray): String {
        val start = if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b, start, b.size - start)).toString()
        } catch (_: CharacterCodingException) {
            String(b, Charset.forName("MS932"))
        }
    }

    private val TIME = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val WORD_TIME = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")
    private val META = Regex("""^\[(ar|ti|al|au|by|re|ve|length|offset|#):?.*]$""", RegexOption.IGNORE_CASE)
    private val OFFSET = Regex("""^\[offset:\s*([+-]?\d+)\s*]$""", RegexOption.IGNORE_CASE)

    /** LRC（[mm:ss.xx]歌詞）なら時刻つき、そうでなければただの文章として読む。 */
    fun parse(text: String, source: String): Doc {
        var offset = 0L
        val timed = ArrayList<Line>()
        val plain = ArrayList<Line>()
        for (raw in text.replace("\r\n", "\n").replace('\r', '\n').lines()) {
            val line = raw.trim()
            OFFSET.find(line)?.let { offset = it.groupValues[1].toLong() }
            var rest = line
            val times = ArrayList<Long>()
            while (true) {
                val m = TIME.matchAt(rest, 0) ?: break
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val frac = m.groupValues[3]
                val ms = when (frac.length) { 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
                times += min * 60_000 + sec * 1000 + ms
                rest = rest.substring(m.range.last + 1)
            }
            if (times.isNotEmpty()) {
                val t = rest.replace(WORD_TIME, "").trim()
                times.forEach { timed += Line(it, t) }
            } else if (!META.matches(line)) {
                plain += Line(-1, raw.trimEnd())
            }
        }
        return if (timed.size >= 2) {
            // LRC の offset は「正の値で早く出す」
            Doc(text, timed.map { Line((it.timeMs - offset).coerceAtLeast(0), it.text) }.sortedBy { it.timeMs }, true, source)
        } else {
            Doc(text, plain.dropWhile { it.text.isBlank() }.dropLastWhile { it.text.isBlank() }, false, source)
        }
    }

    // ---- lrclib.net で探す（ボタンを押したときだけ通信する）----

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun httpGet(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", "RinPlayer/2.0")
            if (c.responseCode != 200) null else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** 動画のタイトルによくある飾り（【MV】、(Official Video) など）を取る。 */
    fun cleanTitle(t: String): String =
        t.replace(Regex("""[【\[(（][^】\])）]*(MV|PV|Official|Music Video|Lyric|歌詞|Audio|Video|HD|4K)[^】\])）]*[】\])）]""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\s+"""), " ").trim()

    fun search(song: Song): List<Candidate> {
        val title = cleanTitle(song.title)
        val artist = song.artist.takeUnless { it == Song.UNKNOWN }.orEmpty()
        val queries = buildList {
            if (artist.isNotBlank()) add("https://lrclib.net/api/search?track_name=${enc(title)}&artist_name=${enc(artist)}")
            // 「アーティスト - 曲名」形式のタイトル
            val dash = title.split(Regex("""\s+[-–—]\s+"""), 2)
            if (dash.size == 2) add("https://lrclib.net/api/search?track_name=${enc(dash[1])}&artist_name=${enc(dash[0])}")
            add("https://lrclib.net/api/search?q=${enc(listOf(artist, title).filter { it.isNotBlank() }.joinToString(" "))}")
        }
        val seen = HashSet<String>()
        val out = ArrayList<Candidate>()
        for (q in queries) {
            val body = runCatching { httpGet(q) }.getOrNull() ?: continue
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optBoolean("instrumental")) continue
                val c = Candidate(
                    o.optString("trackName"), o.optString("artistName"), o.optString("albumName"),
                    o.optDouble("duration", 0.0).toInt(), o.str("syncedLyrics"), o.str("plainLyrics"),
                )
                if (c.text.isBlank()) continue
                if (seen.add("${c.title}|${c.artist}|${c.durationSec}|${c.synced != null}")) out += c
            }
            if (out.size >= 5) break
        }
        val dur = (song.durationMs / 1000).toInt()
        // 長さが近いもの・時刻つきのものを先に
        return out.sortedWith(compareBy<Candidate> { if (abs(it.durationSec - dur) <= 3) 0 else 1 }.thenBy { if (it.synced != null) 0 else 1 }.thenBy { abs(it.durationSec - dur) })
            .take(20)
    }

    private fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }
}
