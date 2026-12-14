package com.rin.audioeditor.ui.player

import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateListOf
import android.util.Size
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.player.Hidden
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Playlists
import com.rin.audioeditor.player.PlayQueue
import com.rin.audioeditor.player.Queues
import com.rin.audioeditor.player.Song
import com.rin.audioeditor.ui.TextInputDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.util.Locale

val Accent = Color(0xFF80CBC4)
val SubText = Color(0xFF9E9E9E)

/** 画面をまたぐ操作（ダイアログ・メッセージ・編集画面を開く）。 */
class AppActions {
    var message by mutableStateOf<String?>(null)
    var queuePick by mutableStateOf<List<Song>?>(null)
    var playlistPick by mutableStateOf<List<Song>?>(null)
    var details by mutableStateOf<Song?>(null)
    /** ループ編集で開く曲 */
    var edit by mutableStateOf<Song?>(null)
    var showEq by mutableStateOf(false)
    var showPlayerSettings by mutableStateOf(false)
    var showHidden by mutableStateOf(false)
    /** 無限ループ再生の設定を開く曲 */
    var loop by mutableStateOf<Song?>(null)
    var tagEdit by mutableStateOf<Song?>(null)
    var trash by mutableStateOf<List<Song>?>(null)
    /** システムの確認画面（書き込み・ゴミ箱の許可）を開く。MainActivity が入れる。 */
    var launchSender: ((android.content.IntentSender, (Boolean) -> Unit) -> Unit)? = null
    var openPlayer by mutableStateOf(false)
    var tab by mutableStateOf(0)

    /** message と一緒に出すボタン（「元に戻す」など） */
    var messageAction: Pair<String, () -> Unit>? = null

    fun toast(m: String) { messageAction = null; message = m }
    fun toast(m: String, action: String, onAction: () -> Unit) { messageAction = action to onAction; message = m }
}

val LocalActions = staticCompositionLocalOf<AppActions> { error("AppActions がありません") }

fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}

fun totalText(songs: List<Song>): String = "${songs.size}曲・${fmtMs(songs.sumOf { it.durationMs })}"

// ---- ジャケット画像 ----

private object ArtCache {
    val none = Any()
    // 画像の大きさ（バイト数）で上限を決める（数で決めると、大きい画像ばかりのときメモリが足りなくなる）
    private val maxBytes = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(96L * 1024 * 1024).toInt()
    val cache = object : LruCache<String, Any>(maxBytes) {
        override fun sizeOf(key: String, value: Any): Int =
            (value as? ImageBitmap)?.asAndroidBitmap()?.allocationByteCount ?: 64
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private val artDispatcher = Dispatchers.IO.limitedParallelism(3)

@Composable
fun AlbumArt(song: Song?, size: Dp, modifier: Modifier = Modifier, corner: Dp = 6.dp) {
    val ctx = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    val bucket = when {
        px <= 160 -> 160
        px <= 512 -> 512
        else -> 768
    }
    // 曲ごとに読む（アルバムのタグが無い曲は、同じフォルダの曲がみな同じアルバム扱いになるため、アルバムでまとめると別の曲の画像が出る）
    val key = song?.let { "${it.id}:$bucket" }
    var bmp by remember(key) { mutableStateOf(key?.let { ArtCache.cache.get(it) as? ImageBitmap }) }
    LaunchedEffect(key) {
        if (song == null || key == null || bmp != null || ArtCache.cache.get(key) === ArtCache.none) return@LaunchedEffect
        val b = withContext(artDispatcher) {
            runCatching { ctx.contentResolver.loadThumbnail(song.uri, Size(bucket, bucket), null).asImageBitmap() }.getOrNull()
        }
        ArtCache.cache.put(key, b ?: ArtCache.none)
        bmp = b
    }
    Box(
        modifier.size(size).clip(RoundedCornerShape(corner)).background(Color(0xFF2C2C2C)),
        contentAlignment = Alignment.Center,
    ) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Filled.MusicNote, null, tint = Color(0xFF616161), modifier = Modifier.size(size * 0.5f))
    }
}

