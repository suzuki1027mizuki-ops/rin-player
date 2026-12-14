package com.rin.audioeditor.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rin.audioeditor.player.Library
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

enum class DlFormat(val label: String, val ext: String) {
    M4A("M4A", "m4a"),
    MP3("MP3", "mp3"),
    OPUS("Opus", "opus"),
}

enum class DlStatus { WAITING, RUNNING, DONE, FAILED, CANCELLED }

/** ダウンロードの設定。section は "1:00-2:30" のような区間（null なら全体）。 */
data class DlOptions(
    val format: DlFormat,
    val playlist: Boolean,
    val thumbnail: Boolean,
    val section: String? = null,
    val chapters: Boolean = false,
)

class DlTask(val url: String, val opts: DlOptions) {
    val format: DlFormat get() = opts.format
    val id: String = UUID.randomUUID().toString()
    var title by mutableStateOf(url)
    var status by mutableStateOf(DlStatus.WAITING)
    /** 0〜1。-1 = 不明 */
    var progress by mutableFloatStateOf(-1f)
    var etaSec by mutableLongStateOf(-1L)
    var message by mutableStateOf("待機中")
    /** 保存した曲の MediaStore ID。 */
    var savedIds by mutableStateOf<List<Long>>(emptyList())
    /** 「中止」が押された（ダウンロードを始める前に押されても止められるように） */
    @Volatile var cancelRequested = false

    val active: Boolean get() = status == DlStatus.WAITING || status == DlStatus.RUNNING
}

/**
 * yt-dlp を使ったダウンロード。1件ずつ順番に処理し、できたファイルは「Music/Rin」に保存する
 * （保存すると端末の音楽一覧に入り、ライブラリにも出てくる）。
 */
object Downloads {
    const val SAVE_DIR = "Music/Rin/"
    /** ダウンロードした曲のアルバム名（保存先のフォルダ名と同じ） */
    const val ALBUM = "Rin"
    private const val AUTO_UPDATE_INTERVAL = 7L * 24 * 60 * 60 * 1000

    val tasks = mutableStateListOf<DlTask>()
    var ytdlpVersion by mutableStateOf<String?>(null)
        private set
    var updating by mutableStateOf(false)
        private set

    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var initialized = false
    @Volatile private var lastNotify = 0L

    val hasActive: Boolean get() = tasks.any { it.active }
    val runningTask: DlTask? get() = tasks.firstOrNull { it.status == DlStatus.RUNNING }

    fun enqueue(ctx: Context, url: String, opts: DlOptions) {
        val app = ctx.applicationContext
        val t = DlTask(url.trim(), opts)
        tasks.add(0, t)
        DownloadService.start(app)
        exec.execute { run(app, t) }
    }

    fun retry(ctx: Context, t: DlTask) {
        tasks.remove(t)
        enqueue(ctx, t.url, t.opts)
    }

    fun cancel(t: DlTask) {
        when (t.status) {
            DlStatus.WAITING -> { t.cancelRequested = true; t.status = DlStatus.CANCELLED; t.message = "中止しました" }
            DlStatus.RUNNING -> {
                t.cancelRequested = true
                t.message = "中止しています…"
                runCatching { YoutubeDL.destroyProcessById(t.id) }
            }
            else -> {}
        }
    }

    fun removeFinished() {
        tasks.removeAll { !it.active }
    }

    /** yt-dlp の準備（初回は展開に数秒かかる）。バックグラウンドで呼ぶ。 */
    @Synchronized
    fun ensureInit(ctx: Context) {
        if (initialized) return
        YoutubeDL.init(ctx)
        FFmpeg.init(ctx)
        initialized = true
        main.post { ytdlpVersion = currentVersion(ctx) }
    }

