package com.rin.audioeditor.ui.player

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.player.Album
import com.rin.audioeditor.player.Artist
import com.rin.audioeditor.player.Folder
import com.rin.audioeditor.player.Song
import kotlinx.coroutines.launch
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

// ---- 並べ替え ----

enum class SongSort(val label: String) {
    TITLE("タイトル"), ARTIST("アーティスト"), ALBUM("アルバム"), ADDED("追加日（新しい順）"), DURATION("長さ"), FILENAME("ファイル名"),
}

enum class AlbumSort(val label: String) { NAME("名前"), ARTIST("アーティスト"), YEAR("年（新しい順）"), COUNT("曲数") }
enum class ArtistSort(val label: String) { NAME("名前"), COUNT("曲数") }
enum class FolderSort(val label: String) { PATH("場所"), NAME("名前"), COUNT("曲数") }

private val collator: Collator = Collator.getInstance(Locale.JAPANESE)
private val ym = SimpleDateFormat("yyyy/MM", Locale.JAPAN)

fun sortSongs(songs: List<Song>, by: SongSort): List<Song> = when (by) {
    SongSort.TITLE -> songs // ライブラリは最初からタイトル順
    SongSort.ARTIST -> songs.sortedWith { a, b -> collator.compare(a.artist, b.artist).takeIf { it != 0 } ?: collator.compare(a.title, b.title) }
    SongSort.ALBUM -> songs.sortedWith { a, b ->
        collator.compare(a.album, b.album).takeIf { it != 0 } ?: (a.track - b.track).takeIf { it != 0 } ?: collator.compare(a.title, b.title)
    }
    SongSort.ADDED -> songs.sortedByDescending { it.dateAdded }
    SongSort.DURATION -> songs.sortedBy { it.durationMs }
    SongSort.FILENAME -> songs.sortedWith { a, b -> collator.compare(a.displayName, b.displayName) }
}

/** 早送りスクロールのつまみに出す見出し。 */
fun songLabel(s: Song, by: SongSort): String = when (by) {
    SongSort.TITLE -> initial(s.title)
    SongSort.ARTIST -> initial(s.artist)
    SongSort.ALBUM -> initial(s.album)
    SongSort.FILENAME -> initial(s.displayName)
    SongSort.ADDED -> ym.format(Date(s.dateAdded * 1000))
    SongSort.DURATION -> "${s.durationMs / 60000}分"
}

fun sortAlbums(l: List<Album>, by: AlbumSort): List<Album> = when (by) {
    AlbumSort.NAME -> l
    AlbumSort.ARTIST -> l.sortedWith { a, b -> collator.compare(a.artist, b.artist).takeIf { it != 0 } ?: collator.compare(a.name, b.name) }
    AlbumSort.YEAR -> l.sortedByDescending { al -> al.songs.maxOf { it.year } }
    AlbumSort.COUNT -> l.sortedByDescending { it.songs.size }
}

fun albumLabel(a: Album, by: AlbumSort): String = when (by) {
    AlbumSort.NAME -> initial(a.name)
    AlbumSort.ARTIST -> initial(a.artist)
    AlbumSort.YEAR -> a.songs.maxOf { it.year }.let { if (it > 0) "$it" else "?" }
    AlbumSort.COUNT -> "${a.songs.size}曲"
}

fun sortArtists(l: List<Artist>, by: ArtistSort): List<Artist> = when (by) {
    ArtistSort.NAME -> l
    ArtistSort.COUNT -> l.sortedByDescending { it.songs.size }
}

fun sortFolders(l: List<Folder>, by: FolderSort): List<Folder> = when (by) {
    FolderSort.PATH -> l
    FolderSort.NAME -> l.sortedWith { a, b -> collator.compare(a.name, b.name) }
    FolderSort.COUNT -> l.sortedByDescending { it.songs.size }
}

/** 先頭の1文字（カタカナはひらがなに、英字は大文字に）。 */
fun initial(s: String): String {
    val t = s.trimStart('「', '【', '(', '（', '[', '［', '<', '＜', '"', '\'', '#', ' ', '　')
    val c = t.firstOrNull() ?: return "#"
    return when (c) {
        in 'ァ'..'ヶ' -> (c - 0x60).toString()
        in 'a'..'z' -> c.uppercaseChar().toString()
        in '0'..'9' -> "#"
        else -> c.toString()
    }
}

