package com.rin.audioeditor.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.download.DlFormat
import com.rin.audioeditor.download.DlOptions
import com.rin.audioeditor.download.DlStatus
import com.rin.audioeditor.download.DlTask
import com.rin.audioeditor.download.Downloads
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.ui.player.Accent
import com.rin.audioeditor.ui.player.LocalActions
import com.rin.audioeditor.ui.player.SubText
import com.rin.audioeditor.ui.player.fmtMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private val URL_RE = Regex("""https?://\S+""")

fun findUrl(text: String?): String? = text?.let { URL_RE.find(it)?.value }

/** 検索結果の画面だけで使う状態（タブを切り替えても残す）。 */
private object SearchState {
    var query by mutableStateOf("")
    var results by mutableStateOf<List<Downloads.SearchResult>>(emptyList())
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadScreen(modifier: Modifier, sharedUrl: String?, onSharedUrlUsed: () -> Unit) {
    val ctx = LocalContext.current
    val a = LocalActions.current
    val focus = LocalFocusManager.current
    val prefs = remember { ctx.getSharedPreferences("download", Context.MODE_PRIVATE) }
    var mode by rememberSaveable { mutableStateOf(0) }
    var url by rememberSaveable { mutableStateOf("") }
    var format by remember { mutableStateOf(DlFormat.entries.getOrElse(prefs.getInt("format", 0)) { DlFormat.M4A }) }
    var playlist by remember { mutableStateOf(prefs.getBoolean("playlist", false)) }
    var thumb by remember { mutableStateOf(prefs.getBoolean("thumb", true)) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var useSection by rememberSaveable { mutableStateOf(false) }
    var secStart by rememberSaveable { mutableStateOf("") }
    var secEnd by rememberSaveable { mutableStateOf("") }
    var chapters by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { Downloads.prepare(ctx) }
    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null) {
            url = sharedUrl
            mode = 0
            onSharedUrlUsed()
        }
    }

    fun options(withExtras: Boolean): DlOptions? {
        var section: String? = null
        if (withExtras && useSection) {
            val s = parseSeconds(secStart.ifBlank { "0" })
            val e = if (secEnd.isBlank()) null else parseSeconds(secEnd)
            if (s == null || (secEnd.isNotBlank() && e == null) || (e != null && e <= s)) {
                a.toast("区間の時刻を確認してください（例 1:23 〜 4:56）")
                return null
            }
            section = "$s-${e ?: "inf"}"
        }
        prefs.edit().putInt("format", format.ordinal).putBoolean("playlist", playlist).putBoolean("thumb", thumb).apply()
        return DlOptions(format, playlist, thumb, section, withExtras && chapters)
    }

    fun start() {
        val u = findUrl(url) ?: run { a.toast("URL を読み取れませんでした"); return }
        val o = options(true) ?: return
        Downloads.enqueue(ctx, u, o)
        url = ""
        focus.clearFocus()
    }