// ---- 曲の行 ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SongRow(
    song: Song,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(if (highlighted) Accent.copy(alpha = 0.12f) else Color.Transparent)
            .padding(start = 12.dp, top = 6.dp, bottom = 6.dp)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) leading() else AlbumArt(song, 44.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                song.title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (highlighted) Accent else Color.Unspecified,
                fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Normal,
            )
            Text(
                "${song.artist} ・ ${fmtMs(song.durationMs)}", fontSize = 12.sp, color = SubText,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}

/** 曲の「⋮」メニュー。extra は画面ごとの追加項目。 */
@Composable
fun SongMenuButton(song: Song, extra: List<Pair<String, () -> Unit>> = emptyList()) {
    val a = LocalActions.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "メニュー", tint = SubText) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val close = { open = false }
            MI("次に再生", close) { PlayerConn.playNext(listOf(song)); a.toast("次に再生します") }
            MI("キューの最後に追加", close) { addToActive(a, listOf(song)) }
            MI("別のキューに追加…", close) { a.queuePick = listOf(song) }
            MI("プレイリストに追加…", close) { a.playlistPick = listOf(song) }
            MI(if (Playlists.isFavorite(song.id)) "お気に入りから外す" else "お気に入りに追加", close) {
                Playlists.toggleFavorite(song.id)
            }
            HorizontalDivider()
            MI("無限ループ再生…", close) { a.loop = song }
            MI("ループ編集で開く", close) { a.edit = song }
            MI("詳細", close) { a.details = song }
            MI("タグを編集…", close) { a.tagEdit = song }
            MI("ライブラリから隠す", close) {
                Hidden.hideSongs(listOf(song.id))
                a.toast("隠しました（ライブラリの「⋮」→ プレーヤーの設定 から戻せます）")
            }
            MI("ゴミ箱に移動…", close) { a.trash = listOf(song) }
            if (extra.isNotEmpty()) HorizontalDivider()
            extra.forEach { (l, f) -> MI(l, close, f) }
        }
    }
}

/** キューの中身の名前（どの一覧から再生したか）。自分で作ったキューは null。 */
fun queueName(q: PlayQueue): String? {
    val src = q.source ?: return null
    val v = src.substringAfter(':', "")
    return when (src.substringBefore(':')) {
        "all" -> "すべての曲"
        "album" -> Library.data.value.albums.firstOrNull { it.id == v.toLongOrNull() }?.name
        "artist" -> v.ifEmpty { null }
        "folder" -> v.trimEnd('/').substringAfterLast('/').ifEmpty { v }
        "smart" -> listOf("最近追加した曲", "よく聞く曲", "最近聞いた曲").getOrNull(v.toIntOrNull() ?: -1)
        "playlist" -> Playlists.byId(v.toLongOrNull() ?: -1L)?.name
        "search" -> "検索"
        "download" -> "ダウンロード"
        else -> null
    }
}

fun addToActive(a: AppActions, songs: List<Song>) {
    val s = Queues.current
    PlayerConn.addToQueue(s.activeId, songs)
    a.toast("キュー${s.number(s.activeId)}に${songs.size}曲追加しました")
}

/** 一覧（source）から再生する。キューを分けたときなどはメッセージを出す。 */
fun playFrom(a: AppActions, source: String, songs: List<Song>, start: Int, shuffled: Boolean = false) {
    PlayerConn.playFrom(source, songs, start, shuffled)?.let { a.toast(it) }
}

