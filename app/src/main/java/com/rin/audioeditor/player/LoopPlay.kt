package com.rin.audioeditor.player

import android.content.Context
import android.net.Uri
import android.os.Process
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import com.rin.audioeditor.audio.Decoder
import com.rin.audioeditor.audio.LoopDetector
import com.rin.audioeditor.audio.PcmFile
import com.rin.audioeditor.data.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors

/** 無限ループ再生の区間（フレーム単位）。[start, end) を繰り返す。 */
data class LoopPoint(val start: Long, val end: Long, val sampleRate: Int) {
    val startMs: Long get() = start * 1000 / sampleRate
    val endMs: Long get() = end * 1000 / sampleRate

    /** ループ用ストリーム上の位置を、曲の中の位置に直す。 */
    fun songPosMs(streamMs: Long): Long {
        if (streamMs < endMs) return streamMs
        val len = (endMs - startMs).coerceAtLeast(1)
        return startMs + (streamMs - endMs) % len
    }
}

/**
 * 無限ループ再生。曲を一度 PCM に展開しておき、「イントロ → ループ区間の繰り返し」を
 * 1本の長い WAV として ExoPlayer に渡す（継ぎ目でサンプル単位のずれも隙間も出ない）。
 */
object LoopPlay {
    private const val SCHEME = "rinloop"
    /** 展開した PCM のキャッシュの上限（バイト）。 */
    private const val CACHE_LIMIT = 400L * 1024 * 1024

    private lateinit var app: Context
    private lateinit var file: File
    private val io = Executors.newSingleThreadExecutor()
    private val decodeLock = Any()
    private val _points = MutableStateFlow<Map<Long, LoopPoint>>(emptyMap())
    val points: StateFlow<Map<Long, LoopPoint>> = _points

    fun init(ctx: Context) {
        app = ctx.applicationContext
        file = File(app.filesDir, "player/loops.json")
        runCatching {
            if (file.exists()) {
                val o = JSONObject(file.readText())
                _points.value = o.keys().asSequence().associate { k ->
                    val p = o.getJSONObject(k)
                    k.toLong() to LoopPoint(p.getLong("s"), p.getLong("e"), p.getInt("sr"))
                }
            }
        }
    }

    fun pointFor(id: Long): LoopPoint? = _points.value[id]

    fun set(id: Long, p: LoopPoint?) {
        _points.update { if (p == null) it - id else it + (id to p) }
        val snapshot = _points.value
        io.execute {
            val o = JSONObject()
            snapshot.forEach { (k, v) -> o.put(k.toString(), JSONObject().put("s", v.start).put("e", v.end).put("sr", v.sampleRate)) }
            atomicWrite(file, o.toString())
        }
    }

    fun uriFor(id: Long, p: LoopPoint): Uri = Uri.parse("$SCHEME://song/$id?s=${p.start}&e=${p.end}")

    // ---- PCM キャッシュ ----

    class Pcm(val file: File, val sampleRate: Int, val channels: Int, val frames: Long)

    private fun cacheDir() = File(app.cacheDir, "loop").apply { mkdirs() }

    /** 曲を PCM に展開する（済んでいればそれを返す）。重いのでバックグラウンドで呼ぶ。 */
    fun ensurePcm(id: Long, progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): Pcm = synchronized(decodeLock) {
        val dir = cacheDir()
        val pcm = File(dir, "$id.pcm")
        val meta = File(dir, "$id.json")
        if (pcm.exists() && meta.exists()) {
            runCatching {
                val o = JSONObject(meta.readText())
                pcm.setLastModified(System.currentTimeMillis())
                return Pcm(pcm, o.getInt("sr"), o.getInt("ch"), o.getLong("frames"))
            }
        }
        val song = Library.song(id) ?: error("曲が見つかりません")
        val tmp = File(dir, "$id.pcm.tmp")
        val r = try {
            Decoder.decode(app, song.uri, tmp, progress, cancelled)
        } catch (t: Throwable) {
            tmp.delete(); throw t
        }
        if (cancelled()) { tmp.delete(); throw InterruptedException() }
        pcm.delete()
        tmp.renameTo(pcm)
        atomicWrite(meta, JSONObject().put("sr", r.sampleRate).put("ch", r.channels).put("frames", r.frames).toString())
        trimCache(keep = id)
        Pcm(pcm, r.sampleRate, r.channels, r.frames)
    }

    private fun trimCache(keep: Long) {
        val files = cacheDir().listFiles { f -> f.name.endsWith(".pcm") }.orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        for (f in files) {
            total += f.length()
            if (total > CACHE_LIMIT && f.nameWithoutExtension != keep.toString()) {
                f.delete()
                File(f.parentFile, f.nameWithoutExtension + ".json").delete()
            }
        }
    }

    fun clearCache() {
        cacheDir().deleteRecursively()
    }

    fun cacheBytes(): Long = cacheDir().listFiles().orEmpty().sumOf { it.length() }

