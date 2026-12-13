package com.rin.audioeditor.ui.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.player.Hidden
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.Loudness
import com.rin.audioeditor.player.LoopPlay
import com.rin.audioeditor.player.PlaybackOptions
import com.rin.audioeditor.player.Queues
import com.rin.audioeditor.player.Stats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/** プレーヤーの設定（キューの分け方・音量をそろえる・クロスフェード・キャッシュ・再生の記録）。 */
@Composable
fun PlayerSettingsDialog(onDismiss: () -> Unit) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    val normalize by PlaybackOptions.normalize.collectAsState()
    val d by Library.data.collectAsState()
    val xf by PlaybackOptions.crossfadeSec.collectAsState()
    val separate by PlaybackOptions.separateQueues.collectAsState()
    var xfDraft by remember(xf) { mutableFloatStateOf(xf.toFloat()) }
    var cache by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(Unit) { cache = withContext(Dispatchers.IO) { LoopPlay.cacheBytes() } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("プレーヤーの設定") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("一覧ごとにキューを分ける")
                        Text(
                            if (separate) "フォルダやアルバムから曲を再生すると、その一覧用のキューで再生します。今のキューは残ります（キューは最大${Queues.MAX}個。いっぱいのときは一覧用のキューの古いものから使い回します）。"
                            else "一覧から曲を再生すると、再生中のキューをその一覧で置き換えます。",
                            fontSize = 12.sp, color = SubText,
                        )
                    }
                    Switch(separate, onCheckedChange = { PlaybackOptions.setSeparateQueues(it) })
                }
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("音量をそろえる")
                        Text("曲ごとの音の大きさの差を小さくします。初めての曲は聞きながら合わせ、2回目からは最初から合います。", fontSize = 12.sp, color = SubText)
                    }
                    Switch(normalize, onCheckedChange = { PlaybackOptions.setNormalize(it) })
                }
                Spacer(Modifier.height(16.dp))
                Text("クロスフェード：" + if (xfDraft.roundToInt() == 0) "使わない" else "${xfDraft.roundToInt()}秒")
                Slider(
                    value = xfDraft,
                    onValueChange = { xfDraft = it },
                    onValueChangeFinished = { PlaybackOptions.setCrossfade(xfDraft.roundToInt()) },
                    valueRange = 0f..12f,
                    steps = 11,
                )
                Text("曲の終わりと次の曲の始まりを重ねてつなぎます（1曲リピートと無限ループの曲では使いません）。", fontSize = 12.sp, color = SubText)
                Text("イコライザー・音量そろえ・クロスフェードをすべて切ると、電池の減りが少ない再生方法になります。", fontSize = 12.sp, color = SubText, modifier = Modifier.padding(top = 8.dp))

                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("無限ループ再生のキャッシュ")
                Text(
                    if (cache < 0) "計算中…" else String.format(Locale.US, "%.1f MB（400 MBを超えると古いものから消えます）", cache / 1048576.0),
                    fontSize = 12.sp, color = SubText,
                )
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { LoopPlay.clearCache() }
                        cache = 0
                        a.toast("キャッシュを消しました")
                    }
                }) { Text("キャッシュを消す") }

                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("隠した曲・フォルダ")
                        Text("${d.hidden.size}曲", fontSize = 12.sp, color = SubText)
                    }
                    TextButton(onClick = { a.showHidden = true }) { Text("見る") }
                }

                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("再生の記録", Modifier.weight(1f))
                    TextButton(onClick = { Stats.clear(); a.toast("再生の記録を消しました") }) { Text("消す") }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("測った音量", Modifier.weight(1f))
                    TextButton(onClick = { Loudness.clear(); a.toast("測った音量を消しました") }) { Text("消す") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

/** 隠した曲・フォルダの一覧。「戻す」でライブラリに出す。 */
@Composable
fun HiddenDialog(onDismiss: () -> Unit) {
    val d by Library.data.collectAsState()
    // 設定を変えると一覧が作り直されるので、それに合わせて読み直す
    val folders = remember(d) { Hidden.folders.sorted() }
    val songs = remember(d) { d.hidden.filter { it.id in Hidden.songs && Hidden.folders.none { f -> it.folder.startsWith(f) } } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("隠した曲・フォルダ") },
        text = {
            if (folders.isEmpty() && songs.isEmpty()) Text("隠している曲はありません。曲の「⋮」→「ライブラリから隠す」、フォルダを開いて「⋮」→「このフォルダを隠す」で隠せます。", color = SubText)
            else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                if (folders.isNotEmpty()) item { Text("フォルダ", fontSize = 12.sp, color = SubText, modifier = Modifier.padding(vertical = 4.dp)) }
                items(folders, key = { "f:$it" }) { f ->
                    val n = d.hidden.count { it.folder.startsWith(f) }
                    HiddenRow(f.trimEnd('/').substringAfterLast('/').ifEmpty { f }, "$f・${n}曲") { Hidden.showFolder(f) }
                }
                if (songs.isNotEmpty()) item { Text("曲", fontSize = 12.sp, color = SubText, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)) }
                items(songs, key = { "s:${it.id}" }) { s ->
                    HiddenRow(s.title, "${s.artist}・${s.folder}") { Hidden.showSong(s.id) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
        dismissButton = {
            if (folders.isNotEmpty() || songs.isNotEmpty()) TextButton(onClick = { Hidden.showAll() }) { Text("すべて戻す") }
        },
    )
}

@Composable
private fun HiddenRow(title: String, sub: String, onShow: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(sub, fontSize = 12.sp, color = SubText, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        TextButton(onClick = onShow) { Text("戻す") }
    }
}