/** 並べ替えの設定（タブごと）。 */
class LibraryPrefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("library", Context.MODE_PRIVATE)
    var songSort: SongSort
        get() = SongSort.entries.getOrElse(sp.getInt("songSort", 0)) { SongSort.TITLE }
        set(v) = sp.edit().putInt("songSort", v.ordinal).apply()
    var albumSort: AlbumSort
        get() = AlbumSort.entries.getOrElse(sp.getInt("albumSort", 0)) { AlbumSort.NAME }
        set(v) = sp.edit().putInt("albumSort", v.ordinal).apply()
    var artistSort: ArtistSort
        get() = ArtistSort.entries.getOrElse(sp.getInt("artistSort", 0)) { ArtistSort.NAME }
        set(v) = sp.edit().putInt("artistSort", v.ordinal).apply()
    var folderSort: FolderSort
        get() = FolderSort.entries.getOrElse(sp.getInt("folderSort", 0)) { FolderSort.PATH }
        set(v) = sp.edit().putInt("folderSort", v.ordinal).apply()
}

// ---- 早送りスクロール ----

/** 右端の幅。リストの右側はこの分あけておく（行の「⋮」と重ならないように）。 */
val ScrollerWidth: Dp = 18.dp

/**
 * リストの右端に出す早送りスクロールのつまみ。BoxScope の中（リストの上）に置く。
 * first / visible はいま見えている先頭の位置と数、scrollTo はその位置へ飛ぶ処理。
 */
@Composable
fun BoxScope.FastScroller(
    count: Int,
    first: () -> Int,
    visible: () -> Int,
    scrollTo: suspend (Int) -> Unit,
    label: (Int) -> String,
) {
    if (count < 40) return
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var dragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableFloatStateOf(0f) }
    val thumbH = 44.dp
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(ScrollerWidth + if (dragging) 140.dp else 0.dp)) {
        val hPx = constraints.maxHeight.toFloat()
        val thumbPx = with(density) { thumbH.toPx() }
        val frac by remember(count) {
            derivedStateOf {
                val max = (count - visible()).coerceAtLeast(1)
                (first().toFloat() / max).coerceIn(0f, 1f)
            }
        }
        val shown = if (dragging) dragFrac else frac
        val y = ((hPx - thumbPx) * shown).roundToInt()
        Box(
            Modifier.align(Alignment.TopEnd).fillMaxHeight().width(ScrollerWidth)
                .pointerInput(count) {
                    fun target(py: Float): Int {
                        dragFrac = ((py - thumbPx / 2) / (hPx - thumbPx)).coerceIn(0f, 1f)
                        return (dragFrac * (count - 1)).roundToInt()
                    }
                    detectVerticalDragGestures(
                        onDragStart = { o -> dragging = true; val t = target(o.y); scope.launch { scrollTo(t) } },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                        onVerticalDrag = { ch, _ -> ch.consume(); val t = target(ch.position.y); scope.launch { scrollTo(t) } },
                    )
                },
        ) {
            Box(
                Modifier.offset { IntOffset(0, y) }.align(Alignment.TopCenter)
                    .padding(vertical = 2.dp).size(width = if (dragging) 8.dp else 5.dp, height = thumbH - 4.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(if (dragging) Accent else Color(0x88B0B0B0)),
            )
        }
        if (dragging) {
            val idx = (dragFrac * (count - 1)).roundToInt().coerceIn(0, count - 1)
            Box(
                Modifier.offset { IntOffset(0, (y + thumbPx / 2 - with(density) { 28.dp.toPx() }).roundToInt()) }
                    .align(Alignment.TopEnd).padding(end = ScrollerWidth + 8.dp)
                    .size(56.dp).clip(CircleShape).background(Accent),
                contentAlignment = Alignment.Center,
            ) {
                Text(label(idx).take(7), color = Color.Black, fontSize = if (label(idx).length <= 2) 22.sp else 12.sp, maxLines = 1)
            }
        }
    }
}