    /** ループ区間の候補を探す（長くて何度も繰り返すものほど先頭）。 */
    fun analyze(id: Long, progress: (String, Float) -> Unit, cancelled: () -> Boolean): List<Pair<LoopPoint, Int>> {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val pcm = ensurePcm(id, { progress("曲を読み込み中", it) }, cancelled)
        val s = Settings(app)
        val loops = PcmFile(pcm.file, pcm.channels, pcm.sampleRate).use { f ->
            LoopDetector(s.minLoopSec, s.loopStrictness).detect(f.monoReader(), { progress("ループを探しています", it) }, cancelled)
        }
        if (cancelled()) throw InterruptedException()
        return loops
            .map { LoopPoint(Math.round(it.start), Math.round(it.start + it.period).coerceAtMost(pcm.frames), pcm.sampleRate) to it.count }
            .filter { (p, _) -> p.end - p.start > pcm.sampleRate }
            .distinctBy { (p, _) -> p.start / (pcm.sampleRate / 10) to p.end / (pcm.sampleRate / 10) }
            .sortedByDescending { (p, c) -> (p.end - p.start) * minOf(c, 4) }
    }

    // ---- ExoPlayer に渡すデータ ----

    @UnstableApi
    class Factory(private val ctx: Context) : DataSource.Factory {
        private val base = DefaultDataSource.Factory(ctx)
        override fun createDataSource(): DataSource = Source(base.createDataSource())
    }

    /** rinloop:// のときは無限ループの WAV を返し、それ以外はふつうに読む。 */
    @UnstableApi
    private class Source(private val fallback: DataSource) : BaseDataSource(false) {
        private var useFallback = false
        private var raf: RandomAccessFile? = null
        private var uri: Uri? = null
        private var header = ByteArray(0)
        private var pos = 0L
        private var remaining = 0L
        private var blockAlign = 4
        private var loopStart = 0L
        private var loopEnd = 0L
        private var started = false

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            if (dataSpec.uri.scheme != SCHEME) {
                useFallback = true
                return fallback.open(dataSpec)
            }
            useFallback = false
            transferInitializing(dataSpec)
            val u = dataSpec.uri
            val id = u.pathSegments.lastOrNull()?.toLongOrNull() ?: error("曲の指定が正しくありません")
            val pcm = ensurePcm(id)
            // 展開できた音が無い（壊れたファイルなど）ときは、範囲の計算で落ちないよう先にエラーにする
            if (pcm.frames < 2 || pcm.channels < 1) throw java.io.IOException("曲を展開できませんでした")
            blockAlign = 2 * pcm.channels
            loopEnd = (u.getQueryParameter("e")?.toLongOrNull() ?: pcm.frames).coerceIn(1, pcm.frames)
            loopStart = (u.getQueryParameter("s")?.toLongOrNull() ?: 0L).coerceIn(0, loopEnd - 1)
            // WAV のデータの長さ（符号付きでも読めるよう 2GB 未満）。44.1kHz ステレオで約 3.3 時間ループし続ける
            val dataSize = ((Int.MAX_VALUE.toLong() - 64) / blockAlign) * blockAlign
            header = wavHeader(pcm.sampleRate, pcm.channels, dataSize)
            val total = header.size + dataSize
            raf = RandomAccessFile(pcm.file, "r")
            pos = dataSpec.position
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - pos
            transferStarted(dataSpec)
            started = true
            return remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (useFallback) return fallback.read(buffer, offset, length)
            if (length == 0) return 0
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val want = minOf(length.toLong(), remaining).toInt()
            val n: Int
            if (pos < header.size) {
                n = minOf(want, (header.size - pos).toInt())
                System.arraycopy(header, pos.toInt(), buffer, offset, n)
            } else {
                val dataPos = pos - header.size
                val frame = dataPos / blockAlign
                val inFrame = (dataPos % blockAlign).toInt()
                val src: Long
                val runFrames: Long
                if (frame < loopEnd) {
                    src = frame
                    runFrames = loopEnd - frame
                } else {
                    val len = loopEnd - loopStart
                    val k = (frame - loopEnd) % len
                    src = loopStart + k
                    runFrames = len - k
                }
                val maxBytes = runFrames * blockAlign - inFrame
                val m = minOf(want.toLong(), maxBytes).toInt()
                val f = raf!!
                f.seek(src * blockAlign + inFrame)
                val r = f.read(buffer, offset, m)
                if (r <= 0) return C.RESULT_END_OF_INPUT
                n = r
            }
            pos += n
            remaining -= n
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri? = if (useFallback) fallback.uri else uri

        override fun getResponseHeaders(): Map<String, List<String>> = if (useFallback) fallback.responseHeaders else emptyMap()

        override fun close() {
            if (useFallback) {
                fallback.close()
                return
            }
            runCatching { raf?.close() }
            raf = null
            if (started) transferEnded()
            started = false
            uri = null
        }

        private fun wavHeader(sr: Int, ch: Int, dataSize: Long): ByteArray {
            val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()); b.putInt((36 + dataSize).toInt())
            b.put("WAVE".toByteArray())
            b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(ch.toShort())
            b.putInt(sr); b.putInt(sr * ch * 2); b.putShort((ch * 2).toShort()); b.putShort(16)
            b.put("data".toByteArray()); b.putInt(dataSize.toInt())
            return b.array()
        }
    }
}
