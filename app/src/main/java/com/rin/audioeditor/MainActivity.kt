package com.rin.audioeditor

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rin.audioeditor.data.Jobs
import com.rin.audioeditor.data.ProjectStore
import com.rin.audioeditor.data.Settings
import com.rin.audioeditor.edit.Project
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Song
import com.rin.audioeditor.ui.DownloadScreen
import com.rin.audioeditor.ui.EditorScreen
import com.rin.audioeditor.ui.HomeScreen
import com.rin.audioeditor.ui.ProgressDialog
import com.rin.audioeditor.ui.RinTheme
import com.rin.audioeditor.ui.SettingsScreen
import com.rin.audioeditor.ui.findUrl
import com.rin.audioeditor.ui.player.AppActions
import com.rin.audioeditor.ui.player.AppDialogs
import com.rin.audioeditor.ui.player.LibPage
import com.rin.audioeditor.ui.player.LibraryScreen
import com.rin.audioeditor.ui.player.LocalActions
import com.rin.audioeditor.ui.player.MiniPlayer
import com.rin.audioeditor.ui.player.NowPlayingScreen
import com.rin.audioeditor.ui.player.QueueScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val actions = AppActions()
    private var sharedUrl by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ProjectStore(applicationContext)
        val settings = Settings(applicationContext)
        PlayerConn.connect(this)
        Library.refresh()
        // 画面の回転などで作り直したときや、履歴から開いたときは、共有された URL などを二度扱わない
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) handleIntent(intent)
        setContent {
            RinTheme {
                CompositionLocalProvider(LocalActions provides actions) {
                    App(store, settings, sharedUrl) { sharedUrl = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (intent.action == Intent.ACTION_SEND) {
            findUrl(intent.getStringExtra(Intent.EXTRA_TEXT))?.let {
                sharedUrl = it
                actions.openPlayer = false
                actions.tab = TAB_DOWNLOAD
            }
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) actions.openPlayer = true
        if (intent.getBooleanExtra(EXTRA_OPEN_DOWNLOADS, false)) {
            actions.openPlayer = false
            actions.tab = TAB_DOWNLOAD
        }
    }

    override fun onDestroy() {
        if (isFinishing) PlayerConn.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "open_player"
        const val EXTRA_OPEN_DOWNLOADS = "open_downloads"
        const val TAB_LIBRARY = 0
        const val TAB_QUEUE = 1
        const val TAB_EDIT = 2
        const val TAB_DOWNLOAD = 3
    }
}

@Composable
private fun App(store: ProjectStore, settings: Settings, sharedUrl: String?, onSharedUrlUsed: () -> Unit) {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var projectId by rememberSaveable { mutableStateOf<String?>(null) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var settingsVersion by remember { mutableIntStateOf(0) }
    val libStack = remember { mutableStateListOf<LibPage>() }
    val tabStates = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { Library.refresh() }
    // 曲の書き換え・ゴミ箱への移動のときに出るシステムの確認画面
    val senderCb = remember { arrayOfNulls<(Boolean) -> Unit>(1) }
    val senderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        senderCb[0]?.invoke(r.resultCode == android.app.Activity.RESULT_OK)
        senderCb[0] = null
    }
    DisposableEffect(Unit) {
        a.launchSender = { sender, cb ->
            senderCb[0]?.invoke(false)
            senderCb[0] = cb
            runCatching { senderLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build()) }
                .onFailure { senderCb[0] = null; cb(false) }
        }
        onDispose { a.launchSender = null }
    }
    val requestPerms = { permLauncher.launch(arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS)) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { store.cleanupOrphans() } }
        if (!Library.hasPermission()) requestPerms()
    }
    // 設定アプリで許可してから戻ってきたとき
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && Library.hasPermission() && !Library.data.value.loaded) Library.refresh()
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // message を null に戻すとこの LaunchedEffect は作り直される（中で launch すると一緒に止まって一瞬で消える）ので、
    // 表示は画面の寿命のスコープで行う
    LaunchedEffect(a.message) {
        val m = a.message ?: return@LaunchedEffect
        val act = a.messageAction
        a.message = null
        a.messageAction = null
        snackbar.currentSnackbarData?.dismiss()
        scope.launch {
            val r = snackbar.showSnackbar(m, actionLabel = act?.first, duration = if (act != null) SnackbarDuration.Long else SnackbarDuration.Short)
            if (r == SnackbarResult.ActionPerformed) act?.second?.invoke()
        }
    }
    // 編集画面では編集側で音を鳴らすので、音楽は止める
    LaunchedEffect(projectId) { if (projectId != null) PlayerConn.pause() }

    // ---- ライブラリの曲をループ編集で開く ----
    var importStage by remember { mutableStateOf<String?>(null) }
    var importProgress by remember { mutableFloatStateOf(0f) }
    var cancelImport by remember { mutableStateOf(false) }
    var existing by remember { mutableStateOf<Pair<Song, Project>?>(null) }

    fun doImport(song: Song) {
        importStage = "読み込み準備中"
        importProgress = 0f
        cancelImport = false
        scope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching {
                    Jobs.importMedia(
                        ctx.applicationContext, store, settings, song.uri,
                        progress = { st, p -> scope.launch { importStage = st; importProgress = p } },
                        cancelled = { cancelImport },
                    )
                }
            }
            importStage = null
            r.onSuccess { projectId = it.id }
                .onFailure { if (it !is InterruptedException) a.toast("読み込めませんでした: ${it.message}") }
        }
    }

    LaunchedEffect(a.edit) {
        val song = a.edit ?: return@LaunchedEffect
        a.edit = null
        a.openPlayer = false
        val uri = song.uri.toString()
        val found = withContext(Dispatchers.IO) {
            store.listProjects().firstOrNull { runCatching { store.loadSource(it.sourceId)?.uri }.getOrNull() == uri }
        }
        if (found != null) existing = song to found else doImport(song)
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            val id = projectId
            if (id != null) {
                EditorScreen(
                    projectId = id,
                    store = store,
                    settings = settings,
                    settingsVersion = settingsVersion,
                    onBack = { projectId = null },
                    onOpenSettings = { showSettings = true },
                )
            } else {
                BackHandler(enabled = a.tab != MainActivity.TAB_LIBRARY) { a.tab = MainActivity.TAB_LIBRARY }
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbar) },
                    bottomBar = {
                        Column {
                            MiniPlayer { a.openPlayer = true }
                            NavigationBar {
                                NavItem(a, MainActivity.TAB_LIBRARY, "ライブラリ") { Icon(Icons.Filled.LibraryMusic, null) }
                                NavItem(a, MainActivity.TAB_QUEUE, "キュー") { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) }
                                NavItem(a, MainActivity.TAB_EDIT, "ループ編集") { Icon(Icons.Filled.ContentCut, null) }
                                NavItem(a, MainActivity.TAB_DOWNLOAD, "ダウンロード") { Icon(Icons.Filled.Download, null) }
                            }
                        }
                    },
                ) { pad ->
                    val m = Modifier.padding(pad).consumeWindowInsets(pad)
                    // 下のタブを切り替えて戻ってきたとき、前の状態（ライブラリのタブ・スクロール位置など）のまま出す
                    tabStates.SaveableStateProvider(a.tab) {
                    when (a.tab) {
                        MainActivity.TAB_LIBRARY -> LibraryScreen(libStack, m, requestPerms) { showSettings = true }
                        MainActivity.TAB_QUEUE -> QueueScreen(m)
                        MainActivity.TAB_EDIT -> Box(m) {
                            HomeScreen(store, settings, onOpen = { projectId = it }, onOpenSettings = { showSettings = true })
                        }
                        else -> DownloadScreen(m, sharedUrl, onSharedUrlUsed)
                    }
                    }
                }
                AnimatedVisibility(
                    a.openPlayer,
                    enter = slideInVertically { it },
                    exit = slideOutVertically { it },
                ) {
                    NowPlayingScreen(
                        open = a.openPlayer,
                        onClose = { a.openPlayer = false },
                        onOpenQueue = { a.openPlayer = false; a.tab = MainActivity.TAB_QUEUE },
                    )
                }
                BackHandler(enabled = a.openPlayer) { a.openPlayer = false }
            }
            if (showSettings) {
                SettingsScreen(settings, onClose = {
                    showSettings = false
                    settingsVersion++
                })
            }
            AppDialogs(a)
            importStage?.let { ProgressDialog(it, importProgress, onCancel = { cancelImport = true }) }
            existing?.let { (song, p) ->
                AlertDialog(
                    onDismissRequest = { existing = null },
                    title = { Text("ループ編集で開く") },
                    text = { Text("「${song.title}」には前に作った編集プロジェクト「${p.name}」があります。") },
                    confirmButton = { TextButton(onClick = { existing = null; projectId = p.id }) { Text("前のを開く") } },
                    dismissButton = { TextButton(onClick = { existing = null; doImport(song) }) { Text("新しく読み込む") } },
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.NavItem(a: AppActions, tab: Int, label: String, icon: @Composable () -> Unit) {
    NavigationBarItem(
        selected = a.tab == tab,
        onClick = { a.tab = tab; a.openPlayer = false },
        icon = icon,
        label = { Text(label, fontSize = 11.sp, maxLines = 1) },
    )
}