    fun search() {
        val q = SearchState.query.trim()
        if (q.isEmpty() || SearchState.busy) return
        focus.clearFocus()
        SearchState.busy = true
        SearchState.error = null
        Downloads.search(ctx, q) { r ->
            SearchState.busy = false
            r.onSuccess { SearchState.results = it; if (it.isEmpty()) SearchState.error = "見つかりませんでした" }
                .onFailure { SearchState.error = it.message }
        }
    }

    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text("ダウンロード") }) }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            item {
                PrimaryTabRow(selectedTabIndex = mode) {
                    Tab(selected = mode == 0, onClick = { mode = 0 }, text = { Text("URL") })
                    Tab(selected = mode == 1, onClick = { mode = 1 }, text = { Text("YouTube を検索") })
                }
                Spacer(Modifier.height(8.dp))
                if (mode == 0) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("URL（YouTube など）") },
                        singleLine = true,
                        trailingIcon = {
                            if (url.isEmpty()) IconButton(onClick = {
                                val cm = ctx.getSystemService(ClipboardManager::class.java)
                                val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                                val u = findUrl(t)
                                if (u != null) url = u else a.toast("クリップボードに URL がありません")
                            }) { Icon(Icons.Filled.ContentPaste, "貼り付け") }
                            else IconButton(onClick = { url = "" }) { Icon(Icons.Filled.Clear, "消す") }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { start() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = SearchState.query,
                        onValueChange = { SearchState.query = it },
                        label = { Text("曲名・アーティストなど") },
                        singleLine = true,
                        trailingIcon = {
                            if (SearchState.busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                            else IconButton(onClick = { search() }) { Icon(Icons.Filled.Search, "検索") }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text("保存形式", fontSize = 13.sp, color = SubText)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    DlFormat.entries.forEachIndexed { i, f ->
                        SegmentedButton(
                            selected = format == f,
                            onClick = { format = f },
                            shape = SegmentedButtonDefaults.itemShape(i, DlFormat.entries.size),
                        ) { Text(f.label) }
                    }
                }
                Text(
                    when (format) {
                        DlFormat.M4A -> "元の音声（AAC）をそのまま保存。速くて音質も落ちません（おすすめ）"
                        DlFormat.MP3 -> "MP3 に変換して保存。どの機器でも再生できますが、変換に時間がかかります"
                        DlFormat.OPUS -> "Opus で保存。YouTube の高音質な音声をそのまま取り出せることが多い形式です"
                    },
                    fontSize = 12.sp, color = SubText, modifier = Modifier.padding(top = 4.dp),
                )
                CheckRow("プレイリストの URL なら全曲まとめて保存", playlist) { playlist = it }
                CheckRow("サムネイルをジャケット画像として埋め込む", thumb) { thumb = it }
                if (mode == 0) {
                    Row(
                        Modifier.fillMaxWidth().clickable { advanced = !advanced }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("詳細（区間・チャプター）", fontSize = 14.sp, color = Accent, modifier = Modifier.weight(1f))
                        Icon(if (advanced) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = Accent)
                    }
                    if (advanced) {
                        CheckRow("一部の区間だけ保存する", useSection) { useSection = it }
                        if (useSection) Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(secStart, { secStart = it }, label = { Text("開始 1:23") }, singleLine = true, modifier = Modifier.weight(1f))
                            Text("〜", Modifier.padding(horizontal = 8.dp))
                            OutlinedTextField(secEnd, { secEnd = it }, label = { Text("終了（空=最後）") }, singleLine = true, modifier = Modifier.weight(1f))
                        }
                        CheckRow("チャプターごとに別の曲として保存", chapters) { chapters = it }
                        Text(
                            "メドレーや作業用 BGM など、動画にチャプターがあるときに使えます（アルバム名は動画のタイトル）",
                            fontSize = 11.sp, color = SubText, modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                    Button(
                        onClick = { start() },
                        enabled = findUrl(url) != null,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    ) {
                        Icon(Icons.Filled.Download, null)
                        Spacer(Modifier.width(8.dp))
                        Text("ダウンロード")
                    }
                }
            }
            if (mode == 1) {
                SearchState.error?.let { e -> item { Text(e, color = SubText, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp)) } }
                items(SearchState.results, key = { "r:" + it.id }) { r ->
                    SearchRow(r, onPick = { url = r.url; mode = 0 }) {
                        val o = options(false) ?: return@SearchRow
                        Downloads.enqueue(ctx, r.url, o)
                        a.toast("ダウンロードに追加しました: ${r.title}")
                    }
                }
            }
            item {
                Text(
                    "保存先: 内部ストレージ/${Downloads.SAVE_DIR}（ライブラリにも自動で追加されます）\n" +
                        "YouTube アプリの「共有」から Rin Player を選んでも URL を渡せます。\n" +
                        "著作権者が許可しているもの・自分に権利があるものだけをダウンロードしてください。",
                    fontSize = 11.sp, color = SubText, lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("履歴", color = Accent, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    if (Downloads.tasks.any { !it.active }) TextButton(onClick = { Downloads.removeFinished() }) { Text("終わったものを消す") }
                }
            }
            if (Downloads.tasks.isEmpty()) item {
                Text("まだありません", color = SubText, fontSize = 13.sp, modifier = Modifier.padding(vertical = 16.dp))
            }
            items(Downloads.tasks, key = { it.id }) { t -> TaskCard(t) }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "yt-dlp ${Downloads.ytdlpVersion ?: "（準備中）"}\nダウンロードできなくなったら更新してください",
                        fontSize = 11.sp, color = SubText, lineHeight = 15.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { Downloads.update(ctx) { a.toast(it) } }, enabled = !Downloads.updating) {
                        Text(if (Downloads.updating) "更新中…" else "yt-dlp を更新")
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchRow(r: Downloads.SearchResult, onPick: () -> Unit, onDownload: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onPick).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        NetImage(r.thumbnail, Modifier.width(112.dp).height(63.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(r.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 18.sp)
            Text(
                r.channel + if (r.durationSec > 0) "・${fmtMs(r.durationSec * 1000)}" else "",
                fontSize = 12.sp, color = SubText, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onDownload) { Icon(Icons.Filled.Download, "ダウンロード", tint = Accent) }
    }
}

private object NetCache {
    val cache = LruCache<String, ImageBitmap>(80)
}

/** ネットの画像（検索結果のサムネイル）を表示する。 */
@Composable
private fun NetImage(url: String, modifier: Modifier) {
    var bmp by remember(url) { mutableStateOf(NetCache.cache.get(url)) }
    LaunchedEffect(url) {
        if (bmp != null) return@LaunchedEffect
        val b = withContext(Dispatchers.IO) {
            runCatching {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                try {
                    c.inputStream.use { BitmapFactory.decodeStream(it) }?.asImageBitmap()
                } finally {
                    c.disconnect()
                }
            }.getOrNull()
        }
        if (b != null) NetCache.cache.put(url, b)
        bmp = b
    }
    Box(modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xFF2C2C2C))) {
        bmp?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, fontSize = 14.sp)
    }
}

