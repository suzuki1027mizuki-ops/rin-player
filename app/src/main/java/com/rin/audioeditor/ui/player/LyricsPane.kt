package com.rin.audioeditor.ui.player

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.player.Lyrics
import com.rin.audioeditor.player.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** 再生画面の歌詞表示。時刻つき（LRC）なら今の行を光らせて自動でスクロールする。 */
@Composable
fun LyricsPane(song: Song, posMs: Long, onSeek: (Long) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    var doc by remember(song.id) { mutableStateOf<Lyrics.Doc?>(null) }
    var loading by remember(song.id) { mutableStateOf(true) }
    var menu by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }

    LaunchedEffect(song.id, version) {
        loading = true
        doc = withContext(Dispatchers.IO) { runCatching { Lyrics.load(ctx.applicationContext, song) }.getOrNull() }
        loading = false
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val t = withContext(Dispatchers.IO) { Lyrics.readFile(ctx, uri) }
            if (t.isNullOrBlank()) a.toast("読み込めませんでした")
            else {
                withContext(Dispatchers.IO) { Lyrics.save(song.id, t) }
                version++
            }
        }
    }

    Box(modifier.clipToBounds()) {
        val d = doc
        when {
            loading -> Text("歌詞を探しています…", Modifier.align(Alignment.Center), color = SubText)
            d == null -> Column(
                Modifier.align(Alignment.Center).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("歌詞がありません", color = SubText)
                OutlinedButton(onClick = { search = true }) { Text("ネットで探す（lrclib.net）") }
                OutlinedButton(onClick = { edit = true }) { Text("貼り付けて追加") }
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(".lrc ファイルを選ぶ") }
            }
            d.synced -> SyncedLyrics(d, posMs, onSeek, onClose)
            else -> Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).pointerInput(Unit) { detectTapGestures(onDoubleTap = { onClose() }) }
                    .padding(start = 8.dp, end = 40.dp, top = 12.dp, bottom = 24.dp),
            ) {
                d.lines.forEach { Text(it.text, fontSize = 17.sp, lineHeight = 28.sp, color = Color(0xFFE0E0E0)) }
            }
        }
        Box(Modifier.align(Alignment.TopEnd)) {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "歌詞のメニュー", tint = SubText) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                val close = { menu = false }
                MI(if (d == null) "貼り付けて追加" else "編集", close) { edit = true }
                MI("ネットで探す（lrclib.net）", close) { search = true }
                MI("ファイルから読み込む", close) { picker.launch(arrayOf("*/*")) }
                if (d != null && Lyrics.hasSaved(song.id)) MI("保存した歌詞を消す", close) {
                    scope.launch {
                        withContext(Dispatchers.IO) { Lyrics.delete(song.id) }
                        version++
                    }
                }
                if (d != null) {
                    HorizontalDivider()
                    Text("出どころ：${d.source}", fontSize = 12.sp, color = SubText, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
                MI("ジャケットに戻す", close) { onClose() }
            }
        }
    }

    if (edit) LyricsEditDialog(doc?.raw.orEmpty(), onDismiss = { edit = false }) { text ->
        scope.launch {
            withContext(Dispatchers.IO) { if (text.isBlank()) Lyrics.delete(song.id) else Lyrics.save(song.id, text) }
            version++
        }
    }
    if (search) LyricsSearchDialog(song, onDismiss = { search = false }) { text ->
        scope.launch {
            withContext(Dispatchers.IO) { Lyrics.save(song.id, text) }
            version++
            a.toast("歌詞を保存しました")
        }
    }
}

@Composable
private fun SyncedLyrics(d: Lyrics.Doc, posMs: Long, onSeek: (Long) -> Unit, onClose: () -> Unit) {
    val state = rememberLazyListState()
    // 少し早めに次の行へ
    val cur = d.lines.indexOfLast { it.timeMs <= posMs + 250 }
    val dragged by state.interactionSource.collectIsDraggedAsState()
    var userScrolledAt by remember { mutableStateOf(0L) }
    LaunchedEffect(dragged) { if (dragged) userScrolledAt = System.currentTimeMillis() }
    LaunchedEffect(cur, userScrolledAt) {
        // 指でスクロールした直後は、勝手に戻さない
        val wait = 3000 - (System.currentTimeMillis() - userScrolledAt)
        if (wait > 0) delay(wait)
        if (cur < 0) return@LaunchedEffect
        val h = state.layoutInfo.viewportSize.height
        state.animateScrollToItem(cur, -(h / 3))
    }
    LazyColumn(
        state = state,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 120.dp),
    ) {
        itemsIndexed(d.lines) { i, line ->
            val on = i == cur
            Text(
                line.text.ifEmpty { "♪" },
                fontSize = if (on) 21.sp else 18.sp,
                lineHeight = 28.sp,
                fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                color = if (on) Color.White else if (i < cur) Color(0xFF7A7A7A) else Color(0xFFA8A8A8),
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth().clickable { onSeek(line.timeMs) }.padding(horizontal = 8.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
private fun LyricsEditDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("歌詞") },
        text = {
            Column {
                Text("[00:12.34] のような時刻つき（LRC 形式）なら、再生に合わせて表示します。", fontSize = 12.sp, color = SubText)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp))
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text); onDismiss() }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun LyricsSearchDialog(song: Song, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var results by remember { mutableStateOf<List<Lyrics.Candidate>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Lyrics.Candidate?>(null) }
    LaunchedEffect(song.id) {
        val r = withContext(Dispatchers.IO) { runCatching { Lyrics.search(song) } }
        failed = r.isFailure
        results = r.getOrNull().orEmpty()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("歌詞をネットで探す") },
        text = {
            Column {
                Text("曲名とアーティスト名を lrclib.net に送って探します。", fontSize = 12.sp, color = SubText)
                Spacer(Modifier.height(8.dp))
                val r = results
                when {
                    r == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    r.isEmpty() -> Text(if (failed) "つながりませんでした" else "見つかりませんでした", color = SubText)
                    else -> LazyColumn(Modifier.heightIn(max = 400.dp)) {
                        itemsIndexed(r) { _, c ->
                            Row(
                                Modifier.fillMaxWidth().clickable { preview = c }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(c.title, maxLines = 1)
                                    Text(
                                        listOf(c.artist, c.album).filter { it.isNotBlank() }.joinToString(" ・ "),
                                        fontSize = 12.sp, color = SubText, maxLines = 1,
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(String.format(Locale.US, "%d:%02d", c.durationSec / 60, c.durationSec % 60), fontSize = 12.sp, color = SubText)
                                    Text(if (c.synced != null) "時刻つき" else "文章のみ", fontSize = 11.sp, color = if (c.synced != null) Accent else SubText)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
    preview?.let { c ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(c.title) },
            text = {
                Text(
                    Lyrics.parse(c.text, "").lines.joinToString("\n") { it.text },
                    Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), fontSize = 14.sp,
                )
            },
            confirmButton = { TextButton(onClick = { onPick(c.text); preview = null; onDismiss() }) { Text("これを使う") } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("戻る") } },
        )
    }
}
