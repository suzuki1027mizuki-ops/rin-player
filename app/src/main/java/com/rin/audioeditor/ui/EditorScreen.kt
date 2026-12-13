package com.rin.audioeditor.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.TrendingDown
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rin.audioeditor.data.Jobs
import com.rin.audioeditor.data.ProjectStore
import com.rin.audioeditor.data.Settings
import com.rin.audioeditor.edit.Clip
import com.rin.audioeditor.edit.EditorController
import com.rin.audioeditor.edit.Marker
import com.rin.audioeditor.edit.MarkerKind
import com.rin.audioeditor.edit.Markers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

@Composable
fun EditorScreen(
    projectId: String,
    store: ProjectStore,
    settings: Settings,
    settingsVersion: Int,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var ctrl by remember { mutableStateOf<EditorController?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(projectId) {
        val r = withContext(Dispatchers.IO) {
            runCatching {
                val p = store.loadProject(projectId) ?: error("プロジェクトが見つかりません")
                val s = store.loadSource(p.sourceId) ?: error("元の音声データが見つかりません")
                val peaks = store.loadPeaks(p.sourceId) ?: error("波形データが見つかりません")
                Triple(p, s, peaks)
            }
        }
        r.onSuccess { (p, s, peaks) ->
            ctrl = EditorController(ctx.applicationContext, store, settings, p, s, peaks, scope)
        }.onFailure { error = it.message }
    }
    DisposableEffect(Unit) {
        onDispose { ctrl?.dispose() }
    }
    LaunchedEffect(settingsVersion) { ctrl?.recompute() }

    val c = ctrl
    if (c == null) {
        BackHandler { onBack() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (error != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("開けませんでした: $error")
                    TextButton(onClick = onBack) { Text("戻る") }
                }
            } else CircularProgressIndicator()
        }
        return
    }
    EditorContent(c, settings, onBack, onOpenSettings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorContent(
    c: EditorController,
    settings: Settings,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var menuOpen by remember { mutableStateOf(false) }
    var fadeMenuOpen by remember { mutableStateOf(false) }
    var jumpDialog by remember { mutableStateOf(false) }
    var gainClip by remember { mutableStateOf<Clip?>(null) }
    var fadeInDialog by remember { mutableStateOf(false) }
    var fadeOutDialog by remember { mutableStateOf(false) }
    // 0: なし, 1: 保存先の設定が必要, 2: ファイル名入力
    var exportStage by remember { mutableStateOf(0) }
    var folderProblem by remember { mutableStateOf("") }

    BackHandler(enabled = c.busy == null) {
        c.stopPlayback()
        onBack()
    }

    LaunchedEffect(c) {
        snapshotFlow { c.message }.collect { m ->
            if (m != null) {
                c.message = null
                snackbar.currentSnackbarData?.dismiss()
                // 表示し終わるのを待たずに次のメッセージを受け取る
                scope.launch { snackbar.showSnackbar(m) }
            }
        }
    }
    LaunchedEffect(c.isPlaying) {
        while (c.isPlaying) {
            withFrameMillis { }
            // 動画のときは波形の更新を半分に間引いて、映像の処理を優先する
            if (c.source.isVideo) withFrameMillis { }
            c.pollPlayback()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_PAUSE) {
                c.stopPlayback()
                c.saveNow()
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            settings.setSaveTree(uri)
            exportStage = 2
        } else exportStage = 0
    }

    fun startExport() {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { settings.isSaveTreeUsable() }
            folderProblem = if (settings.saveTree == null) "保存先フォルダがまだ設定されていません。" else "設定されている保存先フォルダが見つからないか、書き込めません。"
            exportStage = if (ok) 2 else 1
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(c.project.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 18.sp) },
                navigationIcon = {
                    IconButton(onClick = { c.stopPlayback(); onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") }
                },
                actions = {
                    IconButton(onClick = c::undo, enabled = c.canUndo) { Icon(Icons.AutoMirrored.Filled.Undo, "元に戻す") }
                    IconButton(onClick = c::redo, enabled = c.canRedo) { Icon(Icons.AutoMirrored.Filled.Redo, "やり直す") }
                    IconButton(onClick = { startExport() }) { Icon(Icons.Filled.Save, "書き出し") }
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("ループを再検出") }, onClick = { menuOpen = false; c.redetectLoops() })
                            DropdownMenuItem(text = { Text("設定") }, onClick = { menuOpen = false; c.stopPlayback(); onOpenSettings() })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (c.source.isVideo) VideoPane(c)
            TimeBar(c) { jumpDialog = true }
            TimelineView(c, Modifier.fillMaxWidth().height(230.dp))

            // 操作ボタン
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                ToolButton(Icons.Filled.SkipPrevious, "前の印") { c.prevMarker() }
                ToolButton(if (c.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (c.isPlaying) "停止" else "再生") { c.togglePlay() }
                ToolButton(Icons.Filled.SkipNext, "次の印") { c.nextMarker() }
                ToolButton(Icons.Filled.Timer, "時刻へ") { jumpDialog = true }
                ToolButton(Icons.AutoMirrored.Filled.VolumeUp, "音量") {
                    val t = c.gainTarget()
                    if (t == null) c.message = "音量を変えるクリップをタップして選んでください"
                    else {
                        c.stopPlayback(); gainClip = t
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                ToolButton(Icons.Filled.ContentCut, "切る") { c.cut() }
                ToolButton(Icons.Filled.Delete, "捨てる") { c.discard() }
                ToolButton(Icons.Filled.Link, "つなげる") { c.join() }
                ToolButton(Icons.AutoMirrored.Filled.TrendingUp, "IN ${fmtShort(settings.fadeInSec)}秒") { c.fadeInQuick() }
                ToolButton(Icons.AutoMirrored.Filled.TrendingDown, "OUT ${fmtShort(settings.fadeOutSec)}秒") { c.fadeOutQuick() }
                Box {
                    ToolButton(Icons.Filled.Tune, "フェード") { fadeMenuOpen = true }
                    DropdownMenu(expanded = fadeMenuOpen, onDismissRequest = { fadeMenuOpen = false }) {
                        DropdownMenuItem(text = { Text("カーソルまで○秒フェードイン…") }, onClick = { fadeMenuOpen = false; fadeInDialog = true })
                        DropdownMenuItem(text = { Text("カーソルから○秒フェードアウト…") }, onClick = { fadeMenuOpen = false; fadeOutDialog = true })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("選んだクリップ全体をフェードイン") }, onClick = { fadeMenuOpen = false; c.fadeWholeIn() })
                        DropdownMenuItem(text = { Text("選んだクリップ全体をフェードアウト") }, onClick = { fadeMenuOpen = false; c.fadeWholeOut() })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("フェードを解除") }, onClick = { fadeMenuOpen = false; c.clearFades() })
                    }
                }
            }
            HorizontalDivider(Modifier.padding(top = 4.dp))
            MarkerList(c, Modifier.weight(1f))
        }
    }

    gainClip?.let { g ->
        VolumeDialog(
            clip = g,
            number = c.clips.indexOfFirst { it.id == g.id } + 1,
            peak = c.peaks.absMax(g.srcStart, g.srcEnd).toDouble(),
            onConfirm = { gainClip = null; c.setGain(g.id, it) },
            onDismiss = { gainClip = null },
        )
    }
    if (jumpDialog) {
        TextInputDialog(
            title = "時刻へ移動",
            initial = String.format(Locale.US, "%.3f", c.cursor / c.sampleRate),
            label = "秒（例: 72.035 または 1:12.035）",
            numeric = false,
            onConfirm = { s ->
                val sec = parseSeconds(s)
                if (sec == null) c.message = "時刻を読み取れませんでした"
                else c.jumpTo(sec * c.sampleRate)
                jumpDialog = false
            },
            onDismiss = { jumpDialog = false },
        )
    }
    if (fadeInDialog) {
        TextInputDialog(
            title = "カーソルまでフェードイン",
            initial = fmtShort(settings.fadeInSec),
            label = "フェードの長さ",
            suffix = "秒",
            numeric = true,
            onConfirm = { s ->
                val v = parseSeconds(s)
                fadeInDialog = false
                if (v == null || v <= 0) c.message = "秒数を読み取れませんでした" else c.fadeInTo(v)
            },
            onDismiss = { fadeInDialog = false },
        )
    }
    if (fadeOutDialog) {
        TextInputDialog(
            title = "カーソルからフェードアウト",
            initial = fmtShort(settings.fadeOutSec),
            label = "フェードの長さ",
            suffix = "秒",
            numeric = true,
            onConfirm = { s ->
                val v = parseSeconds(s)
                fadeOutDialog = false
                if (v == null || v <= 0) c.message = "秒数を読み取れませんでした" else c.fadeOutFrom(v)
            },
            onDismiss = { fadeOutDialog = false },
        )
    }
    if (exportStage == 1) {
        AlertDialog(
            onDismissRequest = { exportStage = 0 },
            title = { Text("保存先フォルダ") },
            text = { Text("$folderProblem\n書き出したファイルを保存するフォルダを選んでください。以後は確認なしでそこに保存します。") },
            confirmButton = { TextButton(onClick = { treeLauncher.launch(null) }) { Text("フォルダを選ぶ") } },
            dismissButton = { TextButton(onClick = { exportStage = 0 }) { Text("キャンセル") } },
        )
    }
    if (exportStage == 2) {
        val ext = Jobs.outputExt(c.source)
        TextInputDialog(
            title = "書き出し（.$ext）",
            initial = "",
            label = "ファイル名",
            placeholder = "空欄なら ${c.source.baseName}_edit",
            allowEmpty = true,
            suffix = ".$ext",
            confirmText = "保存",
            onConfirm = { s ->
                exportStage = 0
                val tree = settings.saveTree
                if (tree != null) c.export(Uri.parse(tree), if (s.isBlank()) "" else s)
            },
            onDismiss = { exportStage = 0 },
        )
    }
    c.busy?.let { title ->
        ProgressDialog(title, c.busyProgress, onCancel = { c.cancelBusy() })
    }
}

