package com.rin.audioeditor.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.data.Jobs
import com.rin.audioeditor.data.ProjectStore
import com.rin.audioeditor.data.Settings
import com.rin.audioeditor.edit.Markers
import com.rin.audioeditor.edit.Project
import com.rin.audioeditor.edit.SourceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    store: ProjectStore,
    settings: Settings,
    onOpen: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var refresh by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<Pair<Project, SourceInfo?>>>(emptyList()) }
    var importing by remember { mutableStateOf<String?>(null) }
    var importProgress by remember { mutableStateOf(0f) }
    var cancelImport by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<Project?>(null) }
    var duplicateTarget by remember { mutableStateOf<Project?>(null) }
    var deleteTarget by remember { mutableStateOf<Project?>(null) }

    LaunchedEffect(refresh) {
        items = withContext(Dispatchers.IO) {
            store.listProjects().map { it to runCatching { store.loadSource(it.sourceId) }.getOrNull() }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = "読み込み準備中"
        importProgress = 0f
        cancelImport = false
        scope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching {
                    Jobs.importMedia(
                        ctx.applicationContext, store, settings, uri,
                        progress = { stage, p -> scope.launch { importing = stage; importProgress = p } },
                        cancelled = { cancelImport },
                    )
                }
            }
            importing = null
            r.onSuccess { onOpen(it.id) }
                .onFailure { if (it !is InterruptedException) snackbar.showSnackbar("読み込めませんでした: ${it.message}") }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ループ編集") },
                actions = { IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "設定") } },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { picker.launch(arrayOf("audio/*", "video/mp4", "video/quicktime")) },
                icon = { Icon(Icons.Filled.Add, null) },
                text = { Text("読み込む") },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        if (items.isEmpty()) {
            Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "右下の「読み込む」から\n音声（mp3 / m4a / wav / flac）や\n動画（mp4 / mov）を選んでください",
                    textAlign = TextAlign.Center,
                    color = Color.Gray,
                )
            }
        }
        LazyColumn(
            Modifier.padding(pad).fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
        ) {
            items(items, key = { it.first.id }) { (p, s) ->
                ProjectRow(
                    p, s,
                    onClick = { onOpen(p.id) },
                    onRename = { renameTarget = p },
                    onDuplicate = { duplicateTarget = p },
                    onDelete = { deleteTarget = p },
                )
            }
        }
    }

    importing?.let { stage -> ProgressDialog(stage, importProgress, onCancel = { cancelImport = true }) }

    renameTarget?.let { p ->
        TextInputDialog(
            title = "名前を変更", initial = p.name, label = "プロジェクト名",
            onConfirm = { name ->
                renameTarget = null
                scope.launch { withContext(Dispatchers.IO) { store.renameProject(p.id, name.trim()) }; refresh++ }
            },
            onDismiss = { renameTarget = null },
        )
    }
    duplicateTarget?.let { p ->
        TextInputDialog(
            title = "複製", initial = "${p.name} のコピー", label = "新しいプロジェクト名", confirmText = "複製",
            onConfirm = { name ->
                duplicateTarget = null
                scope.launch { withContext(Dispatchers.IO) { store.duplicateProject(p.id, name.trim()) }; refresh++ }
            },
            onDismiss = { duplicateTarget = null },
        )
    }
    deleteTarget?.let { p ->
        ConfirmDialog(
            title = "削除",
            text = "「${p.name}」を削除します。元に戻せません。（元の音声・動画ファイルは消えません）",
            confirmText = "削除",
            onConfirm = {
                deleteTarget = null
                scope.launch { withContext(Dispatchers.IO) { store.deleteProject(p.id) }; refresh++ }
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun ProjectRow(
    p: Project,
    s: SourceInfo?,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val date = remember(p.updated) { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN).format(Date(p.updated)) }
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick)) {
        Row(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (s?.isVideo == true) Icons.Filled.Movie else Icons.Filled.MusicNote, null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(p.name, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val len = p.clips.maxOfOrNull { it.tlEnd } ?: 0L
                val dur = if (s != null) Markers.fmt(len.toDouble(), s.sampleRate) else "?"
                Text(
                    "$dur ・ ${s?.displayName ?: "元データなし"} ・ $date",
                    fontSize = 12.sp, color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("名前を変更") }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text("複製") }, onClick = { menu = false; onDuplicate() })
                    DropdownMenuItem(text = { Text("削除") }, onClick = { menu = false; onDelete() })
                }
            }
        }
    }
}
