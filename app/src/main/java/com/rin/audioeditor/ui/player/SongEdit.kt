package com.rin.audioeditor.ui.player

import android.content.Context
import android.content.IntentSender
import android.media.MediaScannerConnection
import android.provider.MediaStore
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.download.Tools
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.LoopPlay
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/** 曲ファイルそのものへの操作（ゴミ箱へ移動・タグの書き換え）。 */
object SongOps {
    /** タグを書き換えられる形式（ffmpeg で音声をそのままコピーできるもの） */
    private val EDITABLE = setOf("mp3", "m4a", "mp4", "flac", "ogg", "opus", "wav")

    fun ext(s: Song) = s.displayName.substringAfterLast('.', "").lowercase()
    fun canEditTags(s: Song) = ext(s) in EDITABLE

    /** 端末上のパス（ffmpeg に渡す・スキャンし直す用）。 */
    fun path(ctx: Context, s: Song): String? = runCatching {
        ctx.contentResolver.query(s.uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    fun trashRequest(ctx: Context, songs: List<Song>): IntentSender =
        MediaStore.createTrashRequest(ctx.contentResolver, songs.map { it.uri }, true).intentSender

    private fun canWrite(ctx: Context, s: Song): Boolean =
        runCatching { ctx.contentResolver.openFileDescriptor(s.uri, "rw")?.close(); true }.getOrDefault(false)

    /**
     * タグを書き換える。ほかのアプリの曲は書き込みの許可を求める（askWrite）。
     * うまくいけば null、だめなら理由を返す。
     */
    suspend fun saveTags(ctx: Context, s: Song, tags: Map<String, String>, askWrite: suspend (IntentSender) -> Boolean): String? {
        val ext = ext(s)
        if (!canEditTags(s)) return "この形式（.$ext）のタグは編集できません"
        if (!withContext(Dispatchers.IO) { canWrite(ctx, s) }) {
            val req = MediaStore.createWriteRequest(ctx.contentResolver, listOf(s.uri)).intentSender
            if (!askWrite(req)) return "書き込みが許可されませんでした"
        }
        val err = withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "tagedit").apply { deleteRecursively(); mkdirs() }
            try {
                val src = File(dir, "src.$ext")
                val dst = File(dir, "dst.$ext")
                ctx.contentResolver.openInputStream(s.uri)?.use { i -> src.outputStream().use { i.copyTo(it) } }
                    ?: return@withContext "ファイルを開けませんでした"
                if (!Tools.writeTags(ctx, src, dst, tags)) return@withContext "タグを書き込めませんでした"
                val ok = runCatching {
                    ctx.contentResolver.openOutputStream(s.uri, "wt")!!.use { o -> dst.inputStream().use { it.copyTo(o) } }
                }
                if (ok.isFailure) {
                    // 途中で失敗したら元に戻す
                    runCatching { ctx.contentResolver.openOutputStream(s.uri, "wt")!!.use { o -> src.inputStream().use { it.copyTo(o) } } }
                    return@withContext "書き込めませんでした: ${ok.exceptionOrNull()?.message}"
                }
                null
            } finally {
                dir.deleteRecursively()
            }
        }
        if (err != null) return err
        // MediaStore の情報（曲名など）を新しいタグで読み直してもらう
        val p = withContext(Dispatchers.IO) { path(ctx, s) }
        if (p != null) MediaScannerConnection.scanFile(ctx.applicationContext, arrayOf(p), null) { _, _ -> Library.refresh() }
        else Library.refresh()
        // 再生中ならファイルを開き直す
        PlayerConn.refreshSong(s.id, LoopPlay.pointFor(s.id))
        return null
    }
}

/** IntentSender（システムの確認画面）を開いて、許可されたかを待つ。 */
suspend fun AppActions.askSystem(sender: IntentSender): Boolean = suspendCancellableCoroutine { cont ->
    val l = launchSender
    if (l == null) cont.resume(false) else l(sender) { ok -> if (cont.isActive) cont.resume(ok) }
}

