package com.rin.audioeditor.ui.player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Button
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import com.rin.audioeditor.player.Eq
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Playlists
import com.rin.audioeditor.player.Queues
import com.rin.audioeditor.player.SleepTimer
import com.rin.audioeditor.ui.TextInputDialog
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

/**
 * 再生位置を定期的に読む。電池のため、再生中かつ画面が見えているときだけ動かす
 * （止まっているときはシークなどのたびに 1 回だけ読む）。
 */
@Composable
fun rememberPosition(intervalMs: Long): Long {
    var pos by remember { mutableLongStateOf(PlayerConn.songPosition()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val playing = PlayerConn.isPlaying
    LaunchedEffect(intervalMs, playing, PlayerConn.currentId, PlayerConn.posVersion, lifecycle) {
        pos = PlayerConn.songPosition()
        if (!playing) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                pos = PlayerConn.songPosition()
                delay(intervalMs)
            }
        }
    }
    return pos
}

@Composable
fun MiniPlayer(onOpen: () -> Unit) {
    val song = PlayerConn.currentSong ?: return
    val pos = rememberPosition(500)
    val dur = PlayerConn.currentLoop?.endMs ?: PlayerConn.durationMs
    // 上へスワイプで再生画面を開く。左右にスワイプで前/次の曲
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dx = remember { Animatable(0f) }
    var dy by remember { mutableFloatStateOf(0f) }
    var width by remember { mutableIntStateOf(1) }
    val swipe = Modifier.swipe(
        horizontal = true, vertical = true,
        onDrag = { axis, d ->
            if (axis == SwipeAxis.Vertical) dy += d else scope.launch { dx.snapTo(dx.value + d) }
        },
        onEnd = { axis, v ->
            val minPx = with(density) { 32.dp.toPx() }
            val flingPx = with(density) { 600.dp.toPx() }
            if (axis == SwipeAxis.Vertical) {
                if (dy < -minPx || (v < -flingPx && dy < 0)) onOpen()
                dy = 0f
            } else scope.launch {
                val x = dx.value
                val next = x < 0
                val far = abs(x) > width * 0.25f || (abs(v) > flingPx && abs(x) > minPx && (v < 0) == next)
                if (far && (!next || PlayerConn.hasNext())) {
                    dx.animateTo(if (next) -width.toFloat() else width.toFloat(), tween(140))
                    if (next) PlayerConn.next() else PlayerConn.prevItem()
                    dx.snapTo(if (next) width.toFloat() else -width.toFloat())
                    dx.animateTo(0f, tween(200))
                } else dx.animateTo(0f, tween(200))
            }
        },
    )
    Surface(color = Color(0xFF232323), modifier = Modifier.onSizeChanged { width = it.width.coerceAtLeast(1) }) {
        Column {
            LinearProgressIndicator(
                progress = { if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = Accent,
                trackColor = Color(0xFF3A3A3A),
                drawStopIndicator = {},
            )
            Row(
                Modifier.fillMaxWidth().then(swipe).clickable(onClick = onOpen).padding(start = 10.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val slide = Modifier.graphicsLayer {
                    translationX = dx.value
                    alpha = 1f - (abs(dx.value) / width).coerceIn(0f, 0.7f)
                }
                AlbumArt(song, 42.dp, slide)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).then(slide)) {
                    Text(song.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(song.artist, fontSize = 12.sp, color = SubText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = PlayerConn::togglePlay) {
                    Icon(if (PlayerConn.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (PlayerConn.isPlaying) "一時停止" else "再生")
                }
                IconButton(onClick = PlayerConn::next) { Icon(Icons.Filled.SkipNext, "次の曲") }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NowPlayingScreen(open: Boolean, onClose: () -> Unit, onOpenQueue: () -> Unit) {
    val a = LocalActions.current
    val song = PlayerConn.currentSong
    val qs by Queues.state.collectAsState()
    val favs by Playlists.state.collectAsState()
    val pos = rememberPosition(200)
    val loop = PlayerConn.currentLoop
    // 無限ループ中は、曲の頭からループの終わりまでをシークバーに出す
    val dur = loop?.endMs ?: PlayerConn.durationMs
    var seeking by remember { mutableStateOf<Float?>(null) }
    var menu by remember { mutableStateOf(false) }
    var sleep by remember { mutableStateOf(false) }
    var speed by remember { mutableStateOf(false) }
    var lyrics by rememberSaveable { mutableStateOf(false) }

    // 上のバーやジャケットを下へスワイプすると、画面ごと下へずらして閉じる。ジャケットを左右にスワイプすると前/次の曲
    val scope = rememberCoroutineScope()
    val dragY = remember { Animatable(0f) }
    val artX = remember { Animatable(0f) }
    var closing by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    // 閉じる途中でまた開いたときは元の位置に戻す
    LaunchedEffect(open) { if (open) { closing = false; dragY.snapTo(0f) } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val fullH = constraints.maxHeight.toFloat()
    val fullW = constraints.maxWidth.toFloat()
    val minPx = with(density) { 48.dp.toPx() }
    val flingPx = with(density) { 600.dp.toPx() }
    fun onDrag(axis: SwipeAxis, d: Float) {
        if (closing) return
        scope.launch {
            if (axis == SwipeAxis.Vertical) dragY.snapTo((dragY.value + d).coerceAtLeast(0f))
            else artX.snapTo(artX.value + d)
        }
    }
    fun onEnd(axis: SwipeAxis, v: Float) {
        scope.launch {
            if (axis == SwipeAxis.Vertical) {
                if ((v > flingPx && dragY.value > minPx) || dragY.value > fullH * 0.25f) {
                    closing = true
                    dragY.animateTo(fullH, tween(180))
                    onClose()
                } else dragY.animateTo(0f, tween(200))
            } else {
                val x = artX.value
                val next = x < 0
                val far = abs(x) > fullW * 0.25f || (abs(v) > flingPx && abs(x) > minPx && (v < 0) == next)
                if (far && (!next || PlayerConn.hasNext())) {
                    artX.animateTo(if (next) -fullW else fullW, tween(150))
                    if (next) PlayerConn.next() else PlayerConn.prevItem()
                    artX.snapTo(if (next) fullW else -fullW)
                    artX.animateTo(0f, tween(220))
                } else artX.animateTo(0f, tween(200))
            }
        }
    }
    val swipeDown = Modifier.swipe(horizontal = false, vertical = true, onDrag = ::onDrag, onEnd = ::onEnd)
    val swipeArt = Modifier.swipe(horizontal = song != null, vertical = true, onDrag = ::onDrag, onEnd = ::onEnd)

    Surface(Modifier.fillMaxSize().graphicsLayer { translationY = dragY.value }, color = Color(0xFF151515)) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().then(swipeDown).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Filled.KeyboardArrowDown, "閉じる", Modifier.size(32.dp)) }
                val q = qs.active
                Text(
                    "キュー${qs.number(q.id)}・${if (q.items.isEmpty()) 0 else q.index + 1} / ${q.items.size}",
                    Modifier.weight(1f), textAlign = TextAlign.Center, color = SubText, fontSize = 13.sp,
                )
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        val close = { menu = false }
                        MI("スリープタイマー", close) { sleep = true }
                        MI("再生速度（${fmtSpeed(PlayerConn.speed)}）", close) { speed = true }
                        MI("イコライザー", close) { a.showEq = true }
                        if (song != null) {
                            MI("プレイリストに追加…", close) { a.playlistPick = listOf(song) }
                            MI("無限ループ再生…", close) { a.loop = song }
                            MI("ループ編集で開く", close) { a.edit = song }
                            MI("詳細", close) { a.details = song }
                            MI("タグを編集…", close) { a.tagEdit = song }
                        }
                    }
                }
            }

            if (lyrics && song != null) {
                LyricsPane(
                    song, pos, onSeek = { PlayerConn.seekTo(it) }, onClose = { lyrics = false },
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp),
                )
            } else {
                Box(Modifier.fillMaxWidth().weight(1f).then(swipeArt).padding(horizontal = 32.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
                    // ジャケットをタップすると歌詞
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(1f)
                            .graphicsLayer {
                                translationX = artX.value
                                alpha = 1f - (abs(artX.value) / fullW).coerceIn(0f, 0.6f)
                            }
                            .clickable(enabled = song != null) { lyrics = true },
                    ) {
                        AlbumArt(song, 320.dp, Modifier.fillMaxSize(), corner = 12.dp)
                    }
                }
            }

            Column(Modifier.padding(horizontal = 24.dp)) {
                Text(
                    song?.title ?: "再生する曲がありません", fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    modifier = Modifier.fillMaxWidth().basicMarquee(),
                )
                Text(
                    song?.let { "${it.artist} ・ ${it.album}" } ?: "ライブラリから曲を選んでください",
                    color = SubText, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(12.dp))
                val shown = seeking ?: if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
                Slider(
                    value = shown,
                    onValueChange = { seeking = it },
                    onValueChangeFinished = {
                        seeking?.let { PlayerConn.seekTo((it * dur).toLong()) }
                        seeking = null
                    },
                    enabled = song != null && dur > 0,
                )
                Row(Modifier.fillMaxWidth()) {
                    Text(fmtMs(seeking?.let { (it * dur).toLong() } ?: pos), fontSize = 12.sp, color = SubText)
                    Spacer(Modifier.weight(1f))
                    Text(if (loop != null) "∞ ループ ${fmtMs(loop.startMs)}〜${fmtMs(loop.endMs)}" else fmtMs(dur), fontSize = 12.sp, color = if (loop != null) Accent else SubText)
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = PlayerConn::toggleShuffle) {
                    Icon(Icons.Filled.Shuffle, "シャッフル", tint = if (PlayerConn.shuffle) Accent else SubText)
                }
                IconButton(onClick = PlayerConn::prev, Modifier.size(56.dp)) { Icon(Icons.Filled.SkipPrevious, "前の曲", Modifier.size(36.dp)) }
                FilledIconButton(
                    onClick = PlayerConn::togglePlay, modifier = Modifier.size(72.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Color.Black),
                ) {
                    Icon(if (PlayerConn.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (PlayerConn.isPlaying) "一時停止" else "再生", Modifier.size(40.dp))
                }
                IconButton(onClick = PlayerConn::next, Modifier.size(56.dp)) { Icon(Icons.Filled.SkipNext, "次の曲", Modifier.size(36.dp)) }
                IconButton(onClick = PlayerConn::cycleRepeat) {
                    when (PlayerConn.repeatMode) {
                        Player.REPEAT_MODE_ONE -> Icon(Icons.Filled.RepeatOne, "1曲リピート", tint = Accent)
                        Player.REPEAT_MODE_ALL -> Icon(Icons.Filled.Repeat, "キューをリピート", tint = Accent)
                        else -> Icon(Icons.Filled.Repeat, "リピートなし", tint = SubText)
                    }
                }
            }

            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                val fav = song != null && favs.firstOrNull { it.id == Playlists.FAVORITES }?.items?.contains(song.id) == true
                IconLabel(if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "お気に入り") {
                    song?.let { Playlists.toggleFavorite(it.id) }
                }
                SleepLabel { sleep = true }
                IconLabel(Icons.AutoMirrored.Filled.QueueMusic, "キュー", onOpenQueue)
                IconLabel(Icons.Filled.Lyrics, if (lyrics) "ジャケット" else "歌詞") { lyrics = !lyrics }
                IconLabel(Icons.Filled.ContentCut, "編集") { song?.let { a.edit = it } }
            }
        }
    }
    }

    if (sleep) SleepDialog { sleep = false }
    if (speed) SpeedDialog { speed = false }
}

