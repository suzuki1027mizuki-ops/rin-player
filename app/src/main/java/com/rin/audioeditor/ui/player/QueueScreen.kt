package com.rin.audioeditor.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextOverflow
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Playlists
import com.rin.audioeditor.player.Queues
import com.rin.audioeditor.ui.ConfirmDialog
import com.rin.audioeditor.ui.TextInputDialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(modifier: Modifier) {
    val a = LocalActions.current
    val st by Queues.state.collectAsState()
    @Suppress("UNUSED_VARIABLE") val lib by Library.data.collectAsState()
    var viewId by remember { mutableLongStateOf(st.activeId) }
    // 再生中のキューが切り替わったら、それを表示する
    LaunchedEffect(st.activeId) { viewId = st.activeId }
    val q = st.byId(viewId) ?: st.active
    val isActive = q.id == st.activeId
    var menu by remember { mutableStateOf(false) }
    var saveAs by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var addSongs by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("キュー${st.number(q.id)}" + if (isActive) "（再生中）" else "") },
                actions = {
                    IconButton(onClick = { addSongs = true }) { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, "曲を追加") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            val close = { menu = false }
                            if (!isActive) MI("このキューに切り替える", close) { PlayerConn.switchQueue(q.id, -1, play = true) }
                            MI("順番を混ぜる", close) { PlayerConn.shuffleQueue(q.id) }
                            MI("プレイリストとして保存…", close) { saveAs = true }
                            MI("キューを空にする", close) { confirmClear = true }
                            MI("キューを削除", close) { confirmDelete = true }
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            LazyRow(contentPadding = PaddingValues(horizontal = 8.dp)) {
                itemsIndexed(st.queues, key = { _, it -> it.id }) { i, item ->
                    FilterChip(
                        selected = item.id == q.id,
                        onClick = { viewId = item.id },
                        label = {
                            val name = queueName(item)
                            Text(
                                if (name != null) "${i + 1} $name" else "${i + 1}",
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp),
                            )
                        },
                        leadingIcon = if (item.id == st.activeId) {
                            { Icon(Icons.AutoMirrored.Filled.VolumeUp, "再生中", Modifier.size(16.dp)) }
                        } else null,
                        modifier = Modifier.padding(horizontal = 3.dp),
                    )
                }
                item(key = "new") {
                    // キューを増やすボタンは、キューの番号の並びの最後に置く
                    IconButton(onClick = {
                        val id = Queues.create()
                        if (id == null) a.toast("キューは${Queues.MAX}個までです") else viewId = id
                    }) { Icon(Icons.Filled.Add, "新しいキュー") }
                }
            }
            val songs = q.items.map { Library.song(it) }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    (queueName(q)?.let { "$it・" } ?: "") + totalText(songs.filterNotNull()),
                    fontSize = 12.sp, color = SubText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (!isActive && q.items.isNotEmpty()) {
                    TextButton(onClick = { PlayerConn.switchQueue(q.id, -1, play = true) }) {
                        Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp)); Text("このキューを再生")
                    }
                }
            }
            HorizontalDivider()
            if (q.items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("キューは空です", color = SubText)
                        TextButton(onClick = { addSongs = true }) {
                            Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Text("曲を追加")
                        }
                    }
                }
            } else {
                // キューごとにスクロール位置を分ける（別のキューを見たとき、前のキューの位置のままにならないように）
                key(q.id) { QueueList(q.id, q.items, if (isActive) q.index else -1, q.index) }
            }
        }
    }

    if (addSongs) SongPickerDialog(
        title = "キュー${st.number(q.id)}に曲を追加",
        already = q.items.toSet(),
        onAdd = { songs ->
            PlayerConn.addToQueue(q.id, songs)
            a.toast("キュー${st.number(q.id)}に${songs.size}曲追加しました")
        },
        onDismiss = { addSongs = false },
    )
    if (saveAs) TextInputDialog(
        title = "プレイリストとして保存", initial = "キュー${st.number(q.id)}", label = "名前", confirmText = "保存",
        onConfirm = { Playlists.create(it.trim(), q.items); saveAs = false; a.toast("「${it.trim()}」を作りました") },
        onDismiss = { saveAs = false },
    )
    if (confirmClear) ConfirmDialog(
        title = "キューを空にする", text = "キュー${st.number(q.id)}の曲をすべて外します", confirmText = "空にする",
        onConfirm = { confirmClear = false; PlayerConn.clear(q.id) },
        onDismiss = { confirmClear = false },
    )
    if (confirmDelete) ConfirmDialog(
        title = "キューを削除", text = "キュー${st.number(q.id)}を削除します", confirmText = "削除",
        onConfirm = { confirmDelete = false; PlayerConn.deleteQueue(q.id) },
        onDismiss = { confirmDelete = false },
    )
}

