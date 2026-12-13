package com.rin.audioeditor.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.Song

/**
 * 曲を選んで追加する画面（キューの「＋」から開く）。
 * 検索で絞り込み、タップで選ぶ。選んだ順に追加する。already に入っている曲には「追加済み」と出す。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SongPickerDialog(title: String, already: Set<Long>, onAdd: (List<Song>) -> Unit, onDismiss: () -> Unit) {
    val d by Library.data.collectAsState()
    var q by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val picked = remember { mutableStateListOf<Long>() }
    val key = q.trim().lowercase()
    val songs = remember(key, d) {
        val all = d.songs.sortedBy { it.title.lowercase() }
        if (key.isEmpty()) all else all.filter {
            it.title.lowercase().contains(key) || it.artist.lowercase().contains(key) ||
                it.album.lowercase().contains(key) || it.displayName.lowercase().contains(key)
        }
    }
    val state = rememberLazyListState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(searching) { if (searching) runCatching { focus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().imePadding(), color = Color(0xFF151515)) {
            BackHandler(enabled = searching) { searching = false; q = "" }
            Scaffold(
                topBar = {
                    TopAppBar(
                        navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "閉じる") } },
                        title = {
                            if (searching) TextField(
                                value = q, onValueChange = { q = it },
                                placeholder = { Text("曲名・アーティスト・アルバム") },
                                singleLine = true,
                                trailingIcon = { if (q.isNotEmpty()) IconButton(onClick = { q = "" }) { Icon(Icons.Filled.Clear, "消す") } },
                                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            ) else Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        actions = {
                            if (!searching) IconButton(onClick = { searching = true }) { Icon(Icons.Filled.Search, "検索") }
                        },
                    )
                },
                bottomBar = {
                    Column {
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (picked.isEmpty()) "曲をタップして選んでください" else "${picked.size}曲を選択中", color = SubText, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            if (picked.isNotEmpty()) TextButton(onClick = { picked.clear() }) { Text("選択を解除") }
                            Button(
                                onClick = { onAdd(picked.mapNotNull { Library.song(it) }); onDismiss() },
                                enabled = picked.isNotEmpty(),
                            ) { Text("追加") }
                        }
                    }
                },
            ) { pad ->
                Box(Modifier.padding(pad).fillMaxSize()) {
                    if (songs.isEmpty()) {
                        Text(if (key.isEmpty()) "曲がありません" else "見つかりません", color = SubText, modifier = Modifier.align(Alignment.Center))
                    } else {
                        LazyColumn(Modifier.fillMaxSize().padding(end = if (songs.size >= 40) ScrollerWidth else 0.dp), state = state) {
                            items(songs, key = { it.id }) { s ->
                                val on = s.id in picked
                                SongRow(
                                    s, highlighted = false,
                                    onClick = { if (on) picked.remove(s.id) else picked.add(s.id) },
                                    leading = {
                                        Checkbox(checked = on, onCheckedChange = null)
                                        AlbumArt(s, 40.dp, Modifier.padding(start = 8.dp))
                                    },
                                ) {
                                    if (s.id in already) Text("追加済み", fontSize = 11.sp, color = SubText, modifier = Modifier.padding(end = 16.dp))
                                }
                            }
                        }
                        ListFastScroller(state, songs.size) { initial(songs[it].title) }
                    }
                }
            }
        }
    }
}