    /** 同梱版はバージョンが記録されていないので、yt-dlp に直接聞く（Python が動くかの確認も兼ねる）。 */
    private fun currentVersion(ctx: Context): String =
        (YoutubeDL.versionName(ctx)?.removePrefix("yt-dlp ")?.trim())
            ?: runCatching { YoutubeDL.execute(YoutubeDLRequest(emptyList<String>()).addOption("--version")).out.trim() }.getOrNull()
            ?: "?"

    /** バージョン表示用に、画面を開いたとき準備だけしておく。 */
    fun prepare(ctx: Context) {
        if (initialized) return
        val app = ctx.applicationContext
        exec.execute {
            runCatching { ensureInit(app) }.onFailure { e ->
                android.util.Log.e("RinDownload", "yt-dlp の準備に失敗", e)
                main.post { ytdlpVersion = "（準備できませんでした: ${e.javaClass.simpleName} ${e.message?.take(80) ?: ""}）" }
            }
        }
    }

    /** yt-dlp を最新版に更新する（YouTube 側の変更でダウンロードできなくなったとき用）。 */
    fun update(ctx: Context, done: (String) -> Unit) {
        if (updating) return
        updating = true
        val app = ctx.applicationContext
        exec.execute {
            val msg = runCatching {
                ensureInit(app)
                val r = YoutubeDL.updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
                prefs(app).edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
                val v = currentVersion(app)
                main.post { ytdlpVersion = v }
                if (r == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) "yt-dlp は最新です（$v）" else "yt-dlp を更新しました（$v）"
            }.getOrElse { "更新できませんでした: ${it.message?.lineSequence()?.firstOrNull() ?: it}" }
            main.post { updating = false; done(msg) }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("download", Context.MODE_PRIVATE)

    private fun ui(f: () -> Unit) = main.post(f)

    private fun run(ctx: Context, t: DlTask) {
        if (t.cancelRequested) {
            ui { DownloadService.refresh(ctx) }
            return
        }
        val cancelled = { ui { t.status = DlStatus.CANCELLED; t.message = "中止しました" } }
        ui { t.status = DlStatus.RUNNING; t.message = "準備中…" }
        val dir = File(ctx.cacheDir, "dl/${t.id}")
        try {
            ensureInit(ctx)
            // YouTube は仕様がよく変わるので、しばらく更新していなければ先に yt-dlp を更新する
            val p = prefs(ctx)
            if (System.currentTimeMillis() - p.getLong("lastUpdate", 0L) > AUTO_UPDATE_INTERVAL) {
                ui { t.message = "yt-dlp を更新中…" }
                runCatching {
                    YoutubeDL.updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)
                    val v = currentVersion(ctx)
                    ui { ytdlpVersion = v }
                }
                p.edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
            }

            dir.deleteRecursively()
            dir.mkdirs()
            val req = buildRequest(t, dir)
            // 準備中（yt-dlp の更新など）に中止された
            if (t.cancelRequested) { cancelled(); return }
            ui { t.message = "情報を取得中…" }
            var error: Throwable? = null
            try {
                YoutubeDL.execute(req, t.id) { progress, eta, line -> onProgress(ctx, t, progress, eta, line) }
            } catch (e: YoutubeDL.CanceledException) {
                cancelled()
                return
            } catch (e: Throwable) {
                // サムネイルの埋め込みだけ失敗した場合などは、音声ファイルができていれば保存する
                error = e
            }
            if (t.cancelRequested) { cancelled(); return }
            val chapterDir = File(dir, "chapters")
            val chapterFiles = chapterDir.listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in AUDIO_EXT }.sortedBy { it.name }
            val files = if (t.opts.chapters && chapterFiles.isNotEmpty()) {
                ui { t.message = "チャプターにタグを付けています…" }
                retagChapters(ctx, t, chapterFiles, File(dir, "tagged"))
            } else {
                val raw = dir.listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in AUDIO_EXT }.sortedBy { it.name }
                ui { t.message = "タグを書き込み中…" }
                retagAlbum(ctx, raw, File(dir, "tagged"))
            }
            if (files.isEmpty()) throw error ?: IllegalStateException("音声ファイルができませんでした")

            ui { t.message = "保存中…"; t.progress = 1f }
            val ids = files.map { saveToMusic(ctx, it) }
            Library.refresh()
            ui {
                t.savedIds = ids
                t.status = DlStatus.DONE
                if (files.size == 1) t.title = files[0].nameWithoutExtension
                t.message = (if (files.size > 1) "${files.size}曲を" else "") + "保存しました（$SAVE_DIR）"
            }
        } catch (e: Throwable) {
            ui { t.status = DlStatus.FAILED; t.message = errorText(e) }
        } finally {
            dir.deleteRecursively()
            ui { DownloadService.refresh(ctx) }
        }
    }

    private fun buildRequest(t: DlTask, dir: File): YoutubeDLRequest {
        val req = YoutubeDLRequest(t.url)
        req.addOption("-o", dir.absolutePath + "/%(title).150B.%(ext)s")
        req.addOption(if (t.opts.playlist) "--yes-playlist" else "--no-playlist")
        req.addOption("--newline")
        req.addOption("--no-mtime")
        req.addOption("--no-part")
        when (t.format) {
            // YouTube の AAC をそのまま取り出す（再エンコードしないので速く、音質も落ちない）
            DlFormat.M4A -> req.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
                .addOption("-x").addOption("--audio-format", "m4a")
            DlFormat.MP3 -> req.addOption("-f", "bestaudio/best")
                .addOption("-x").addOption("--audio-format", "mp3").addOption("--audio-quality", "0")
            DlFormat.OPUS -> req.addOption("-f", "bestaudio[acodec=opus]/bestaudio/best")
                .addOption("-x").addOption("--audio-format", "opus")
        }
        // タイトル・アーティスト（なければ投稿者名）をタグに書き込む
        req.addOption("--parse-metadata", "%(artist,uploader)s:%(meta_artist)s")
        req.addOption("--embed-metadata")
        t.opts.section?.let { req.addOption("--download-sections", "*$it") }
        if (t.opts.chapters) {
            req.addOption("--split-chapters")
            req.addOption("-o", "chapter:" + dir.absolutePath + "/chapters/%(section_number)03d. %(section_title).120B.%(ext)s")
        }
        if (t.opts.thumbnail) {
            req.addOption("--embed-thumbnail")
            req.addOption("--convert-thumbnails", "jpg")
            // サムネイルを正方形に切り抜いてジャケット画像にする
            req.addOption("--ppa", "ThumbnailsConvertor:-vf crop=\"'if(gt(ih,iw),iw,ih)':'if(gt(iw,ih),ih,iw)'\"")
        }
        return req
    }

    private val destRe = Regex("""\[(?:download|ExtractAudio)] Destination: (.+)$""")

    private fun onProgress(ctx: Context, t: DlTask, progress: Float, eta: Long, line: String) {
        val dest = destRe.find(line)?.groupValues?.get(1)?.let { File(it).nameWithoutExtension }
        ui {
            if (dest != null) t.title = dest
            if (progress >= 0) t.progress = progress / 100f
            t.etaSec = eta
            t.message = when {
                line.startsWith("[ExtractAudio]") -> "音声に変換中…"
                line.startsWith("[EmbedThumbnail]") -> "ジャケット画像を埋め込み中…"
                line.startsWith("[Metadata]") -> "タグを書き込み中…"
                line.contains("[download]") && progress >= 0 -> "ダウンロード中"
                else -> t.message
            }
            val now = System.currentTimeMillis()
            if (now - lastNotify > 1000) {
                lastNotify = now
                DownloadService.refresh(ctx)
            }
        }
    }

    /**
     * 1曲ずつのダウンロード（プレイリストも）は、YouTube に付いているアルバム名を使わず、すべて「Rin」アルバムにまとめる。
     * （アルバム名が付いている曲だけ別のアルバムに分かれてしまうので。チャプターで分けた曲は動画ごとのアルバムのまま）
     */
    private fun retagAlbum(ctx: Context, files: List<File>, out: File): List<File> {
        out.mkdirs()
        return files.map { f ->
            val dst = File(out, f.name)
            if (Tools.writeTags(ctx, f, dst, mapOf("album" to ALBUM))) dst else f
        }
    }

    private val chapterName = Regex("""^(\d+)\. (.*)$""")

    /** チャプターに分けたファイルは全部動画のタイトルになっているので、チャプター名・番号・アルバム名を付け直す。 */
    private fun retagChapters(ctx: Context, t: DlTask, files: List<File>, out: File): List<File> {
        out.mkdirs()
        val album = t.title
        return files.map { f ->
            val m = chapterName.find(f.nameWithoutExtension)
            val track = m?.groupValues?.get(1)?.toIntOrNull()
            val title = m?.groupValues?.get(2) ?: f.nameWithoutExtension
            val dst = File(out, f.name)
            val tags = buildMap {
                put("title", title)
                put("album", album)
                if (track != null) put("track", track.toString())
            }
            if (Tools.writeTags(ctx, f, dst, tags)) dst else f
        }
    }

    // ---- 検索 ----

    data class SearchResult(val id: String, val title: String, val channel: String, val durationSec: Long, val url: String) {
        val thumbnail: String get() = "https://i.ytimg.com/vi/$id/mqdefault.jpg"
    }

    private val searchExec = Executors.newSingleThreadExecutor()

    /** YouTube を検索する（結果は done に main スレッドで返す）。 */
    fun search(ctx: Context, query: String, done: (Result<List<SearchResult>>) -> Unit) {
        val app = ctx.applicationContext
        searchExec.execute {
            val r = runCatching {
                ensureInit(app)
                val req = YoutubeDLRequest("ytsearch25:$query")
                    .addOption("--flat-playlist")
                    .addOption("--dump-single-json")
                    .addOption("--no-warnings")
                val out = YoutubeDL.execute(req).out
                val entries = org.json.JSONObject(out).optJSONArray("entries") ?: org.json.JSONArray()
                (0 until entries.length()).mapNotNull { i ->
                    val e = entries.optJSONObject(i) ?: return@mapNotNull null
                    val id = e.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    SearchResult(
                        id = id,
                        title = e.optString("title", id),
                        channel = e.optString("channel").ifEmpty { e.optString("uploader") },
                        durationSec = e.optDouble("duration", 0.0).toLong(),
                        url = e.optString("url").takeIf { it.startsWith("http") } ?: "https://www.youtube.com/watch?v=$id",
                    )
                }
            }
            main.post { done(r.recoverCatching { throw IllegalStateException(errorText(it)) }) }
        }
    }

    /** できたファイルを MediaStore（Music/Rin）にコピーして、その ID を返す。 */
    private fun saveToMusic(ctx: Context, f: File): Long {
        val r = ctx.contentResolver
        val mime = when (f.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4", "aac" -> "audio/mp4"
            "opus", "ogg" -> "audio/ogg"
            "webm" -> "audio/webm"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            else -> "audio/*"
        }
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, f.name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, SAVE_DIR)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val coll = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = r.insert(coll, values) ?: error("保存先を作れませんでした")
        try {
            r.openOutputStream(uri, "w")!!.use { os -> f.inputStream().use { it.copyTo(os, 1 shl 16) } }
            r.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            runCatching { r.delete(uri, null, null) }
            throw e
        }
        return ContentUris.parseId(uri)
    }

    private fun errorText(e: Throwable): String {
        val m = e.message ?: e.toString()
        val err = m.lineSequence().map { it.trim() }.filter { it.startsWith("ERROR:") }.lastOrNull()
        val s = err ?: m.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: m
        return "失敗: " + s.removePrefix("ERROR:").trim().take(300)
    }

    private val AUDIO_EXT = setOf("m4a", "mp3", "opus", "ogg", "webm", "aac", "flac", "wav", "mp4")
}