@Composable
private fun TaskCard(t: DlTask) {
    val ctx = LocalContext.current
    val a = LocalActions.current
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(t.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val extra = listOfNotNull(
                t.opts.section?.let { "区間 ${it.replace("inf", "最後")}" },
                if (t.opts.chapters) "チャプター分割" else null,
            ).joinToString("・")
            Text(
                "${t.format.label}${if (extra.isNotEmpty()) "・$extra" else ""}・" + t.message +
                    if (t.status == DlStatus.RUNNING && t.etaSec > 0) "（残り ${fmtMs(t.etaSec * 1000)}）" else "",
                fontSize = 12.sp,
                color = when (t.status) {
                    DlStatus.FAILED -> Color(0xFFFF8A80)
                    DlStatus.DONE -> Accent
                    else -> SubText
                },
                maxLines = 4, overflow = TextOverflow.Ellipsis,
            )
            if (t.status == DlStatus.RUNNING) {
                Spacer(Modifier.height(6.dp))
                if (t.progress >= 0) LinearProgressIndicator(progress = { t.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                when (t.status) {
                    DlStatus.WAITING, DlStatus.RUNNING -> TextButton(onClick = { Downloads.cancel(t) }) { Text("中止") }
                    DlStatus.FAILED, DlStatus.CANCELLED -> TextButton(onClick = { Downloads.retry(ctx, t) }) { Text("もう一度") }
                    DlStatus.DONE -> TextButton(onClick = {
                        val songs = t.savedIds.mapNotNull { Library.song(it) }
                        if (songs.isEmpty()) {
                            Library.refresh()
                            a.toast("ライブラリに追加中です。少し待ってからもう一度押してください")
                        } else com.rin.audioeditor.ui.player.playFrom(a, "download", songs, 0)
                    }) { Text("再生") }
                }
            }
        }
    }
}