/** 曲のまとまり（アルバム・フォルダなど）の「⋮」メニュー。source はその一覧の名前（キューを分けるのに使う）。 */
@Composable
fun GroupMenuButton(songs: List<Song>, source: String, extra: List<Pair<String, () -> Unit>> = emptyList()) {
    val a = LocalActions.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val close = { open = false }
            MI("すべて再生", close) { playFrom(a, source, songs, 0) }
            MI("シャッフル再生", close) { playFrom(a, source, songs, 0, shuffled = true) }
            MI("次に再生", close) { PlayerConn.playNext(songs); a.toast("${songs.size}曲を次に再生します") }
            MI("キューの最後に追加", close) { addToActive(a, songs) }
            MI("別のキューに追加…", close) { a.queuePick = songs }
            MI("新しいキューで再生", close) {
                if (!PlayerConn.newQueue(songs, play = true)) a.toast("キューは${Queues.MAX}個までです")
            }
            MI("プレイリストに追加…", close) { a.playlistPick = songs }
            if (extra.isNotEmpty()) HorizontalDivider()
            extra.forEach { (l, f) -> MI(l, close, f) }
        }
    }
}

/** 曲一覧（先頭に「すべて再生」「シャッフル」）。label があれば右端に早送りスクロールを出す。 */
@Composable
fun SongList(
    songs: List<Song>,
    source: String,
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null,
    label: ((Song) -> String)? = null,
    extraMenu: (Int, Song) -> List<Pair<String, () -> Unit>> = { _, _ -> emptyList() },
    /** タブで隠れているときは false（選択をやめる。見えないまま戻るボタンが選択の解除に使われないように） */
    visible: Boolean = true,
) {
    val a = LocalActions.current
    val current = PlayerConn.currentId
    val state = rememberLazyListState()
    val sel = rememberSelection()
    LaunchedEffect(visible) { if (!visible) sel.clear() }
    val offset = if (header != null) 2 else 1
    Box(modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().padding(end = if (label != null && songs.size >= 40) ScrollerWidth else 0.dp), state = state) {
            if (header != null) item { header() }
            item { PlayAllBar(songs, source) }
            itemsIndexed(songs, key = { i, s -> "$i:${s.id}" }) { i, s ->
                val on = sel.active && s.id in sel.ids
                SongRow(
                    s, highlighted = s.id == current && !sel.active,
                    onClick = { if (sel.active) sel.toggle(s.id) else playFrom(a, source, songs, i) },
                    onLongClick = { sel.toggle(s.id) },
                    modifier = selectedBg(on),
                    leading = if (sel.active) ({ SelectLeading(on, s) }) else null,
                ) {
                    if (!sel.active) SongMenuButton(s, extraMenu(i, s))
                }
            }
            item { Spacer(Modifier.height(if (sel.active) 80.dp else 16.dp)) }
        }
        if (label != null) ListFastScroller(state, songs.size, offset) { label(songs[it]) }
        SelectionBar(sel, songs)
    }
}

@Composable
fun PlayAllBar(songs: List<Song>, source: String) {
    val a = LocalActions.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(totalText(songs), fontSize = 12.sp, color = SubText, modifier = Modifier.weight(1f))
        TextButton(onClick = { playFrom(a, source, songs, 0) }, enabled = songs.isNotEmpty()) { Text("すべて再生") }
        TextButton(onClick = { playFrom(a, source, songs, 0, shuffled = true) }, enabled = songs.isNotEmpty()) { Text("シャッフル") }
    }
}

// ---- 複数選択（曲の行を長押しで始める） ----

class SongSelection {
    val ids = mutableStateListOf<Long>()
    val active: Boolean get() = ids.isNotEmpty()
    fun toggle(id: Long) { if (id in ids) ids.remove(id) else ids.add(id) }
    fun clear() = ids.clear()
}

@Composable
fun rememberSelection() = remember { SongSelection() }

/** 選択中の行の頭に出すチェックとジャケット */
@Composable
fun SelectLeading(on: Boolean, s: Song) {
    Checkbox(checked = on, onCheckedChange = null)
    Spacer(Modifier.width(4.dp))
    AlbumArt(s, 40.dp)
}