fun fmtShort(v: Double): String {
    val s = String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')
    return s.ifEmpty { "0" }
}

@Composable
private fun TimeBar(c: EditorController, onClick: () -> Unit) {
    val sel = c.clips.indexOfFirst { it.id == c.selectedId }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            Markers.fmt(c.cursor, c.sampleRate),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = Color(0xFFFF8A80),
        )
        Text(
            " / " + Markers.fmt(c.length.toDouble(), c.sampleRate),
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            color = Color(0xFFB0BEC5),
        )
        Spacer(Modifier.weight(1f))
        if (sel >= 0) {
            val cl = c.clips[sel]
            Text(
                "選択: クリップ${sel + 1}\n${Markers.fmt(cl.tlStart.toDouble(), c.sampleRate)}〜${Markers.fmt(cl.tlEnd.toDouble(), c.sampleRate)}",
                fontSize = 11.sp,
                textAlign = TextAlign.End,
                color = Color(0xFFECEFF1),
                lineHeight = 13.sp,
            )
        }
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier
            .width(64.dp)
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, modifier = Modifier.size(26.dp))
        Text(label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Clip)
    }
}

private fun kindColor(m: Marker): Color = when (m.kind) {
    MarkerKind.CLIP -> Color(0xFF90A4AE)
    MarkerKind.LOOP -> Color(LOOP_COLORS[m.group % LOOP_COLORS.size])
    MarkerKind.SILENT -> Color(0xFFE53935)
    MarkerKind.NEAR -> Color(0xFFFDD835)
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun MarkerList(c: EditorController, modifier: Modifier) {
    var removeGroup by remember { mutableStateOf<Int?>(null) }
    removeGroup?.let { g ->
        ConfirmDialog(
            title = "ループ${g + 1}を消す",
            text = "ループ${g + 1}の印（ほかの周に出てくる同じループも含む）を消します。間違えて消したときは、メニューの「ループを再検出」で戻せます。",
            confirmText = "消す",
            onConfirm = { c.removeLoopGroup(g); removeGroup = null },
            onDismiss = { removeGroup = null },
        )
    }
    var showClip by remember { mutableStateOf(true) }
    var showLoop by remember { mutableStateOf(true) }
    var showSilent by remember { mutableStateOf(true) }
    var showNear by remember { mutableStateOf(true) }
    val all = c.markers
    val items = remember(all, showClip, showLoop, showSilent, showNear) { all.filter {
        when (it.kind) {
            MarkerKind.CLIP -> showClip
            MarkerKind.LOOP -> showLoop
            MarkerKind.SILENT -> showSilent
            MarkerKind.NEAR -> showNear
        }
    }.distinctBy { it.frame to it.label } }
    val state = rememberLazyListState()
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = showClip, onClick = { showClip = !showClip }, label = { Text("クリップ", fontSize = 12.sp) })
            FilterChip(selected = showLoop, onClick = { showLoop = !showLoop }, label = { Text("ループ", fontSize = 12.sp) })
            FilterChip(selected = showSilent, onClick = { showSilent = !showSilent }, label = { Text("無音", fontSize = 12.sp) })
            FilterChip(selected = showNear, onClick = { showNear = !showNear }, label = { Text("ほぼ無音", fontSize = 12.sp) })
        }
        if (items.isEmpty()) {
            Text("表示する印がありません", Modifier.padding(16.dp), color = Color.Gray)
        } else if (showLoop && items.any { it.kind == MarkerKind.LOOP }) {
            Text("ループの行を長押しすると、そのループを消せます", Modifier.padding(horizontal = 12.dp, vertical = 2.dp), color = Color.Gray, fontSize = 11.sp)
        }
        val tol = c.sampleRate / 1000
        LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
            items(items, key = { "${it.frame}:${it.label}" }) { m ->
                val here by remember(m) { derivedStateOf { abs(m.frame - c.cursor.roundToLong()) <= tol } }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(if (here) Color(0x33FF5252) else Color.Transparent)
                        .combinedClickable(
                            onClick = { c.jumpTo(m.frame.toDouble()) },
                            onLongClick = if (m.kind == MarkerKind.LOOP) ({ removeGroup = m.group }) else null,
                        )
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(width = 4.dp, height = 18.dp).background(kindColor(m)))
                    Spacer(Modifier.width(10.dp))
                    Text(m.label, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(Markers.fmt(m.frame.toDouble(), c.sampleRate), fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}