/** キューの曲一覧。右端のつまみ（≡）をドラッグして並べ替える。 */
@Composable
private fun QueueList(queueId: Long, items: List<Long>, current: Int, startAt: Int) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val minPx = with(density) { 48.dp.toPx() }
    val flingPx = with(density) { 600.dp.toPx() }
    val state = rememberLazyListState()
    // 開いたとき、再生中（再生していないキューは前に聞いていた）曲が見えるようにする
    LaunchedEffect(queueId) {
        if (startAt > 2) state.scrollToItem(startAt - 2)
    }
    Box(Modifier.fillMaxSize()) {
        ReorderableList(
            items = items,
            onMove = { from, to -> PlayerConn.move(queueId, from, to) },
            modifier = Modifier.padding(end = if (items.size >= 40) ScrollerWidth else 0.dp),
            state = state,
            handleWidth = 44.dp,
            handleEnd = 0.dp,
        ) { i, id, dragging ->
            val song = Library.song(id)
            if (song == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("（見つからない曲）", color = SubText, modifier = Modifier.weight(1f).padding(16.dp))
                    IconButton(onClick = { PlayerConn.removeAt(queueId, i) }) { Icon(Icons.Filled.Close, "キューから外す", tint = SubText) }
                }
                return@ReorderableList
            }
            // 左右にスワイプして外す（× と同じ。どちらも「元に戻す」が出る）
            val remove = {
                PlayerConn.removeAt(queueId, i)
                a.toast("「${song.title}」を外しました", "元に戻す") { PlayerConn.insertAt(queueId, i, song) }
            }
            val off = remember(i, id) { Animatable(0f) }
            var w by remember { mutableIntStateOf(1) }
            Box(
                Modifier.onSizeChanged { w = it.width.coerceAtLeast(1) }.swipe(
                    horizontal = !dragging, vertical = false,
                    onDrag = { _, d -> scope.launch { off.snapTo(off.value + d) } },
                    onEnd = { _, v ->
                        scope.launch {
                            val x = off.value
                            if (abs(x) > w * 0.35f || (abs(v) > flingPx && abs(x) > minPx && (v < 0) == (x < 0))) {
                                off.animateTo(if (x < 0) -w.toFloat() else w.toFloat(), tween(150))
                                remove()
                            } else off.animateTo(0f, tween(200))
                        }
                    },
                ),
            ) {
                if (off.value != 0f) Row(
                    Modifier.matchParentSize().background(Color(0xFF5C2B2B)).padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (off.value > 0) Arrangement.Start else Arrangement.End,
                ) {
                    Icon(Icons.Filled.Delete, null, tint = Color.White)
                    Text("外す", color = Color.White, modifier = Modifier.padding(horizontal = 8.dp))
                }
                SongRow(
                    song,
                    highlighted = i == current && !dragging,
                    onClick = { PlayerConn.playAt(queueId, i) },
                    modifier = Modifier.graphicsLayer { translationX = off.value }.background(MaterialTheme.colorScheme.background),
                    leading = {
                        Text("${i + 1}", Modifier.width(28.dp), fontSize = 12.sp, color = SubText, textAlign = TextAlign.End)
                        Spacer(Modifier.width(8.dp))
                        AlbumArt(song, 40.dp)
                    },
                ) {
                    IconButton(onClick = remove) { Icon(Icons.Filled.Close, "キューから外す", tint = SubText) }
                    Icon(Icons.Filled.DragHandle, "並べ替え", tint = SubText, modifier = Modifier.padding(end = 12.dp).size(28.dp))
                }
            }
        }
        ListFastScroller(state, items.size) { "${it + 1}" }
    }
}