/** LazyColumn 用の早送りスクロール。 */
@Composable
fun BoxScope.ListFastScroller(state: LazyListState, count: Int, offset: Int = 0, label: (Int) -> String) {
    FastScroller(
        count = count,
        first = { (state.firstVisibleItemIndex - offset).coerceAtLeast(0) },
        visible = { state.layoutInfo.visibleItemsInfo.size },
        scrollTo = { state.scrollToItem(it + offset) },
        label = label,
    )
}

// ---- ドラッグで並べ替えられるリスト ----

/**
 * 右端のつまみ（≡）をドラッグして並べ替えられるリスト。指を上下の端に持っていくと自動でスクロールする。
 * header はリストの先頭に入れる項目（headerCount 個）。onMove(from, to) は指を離したときに1回だけ呼ぶ。
 * handleEnd は行の右端からつまみの右端までの距離。
 */
@Composable
fun <T> ReorderableList(
    items: List<T>,
    onMove: (Int, Int) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    headerCount: Int = 0,
    header: LazyListScope.() -> Unit = {},
    handleWidth: Dp = 52.dp,
    handleEnd: Dp = ScrollerWidth,
    footer: LazyListScope.() -> Unit = {},
    row: @Composable (index: Int, item: T, dragging: Boolean) -> Unit,
) {
    var local by remember(items) { mutableStateOf(items) }
    var dragIndex by remember { mutableStateOf<Int?>(null) }
    var dragFrom by remember { mutableIntStateOf(-1) }
    var pointerY by remember { mutableFloatStateOf(0f) }
    var viewH by remember { mutableFloatStateOf(0f) }
    val localNow by rememberUpdatedState(local)
    val onMoveNow by rememberUpdatedState(onMove)
    val density = LocalDensity.current

    fun updateTarget() {
        val di = dragIndex ?: return
        val info = state.layoutInfo.visibleItemsInfo.firstOrNull { pointerY >= it.offset && pointerY < it.offset + it.size } ?: return
        val t = info.index - headerCount
        if (t != di && t in localNow.indices) {
            val l = localNow.toMutableList()
            l.add(t, l.removeAt(di))
            local = l
            dragIndex = t
        }
    }

    // 端に来たら自動スクロール
    LaunchedEffect(dragIndex != null) {
        if (dragIndex == null) return@LaunchedEffect
        val edge = with(density) { 72.dp.toPx() }
        val maxSpeed = with(density) { 18.dp.toPx() }
        while (dragIndex != null) {
            val speed = when {
                pointerY < edge -> -maxSpeed * (1 - (pointerY / edge).coerceIn(0f, 1f))
                pointerY > viewH - edge -> maxSpeed * (1 - ((viewH - pointerY) / edge).coerceIn(0f, 1f))
                else -> 0f
            }
            if (speed != 0f) {
                state.scrollBy(speed)
                updateTarget()
            }
            withFrameNanos { }
        }
    }

    Box(
        modifier.fillMaxSize().pointerInput(headerCount) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                viewH = size.height.toFloat()
                val right = size.width - handleEnd.toPx()
                if (down.position.x < right - handleWidth.toPx() || down.position.x > right) return@awaitEachGesture
                val info = state.layoutInfo.visibleItemsInfo.firstOrNull { down.position.y >= it.offset && down.position.y < it.offset + it.size }
                    ?: return@awaitEachGesture
                val idx = info.index - headerCount
                if (idx !in localNow.indices) return@awaitEachGesture
                down.consume()
                dragIndex = idx
                dragFrom = idx
                pointerY = down.position.y
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) break
                    pointerY = ch.position.y
                    ch.consume()
                    updateTarget()
                }
                val to = dragIndex
                dragIndex = null
                if (to != null && dragFrom >= 0 && to != dragFrom) onMoveNow(dragFrom, to)
                dragFrom = -1
            }
        },
    ) {
        LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
            header()
            itemsIndexed(local, key = { i, _ -> i }) { i, item ->
                Box(Modifier.background(if (dragIndex == i) Color(0xFF34413F) else Color.Transparent)) {
                    row(i, item, dragIndex == i)
                }
            }
            footer()
        }
    }
}