@Composable
fun TrashDialog(songs: List<Song>, onDismiss: () -> Unit) {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("ゴミ箱に移動") },
        text = {
            Text(
                (if (songs.size == 1) "「${songs[0].title}」" else "${songs.size}曲") +
                    "を端末のゴミ箱に移動します。30日以内ならファイルアプリなどから元に戻せます。"
            )
        },
        confirmButton = {
            // 確認画面の結果を受け取るまでこのダイアログを閉じない（閉じると待っている処理も止まるため）
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        val ok = runCatching { a.askSystem(SongOps.trashRequest(ctx, songs)) }.getOrDefault(false)
                        if (ok) {
                            PlayerConn.removeSongs(songs.map { it.id }.toSet())
                            Library.refresh()
                            a.toast("${songs.size}曲をゴミ箱に移動しました")
                        }
                    } finally {
                        onDismiss()
                    }
                }
            }) { Text("移動する") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
fun TagEditDialog(song: Song, onDismiss: () -> Unit) {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(song.title) }
    // 「<不明>」は表示用なので、タグには書き込まない
    var artist by remember { mutableStateOf(song.artist.takeUnless { it == Song.UNKNOWN } ?: "") }
    var album by remember { mutableStateOf(song.album.takeUnless { it == Song.UNKNOWN } ?: "") }
    var albumArtist by remember { mutableStateOf("") }
    var track by remember { mutableStateOf(if (song.track > 0) (song.track % 1000).toString() else "") }
    var year by remember { mutableStateOf(if (song.year > 0) song.year.toString() else "") }
    var genre by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // ファイルの中のタグを読んで、MediaStore に無い項目も埋める
    LaunchedEffect(song.id) {
        val t = withContext(Dispatchers.IO) { SongOps.path(ctx, song)?.let { Tools.readTags(ctx, it) } ?: emptyMap() }
        t["title"]?.let { title = it }
        t["artist"]?.let { artist = it }
        t["album"]?.let { album = it }
        (t["album_artist"] ?: t["albumartist"])?.let { albumArtist = it }
        t["track"]?.let { track = it.substringBefore('/') }
        (t["date"] ?: t["year"])?.let { year = it }
        t["genre"]?.let { genre = it }
        loaded = true
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("タグを編集") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!loaded || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!SongOps.canEditTags(song)) Text("この形式のファイルは編集できません", color = SubText, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                Field("曲名", title) { title = it }
                Field("アーティスト", artist) { artist = it }
                Field("アルバム", album) { album = it }
                Field("アルバムアーティスト", albumArtist) { albumArtist = it }
                Row {
                    Field("トラック", track, Modifier.weight(1f), number = true) { track = it }
                    Spacer(Modifier.width(8.dp))
                    Field("年", year, Modifier.weight(1f), number = true) { year = it }
                }
                Field("ジャンル", genre) { genre = it }
                Text("音声は変えず、ファイルの中のタグだけを書き換えます。", fontSize = 12.sp, color = SubText)
            }
        },
        confirmButton = {
            TextButton(
                enabled = loaded && !saving && SongOps.canEditTags(song) && title.isNotBlank(),
                onClick = {
                    saving = true
                    val tags = linkedMapOf(
                        "title" to title.trim(), "artist" to artist.trim(), "album" to album.trim(),
                        "album_artist" to albumArtist.trim(), "track" to track.trim(), "date" to year.trim(), "genre" to genre.trim(),
                    )
                    scope.launch {
                        val err = SongOps.saveTags(ctx, song, tags) { a.askSystem(it) }
                        saving = false
                        if (err == null) {
                            a.toast("タグを保存しました")
                            onDismiss()
                        } else a.toast(err)
                    }
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun Field(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), number: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        modifier = modifier,
    )
}