@Composable
private fun SleepLabel(onClick: () -> Unit) {
    var remain by remember { mutableLongStateOf(SleepTimer.remainingMs()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(SleepTimer.endAt, lifecycle) {
        remain = SleepTimer.remainingMs()
        if (SleepTimer.endAt == 0L) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (SleepTimer.endAt != 0L) {
                remain = SleepTimer.remainingMs()
                delay(1000)
            }
            remain = 0
        }
    }
    IconLabel(Icons.Filled.Bedtime, if (remain > 0) fmtMs(remain) else "タイマー", onClick)
}

private fun fmtSpeed(v: Float) = String.format(Locale.US, "%.2fx", v).replace(".00x", ".0x")

@Composable
private fun SleepDialog(onDismiss: () -> Unit) {
    var custom by remember { mutableStateOf(false) }
    if (custom) {
        TextInputDialog(
            title = "スリープタイマー", initial = "", label = "分", numeric = true, suffix = "分後に停止",
            onConfirm = { s -> s.trim().toIntOrNull()?.takeIf { it > 0 }?.let { SleepTimer.set(it) }; onDismiss() },
            onDismiss = onDismiss,
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("スリープタイマー") },
        text = {
            LazyColumn {
                if (SleepTimer.endAt != 0L) item {
                    PickRow(Icons.Filled.Bedtime, "タイマーを解除（残り ${fmtMs(SleepTimer.remainingMs())}）", null) { SleepTimer.cancel(); onDismiss() }
                }
                items(listOf(10, 15, 30, 45, 60, 90, 120)) { m ->
                    PickRow(Icons.Filled.Bedtime, "${m}分後に停止", null) { SleepTimer.set(m); onDismiss() }
                }
                item { PickRow(Icons.Filled.Bedtime, "時間を入力…", null) { custom = true } }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

@Composable
private fun SpeedDialog(onDismiss: () -> Unit) {
    var v by remember { mutableFloatStateOf(PlayerConn.speed) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("再生速度 ${fmtSpeed(v)}") },
        text = {
            Column {
                Slider(value = v, onValueChange = { v = (Math.round(it * 20) / 20f) }, valueRange = 0.5f..2f, steps = 29)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0.75f, 1f, 1.25f, 1.5f).forEach { p -> OutlinedButton(onClick = { v = p }) { Text(fmtSpeed(p), fontSize = 12.sp) } }
                }
            }
        },
        confirmButton = { TextButton(onClick = { PlayerConn.changeSpeed(v); onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
fun EqDialog(onDismiss: () -> Unit) {
    // 設定は変えるたびに新しい Config になる。それをこの中の各部分に渡して、変更を表示に反映させる
    val cfg = Eq.version.let { Eq.config }
    val preset = Eq.presetName
    var presetMenu by remember { mutableStateOf(false) }
    val on = cfg.enabled
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("イコライザー", Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = { Eq.setEnabled(it) })
            }
        },
        text = {
            Column {
                Text("帯域の数", fontSize = 12.sp, color = SubText)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Eq.BAND_CHOICES.forEach { n ->
                        val pad = PaddingValues(horizontal = 10.dp)
                        if (n == cfg.gains.size) Button(onClick = {}, enabled = on, contentPadding = pad) { Text("$n") }
                        else OutlinedButton(onClick = { Eq.setBands(n) }, enabled = on, contentPadding = pad) { Text("$n") }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        OutlinedButton(onClick = { presetMenu = true }, enabled = on) {
                            Text(preset ?: "プリセット")
                        }
                        DropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                            Eq.presets.forEach { p ->
                                DropdownMenuItem(text = { Text(p.name) }, onClick = { presetMenu = false; Eq.usePreset(p) })
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { Eq.flat() }, enabled = on) { Text("すべて0に戻す") }
                }
                EqRow("全体", cfg.preampDb, Eq.PREAMP_DB, on) { Eq.setPreamp(it, save = false) }
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    for (b in cfg.freqs.indices) {
                        EqRow(fmtHz(cfg.freqs[b]), cfg.gains[b], Eq.MAX_DB, on) { Eq.setGain(b, it, save = false) }
                    }
                }
                Text("上げすぎて音が割れるときは「全体」を下げてください。", fontSize = 12.sp, color = SubText, modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

@Composable
private fun EqRow(label: String, value: Float, max: Float, enabled: Boolean, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(40.dp)) {
        Text(label, Modifier.width(44.dp), fontSize = 12.sp, color = SubText)
        Slider(
            value = value,
            onValueChange = { onChange(Math.round(it * 2) / 2f) },
            onValueChangeFinished = { Eq.save() },
            valueRange = -max..max,
            enabled = enabled,
            modifier = Modifier.weight(1f),
        )
        Text(String.format(Locale.US, "%+.1f", value), Modifier.width(40.dp), fontSize = 12.sp, textAlign = TextAlign.End)
    }
}

/** 60 → "60"、31.5 → "31.5"、1250 → "1.25k" */
private fun fmtHz(f: Float): String {
    val (v, unit) = if (f >= 1000) f / 1000 to "k" else f to ""
    val t = if (v == Math.round(v).toFloat()) Math.round(v).toString() else String.format(Locale.US, "%.2f", v).trimEnd('0')
    return t + unit
}
