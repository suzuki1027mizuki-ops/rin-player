package com.rin.audioeditor.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.rin.audioeditor.audio.AacWriter
import com.rin.audioeditor.audio.Decoder
import com.rin.audioeditor.audio.LoopDetector
import com.rin.audioeditor.audio.Mp3Encoder
import com.rin.audioeditor.audio.Mp3Writer
import com.rin.audioeditor.audio.PcmFile
import com.rin.audioeditor.audio.Renderer
import com.rin.audioeditor.edit.Clip
import com.rin.audioeditor.edit.EditOps
import com.rin.audioeditor.edit.FileNames
import com.rin.audioeditor.edit.LoopInfo
import com.rin.audioeditor.edit.Project
import com.rin.audioeditor.edit.SourceInfo
import java.io.File

/** 取り込み・ループ検出・書き出しの処理。どれも重いのでバックグラウンドスレッドで呼ぶこと。 */
object Jobs {

    fun displayName(ctx: Context, uri: Uri): String =
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "audio"

    /** ファイルを取り込んでプロジェクトを作る。progress(段階名, 0〜1)。 */
    fun importMedia(
        ctx: Context,
        store: ProjectStore,
        settings: Settings,
        uri: Uri,
        progress: (String, Float) -> Unit,
        cancelled: () -> Boolean,
    ): Project {
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = displayName(ctx, uri)
        val sourceId = store.newId()
        val dir = store.sourceDir(sourceId).apply { mkdirs() }
        try {
            progress("音声を読み込み中", 0f)
            val r = Decoder.decode(ctx, uri, store.pcmFile(sourceId), { progress("音声を読み込み中", it) }, cancelled)
            require(r.frames > 0) { "音声データが空です" }
            store.savePeaks(sourceId, r.peakMin, r.peakMax)
            val info = SourceInfo(
                id = sourceId,
                uri = uri.toString(),
                displayName = name,
                mime = r.mime,
                isVideo = r.isVideo,
                sampleRate = r.sampleRate,
                channels = r.channels,
                frames = r.frames,
                bitrate = r.bitrate,
                audioStartUs = r.startUs,
            )
            store.saveSource(info)

            progress("ループを検出中", 0f)
            val loops = detectLoops(store, info, settings.minLoopSec, settings.loopStrictness, { progress("ループを検出中", it) }, cancelled)
            if (cancelled()) throw InterruptedException()
            store.saveLoops(sourceId, loops)

            val now = System.currentTimeMillis()
            val p = Project(
                id = store.newId(),
                name = info.baseName,
                sourceId = sourceId,
                created = now,
                updated = now,
                clips = listOf(Clip(id = 1, srcStart = 0, srcEnd = r.frames, tlStart = 0)),
                cursor = 0.0,
                samplesPerPx = 0.0,
            )
            store.saveProject(p)
            return p
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    fun detectLoops(
        store: ProjectStore,
        info: SourceInfo,
        minLoopSec: Double,
        strictness: Int,
        progress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ): List<LoopInfo> =
        PcmFile(store.pcmFile(info.id), info.channels, info.sampleRate).use { pcm ->
            LoopDetector(minLoopSec, strictness).detect(pcm.monoReader(), progress, cancelled)
        }

    fun outputExt(info: SourceInfo) = if (info.isMp3) "mp3" else "m4a"

    /** 編集結果を保存先フォルダに書き出し、保存したファイル名を返す。 */
    fun export(
        ctx: Context,
        pcm: PcmFile,
        info: SourceInfo,
        clips: List<Clip>,
        treeUri: Uri,
        inputName: String,
        progress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ): String {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri) ?: error("保存先フォルダを開けません")
        val existing = tree.listFiles().mapNotNull { it.name }.toSet()
        val ext = outputExt(info)
        val name = FileNames.outputName(inputName, info.baseName, ext) { it in existing }
        val total = EditOps.length(clips)
        require(total > 0) { "書き出す音声がありません" }

        val tmp = File(ctx.cacheDir, "export.$ext")
        tmp.delete()
        val sorted = EditOps.sorted(clips)
        val acc = FloatArray(8192 * pcm.channels)
        val render: (Long, Int, ShortArray) -> Unit = { start, n, out ->
            var off = 0
            while (off < n) {
                val m = minOf(8192, n - off)
                val part = ShortArray(m * pcm.channels)
                Renderer.render(pcm, sorted, start + off, m, acc, part)
                System.arraycopy(part, 0, out, off * pcm.channels, part.size)
                off += m
            }
        }
        try {
            if (info.isMp3) {
                Mp3Writer.write(tmp, info.sampleRate, pcm.channels, Mp3Encoder.nearestBitrate(info.bitrate), total, render, progress, cancelled)
            } else {
                val br = if (info.mime == "audio/mp4a-latm" && info.bitrate in 32_000..512_000) {
                    info.bitrate.coerceIn(96_000, 320_000)
                } else 256_000
                AacWriter.write(tmp, info.sampleRate, pcm.channels, br, total, render, progress, cancelled)
            }
            if (cancelled()) throw InterruptedException()
            val doc = tree.createFile("application/octet-stream", name) ?: error("ファイルを作成できません")
            try {
                ctx.contentResolver.openOutputStream(doc.uri, "w")!!.use { os ->
                    tmp.inputStream().use { it.copyTo(os, 1 shl 16) }
                }
            } catch (t: Throwable) {
                runCatching { doc.delete() }
                throw t
            }
            return doc.name ?: name
        } finally {
            tmp.delete()
        }
    }
}