/** 選んだ行の背景 */
fun selectedBg(on: Boolean): Modifier = if (on) Modifier.background(Accent.copy(alpha = 0.18f)) else Modifier

/** 選択中に下に出す操作のバー。all はその一覧の曲（選んだ曲は一覧の順で扱う）。extra は一覧ごとの追加項目。 */
@Composable
fun BoxScope.SelectionBar(sel: SongSelection, all: List<Song>, extra: List<Pair<String, (List<Song>) -> Unit>> = emptyList()) {
    // 曲が消えた（ゴミ箱に移した・隠した）ときは、選択からも外す
    LaunchedEffect(all) { if (sel.active) sel.ids.retainAll(all.map { it.id }.toSet()) }
    if (!sel.active) return
    val a = LocalActions.current
    BackHandler { sel.clear() }
    val picked = all.filter { it.id in sel.ids }.distinctBy { it.id }
    var menu by remember { mutableStateOf(false) }
    fun done(f: () -> Unit) { f(); sel.clear() }
    Surface(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
        shape = RoundedCornerShape(16.dp), color = Color(0xFF2E2E2E), shadowElevation = 6.dp,
    ) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { sel.clear() }) { Icon(Icons.Filled.Close, "選択をやめる") }
            Text("${picked.size}曲", Modifier.weight(1f), maxLines = 1)
            TextButton(onClick = { done { PlayerConn.playNext(picked); a.toast("${picked.size}曲を次に再生します") } }) { Text("次に再生") }
            TextButton(onClick = { done { addToActive(a, picked) } }) { Text("キューに追加") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    val close = { menu = false }
                    if (picked.size < all.distinctBy { it.id }.size) MI("すべて選択", close) { sel.ids.addAll(all.map { it.id }.distinct().filter { it !in sel.ids }) }
                    MI("別のキューに追加…", close) { done { a.queuePick = picked } }
                    MI("プレイリストに追加…", close) { done { a.playlistPick = picked } }
                    MI("お気に入りに追加", close) { done { Playlists.add(Playlists.FAVORITES, picked.map { it.id }); a.toast("${picked.size}曲をお気に入りに追加しました") } }
                    HorizontalDivider()
                    MI("ライブラリから隠す", close) {
                        done { Hidden.hideSongs(picked.map { it.id }); a.toast("${picked.size}曲を隠しました（ライブラリの「⋮」→ プレーヤーの設定 から戻せます）") }
                    }
                    MI("ゴミ箱に移動…", close) { done { a.trash = picked } }
                    if (extra.isNotEmpty()) HorizontalDivider()
                    extra.forEach { (l, f) -> MI(l, close) { done { f(picked) } } }
                }
            }
        }
    }
}

// ---- 共通ダイアログ（App から表示する） ----

@Composable
fun AppDialogs(a: AppActions) {
    a.queuePick?.let { songs -> QueuePickDialog(songs) { a.queuePick = null } }
    a.playlistPick?.let { songs -> PlaylistPickDialog(songs) { a.playlistPick = null } }
    a.details?.let { s -> DetailsDialog(s) { a.details = null } }
    if (a.showEq) EqDialog { a.showEq = false }
    if (a.showPlayerSettings) PlayerSettingsDialog { a.showPlayerSettings = false }
    if (a.showHidden) HiddenDialog { a.showHidden = false }
    a.loop?.let { s -> LoopDialog(s) { a.loop = null } }
    a.tagEdit?.let { s -> TagEditDialog(s) { a.tagEdit = null } }
    a.trash?.let { l -> TrashDialog(l) { a.trash = null } }
}

