package com.rin.audioeditor.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AllInclusive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.player.LoopPlay
import com.rin.audioeditor.player.LoopPoint
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Song
import com.rin.audioeditor.ui.parseSeconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

fun fmtPrecise(ms: Long): String {
    val s = ms / 1000
    return String.format(Locale.US, "%d:%02d.%03d", s / 60, s % 60, ms % 1000)
}

/** 無限ループ再生の設定。曲を解析してループ区間を選ぶ。 */
@Composable
fun LoopDialog(song: Song, onDismiss: () -> Unit) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    val points by LoopPlay.points.collectAsState()
    val current = points[song.id]
    var stage by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var cancel by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<Pair<LoopPoint, Int>>?>(null) }
    var manual by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { cancel = true } }

    fun apply(p: LoopPoint?) {
        val old = LoopPlay.pointFor(song.id)
        LoopPlay.set(song.id, p)
        PlayerConn.refreshSong(song.id, old)
        a.toast(if (p == null) "無限ループ再生を解除しました" else "無限ループ再生: ${fmtPrecise(p.startMs)}〜${fmtPrecise(p.endMs)}")
        onDismiss()
    }

    fun analyze() {
        stage = "準備中"
        cancel = false
        scope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching { LoopPlay.analyze(song.id, { st, p -> scope.launch { stage = st; progress = p } }, { cancel }) }
            }
            stage = null
            r.onSuccess { results = it }.onFailure { if (it !is InterruptedException) a.toast("解析できませんでした: ${it.message}") }
        }
    }

    if (manual) {
        ManualLoopDialog(song, current, onDone = { p -> manual = false; if (p != null) apply(p) })
        return
    }

    AlertDialog(
        onDismissRequest = { if (stage == null) onDismiss() },
        icon = { Icon(Icons.Filled.AllInclusive, null) },
        title = { Text("無限ループ再生") },
        text = {
            Column {
                Text(song.title, fontSize = 13.sp, color = SubText, maxLines = 1)
                Spacer(Modifier.height(8.dp))
                val st = stage
                val res = results
                when {
                    st != null -> {
                        Text(st)
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    }
                    res != null -> {
                        if (res.isEmpty()) Text("ループが見つかりませんでした。「時刻を指定」で区間を入力できます。")
                        else {
                            Text("繰り返す区間を選んでください", fontSize = 13.sp)
                            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                                itemsIndexed(res) { i, (p, count) ->
                                    Column(
                                        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { apply(p) }
                                            .padding(vertical = 8.dp, horizontal = 4.dp),
                                    ) {
                                        Text("候補${i + 1}${if (i == 0) "（おすすめ）" else ""}", color = if (i == 0) Accent else androidx.compose.ui.graphics.Color.Unspecified)
                                        Text(
                                            "${fmtPrecise(p.startMs)} 〜 ${fmtPrecise(p.endMs)}（1周 ${fmtMs(p.endMs - p.startMs)}・${count}回くり返し）",
                                            fontSize = 12.sp, color = SubText,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    current != null -> Text(
                        "ループ中: ${fmtPrecise(current.startMs)} 〜 ${fmtPrecise(current.endMs)}\n" +
                            "イントロのあと、この区間を切れ目なく繰り返します（約3時間）。",
                    )
                    else -> Text(
                        "曲を解析してループしている部分を探し、イントロのあとその部分を切れ目なく繰り返して再生します。\n" +
                            "解析には曲の長さに応じて数秒〜数十秒かかります。",
                    )
                }
            }
        },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (stage != null) TextButton(onClick = { cancel = true }) { Text("中止") }
                else {
                    TextButton(onClick = { manual = true }) { Text("時刻を指定") }
                    if (results == null) TextButton(onClick = { analyze() }) { Text(if (current == null) "解析する" else "選び直す") }
                }
            }
        },
        dismissButton = {
            if (stage == null) Row {
                if (current != null && results == null) TextButton(onClick = { apply(null) }) { Text("解除") }
                TextButton(onClick = onDismiss) { Text("閉じる") }
            }
        },
    )
}

@Composable
private fun ManualLoopDialog(song: Song, current: LoopPoint?, onDone: (LoopPoint?) -> Unit) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    var start by remember { mutableStateOf(current?.let { fmtPrecise(it.startMs) } ?: "") }
    var end by remember { mutableStateOf(current?.let { fmtPrecise(it.endMs) } ?: fmtPrecise(song.durationMs)) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDone(null) },
        title = { Text("ループ区間を指定") },
        text = {
            Column {
                OutlinedTextField(start, { start = it }, label = { Text("ループの始まり（例 1:02.500）") }, singleLine = true)
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(end, { end = it }, label = { Text("ループの終わり") }, singleLine = true)
                if (busy) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                val s = parseSeconds(start)
                val e = parseSeconds(end)
                if (s == null || e == null || e - s < 1.0 || s < 0) {
                    a.toast("時刻を確認してください（終わりは始まりより1秒以上あと）")
                    return@TextButton
                }
                busy = true
                scope.launch {
                    // サンプリングレートを知るために、先に曲を展開しておく
                    val r = withContext(Dispatchers.Default) { runCatching { LoopPlay.ensurePcm(song.id) } }
                    busy = false
                    r.onSuccess { pcm ->
                        val sf = Math.round(s * pcm.sampleRate)
                        val ef = Math.round(e * pcm.sampleRate).coerceAtMost(pcm.frames)
                        if (ef - sf < pcm.sampleRate) a.toast("区間が短すぎます") else onDone(LoopPoint(sf, ef, pcm.sampleRate))
                    }.onFailure { a.toast("曲を読み込めませんでした: ${it.message}") }
                }
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = { onDone(null) }, enabled = !busy) { Text("キャンセル") } },
    )
}