@Composable
private fun QueuePickDialog(songs: List<Song>, onDismiss: () -> Unit) {
    val a = LocalActions.current
    val st by Queues.state.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("どのキューに追加しますか") },
        text = {
            LazyColumn {
                itemsIndexed(st.queues, key = { _, q -> q.id }) { i, q ->
                    PickRow(
                        Icons.AutoMirrored.Filled.QueueMusic,
                        "キュー${i + 1}" + (queueName(q)?.let { " $it" } ?: "") + if (q.id == st.activeId) "（再生中）" else "",
                        "${q.items.size}曲",
                    ) {
                        PlayerConn.addToQueue(q.id, songs)
                        a.toast("キュー${i + 1}に${songs.size}曲追加しました")
                        onDismiss()
                    }
                }
                item {
                    PickRow(Icons.Filled.Add, "新しいキュー", null) {
                        if (PlayerConn.newQueue(songs, play = false)) a.toast("新しいキューに${songs.size}曲入れました")
                        else a.toast("キューは${Queues.MAX}個までです")
                        onDismiss()
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun PlaylistPickDialog(songs: List<Song>, onDismiss: () -> Unit) {
    val a = LocalActions.current
    val lists by Playlists.state.collectAsState()
    var newName by remember { mutableStateOf(false) }
    if (newName) {
        TextInputDialog(
            title = "新しいプレイリスト", initial = "", label = "名前", confirmText = "作成",
            onConfirm = { n ->
                Playlists.create(n.trim(), songs.map { it.id })
                a.toast("「${n.trim()}」を作りました")
                onDismiss()
            },
            onDismiss = onDismiss,
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("プレイリストに追加") },
        text = {
            LazyColumn {
                item { PickRow(Icons.Filled.Add, "新しいプレイリスト…", null) { newName = true } }
                itemsIndexed(lists, key = { _, p -> p.id }) { _, p ->
                    PickRow(Icons.AutoMirrored.Filled.PlaylistAdd, p.name, "${p.items.size}曲") {
                        Playlists.add(p.id, songs.map { it.id })
                        a.toast("「${p.name}」に追加しました")
                        onDismiss()
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun line(k: String, v: String) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(k, Modifier.width(88.dp), color = SubText, fontSize = 13.sp)
        Text(v, fontSize = 13.sp)
    }
}

@Composable
fun MI(label: String, close: () -> Unit, f: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, onClick = { close(); f() })
}

@Composable
fun PickRow(icon: ImageVector, title: String, sub: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null)
        Spacer(Modifier.width(12.dp))
        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (sub != null) Text(sub, fontSize = 12.sp, color = SubText)
    }
}

@Composable
private fun DetailsDialog(s: Song, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.title) },
        text = {
            Column {
                line("アーティスト", s.artist)
                line("アルバム", s.album)
                if (s.track > 0) line("トラック", s.track.toString())
                if (s.year > 0) line("年", s.year.toString())
                line("長さ", fmtMs(s.durationMs))
                line("形式", s.mime)
                line("サイズ", String.format(Locale.US, "%.1f MB", s.size / 1048576.0))
                line("場所", s.folder + s.displayName)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

@Composable
fun IconLabel(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.clip(MaterialTheme.shapes.small).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, Modifier.size(24.dp))
        Text(label, fontSize = 11.sp, color = SubText)
    }
}

/** ライブラリの読み込み状態（権限なし・読み込み中・空）を表示する。表示したら true。 */
@Composable
fun LibraryStatus(onRequestPermission: () -> Unit): Boolean {
    val d by Library.data.collectAsState()
    if (!Library.hasPermission()) {
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(1f))
            Icon(Icons.Filled.Equalizer, null, Modifier.size(48.dp), tint = SubText)
            Text("端末内の音楽を表示するには、音楽へのアクセスを許可してください", color = SubText, modifier = Modifier.padding(16.dp))
            TextButton(onClick = onRequestPermission) { Text("許可する") }
            Spacer(Modifier.weight(1f))
        }
        return true
    }
    if (!d.loaded) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("読み込み中…", color = SubText) }
        return true
    }
    return false
}
