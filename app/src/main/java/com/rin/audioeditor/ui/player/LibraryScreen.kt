package com.rin.audioeditor.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.player.Hidden
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.PlayerConn
import com.rin.audioeditor.player.Playlists
import com.rin.audioeditor.player.Song
import com.rin.audioeditor.player.Stats
import com.rin.audioeditor.ui.ConfirmDialog
import com.rin.audioeditor.ui.TextInputDialog
import kotlinx.coroutines.launch

sealed interface LibPage {
    data class AlbumPage(val id: Long) : LibPage
    data class ArtistPage(val name: String) : LibPage
    data class FolderPage(val path: String) : LibPage
    data class PlaylistPage(val id: Long) : LibPage
    /** 0: 最近追加した曲, 1: よく聞く曲, 2: 最近聞いた曲 */
    data class SmartPage(val kind: Int) : LibPage
    data object Search : LibPage
}

private val TABS = listOf("曲", "アルバム", "アーティスト", "フォルダ", "プレイリスト")
private val SMART = listOf("最近追加した曲", "よく聞く曲", "最近聞いた曲")

@Composable
fun LibraryScreen(
    stack: SnapshotStateList<LibPage>,
    modifier: Modifier,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    BackHandler(enabled = stack.isNotEmpty()) { stack.removeAt(stack.lastIndex) }
    val page = stack.lastOrNull()
    // 開いた画面の状態（選んでいたタブ・スクロール位置など）を、上に別の画面を開いている間も覚えておく。
    // これが無いと、アルバムを開いて戻ったときに「曲」タブの先頭に戻ってしまう
    val holder = rememberSaveableStateHolder()
    val keys = stack.mapIndexed { i, p -> "$i:$p" }
    val known = remember { mutableSetOf<String>() }
    LaunchedEffect(keys) {
        // 閉じた画面の状態は捨てる（次に開いたときは最初から）
        (known - keys.toSet()).forEach { holder.removeState(it) }
        known.clear()
        known.addAll(keys)
    }
    Box(modifier) {
        holder.SaveableStateProvider(keys.lastOrNull() ?: "root") {
            when (page) {
                null -> LibraryRoot(stack, onRequestPermission, onOpenSettings)
                is LibPage.Search -> SearchPage(stack)
                is LibPage.PlaylistPage -> PlaylistPage(page.id, stack)
                else -> DetailPage(page, stack)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryRoot(stack: SnapshotStateList<LibPage>, onRequestPermission: () -> Unit, onOpenSettings: () -> Unit) {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val prefs = remember { LibraryPrefs(ctx) }
    var tab by rememberSaveable { mutableStateOf(0) }
    val pager = rememberPagerState(initialPage = tab) { TABS.size }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager.currentPage) { tab = pager.currentPage }
    val d by Library.data.collectAsState()
    var menu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var songSort by remember { mutableStateOf(prefs.songSort) }
    var albumSort by remember { mutableStateOf(prefs.albumSort) }
    var artistSort by remember { mutableStateOf(prefs.artistSort) }
    var folderSort by remember { mutableStateOf(prefs.folderSort) }
    val songs = remember(d.songs, songSort) { sortSongs(d.songs, songSort) }
    val albums = remember(d.albums, albumSort) { sortAlbums(d.albums, albumSort) }
    val artists = remember(d.artists, artistSort) { sortArtists(d.artists, artistSort) }
    val folders = remember(d.folders, folderSort) { sortFolders(d.folders, folderSort) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ライブラリ") },
                actions = {
                    IconButton(onClick = { stack.add(LibPage.Search) }) { Icon(Icons.Filled.Search, "検索") }
                    if (pager.currentPage < 4) Box {
                        IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "並べ替え") }
                        DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                            val close = { sortMenu = false }
                            when (pager.currentPage) {
                                0 -> SortOptions(SongSort.entries, songSort, { it.label }, close) { songSort = it; prefs.songSort = it }
                                1 -> SortOptions(AlbumSort.entries, albumSort, { it.label }, close) { albumSort = it; prefs.albumSort = it }
                                2 -> SortOptions(ArtistSort.entries, artistSort, { it.label }, close) { artistSort = it; prefs.artistSort = it }
                                else -> SortOptions(FolderSort.entries, folderSort, { it.label }, close) { folderSort = it; prefs.folderSort = it }
                            }
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            val close = { menu = false }
                            MI("イコライザー", close) { a.showEq = true }
                            MI("プレーヤーの設定", close) { a.showPlayerSettings = true }
                            MI("曲を読み直す", close) { Library.refresh(); a.toast("読み直しています") }
                            MI("ループ編集の設定", close) { onOpenSettings() }
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            PrimaryScrollableTabRow(selectedTabIndex = pager.currentPage, edgePadding = 8.dp) {
                TABS.forEachIndexed { i, t ->
                    Tab(selected = pager.currentPage == i, onClick = { scope.launch { pager.animateScrollToPage(i) } }, text = { Text(t) })
                }
            }
            if (LibraryStatus(onRequestPermission)) return@Column
            HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1) { p ->
                when (p) {
                    0 -> if (songs.isEmpty()) Empty("曲が見つかりません")
                    else SongList(songs, "all", label = { songLabel(it, songSort) }, visible = pager.settledPage == 0)
                    1 -> AlbumGrid(albums, { albumLabel(it, albumSort) }) { stack.add(LibPage.AlbumPage(it)) }
                    2 -> GroupList(artists, { initial(it.name) }) { ar ->
                        GroupRow(Icons.Filled.Person, ar.name, "${ar.songs.size}曲・${ar.albumCount}アルバム") { stack.add(LibPage.ArtistPage(ar.name)) }
                    }
                    3 -> GroupList(folders, { initial(if (folderSort == FolderSort.PATH) it.path else it.name) }) { f ->
                        GroupRow(Icons.Filled.Folder, f.name, "${f.path}・${f.songs.size}曲") { stack.add(LibPage.FolderPage(f.path)) }
                    }
                    else -> PlaylistsTab(stack)
                }
            }
        }
    }
}

@Composable
private fun <E> SortOptions(all: List<E>, cur: E, label: (E) -> String, close: () -> Unit, set: (E) -> Unit) {
    all.forEach { e ->
        DropdownMenuItem(
            text = { Text(label(e)) },
            leadingIcon = { if (e == cur) Icon(Icons.Filled.Check, null) else Spacer(Modifier.size(24.dp)) },
            onClick = { close(); set(e) },
        )
    }
}

@Composable
private fun <T> GroupList(items: List<T>, label: (T) -> String, row: @Composable (T) -> Unit) {
    val state = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().padding(end = if (items.size >= 40) ScrollerWidth else 0.dp), state = state) {
            items(items.size) { row(items[it]) }
        }
        ListFastScroller(state, items.size) { label(items[it]) }
    }
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(text, color = SubText) }
}

@Composable
private fun AlbumGrid(albums: List<com.rin.audioeditor.player.Album>, label: (com.rin.audioeditor.player.Album) -> String, onOpen: (Long) -> Unit) {
    val state = rememberLazyGridState()
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            GridCells.Adaptive(150.dp),
            Modifier.fillMaxSize().padding(end = if (albums.size >= 40) ScrollerWidth else 0.dp),
            state = state,
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(albums, key = { _, al -> al.id }) { _, al ->
                Column(Modifier.clickable { onOpen(al.id) }) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                        AlbumArt(al.songs.first(), 168.dp, Modifier.fillMaxSize())
                    }
                    Text(al.name, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                    Text(al.artist, fontSize = 12.sp, color = SubText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        FastScroller(
            count = albums.size,
            first = { state.firstVisibleItemIndex },
            visible = { state.layoutInfo.visibleItemsInfo.size },
            scrollTo = { state.scrollToItem(it) },
            label = { label(albums[it]) },
        )
    }
}

@Composable
fun GroupRow(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = SubText)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, fontSize = 12.sp, color = SubText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PlaylistsTab(stack: SnapshotStateList<LibPage>) {
    val lists by Playlists.state.collectAsState()
    val stats by Stats.state.collectAsState()
    var create by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize()) {
        item { GroupRow(Icons.Filled.Add, "新しいプレイリスト", "") { create = true } }
        item { SectionTitle("自動") }
        item { GroupRow(Icons.Filled.NewReleases, SMART[0], "追加日の新しい順") { stack.add(LibPage.SmartPage(0)) } }
        item { GroupRow(Icons.Filled.TrendingUp, SMART[1], "再生回数の多い順") { stack.add(LibPage.SmartPage(1)) } }
        item { GroupRow(Icons.Filled.History, SMART[2], "${stats.size}曲の記録") { stack.add(LibPage.SmartPage(2)) } }
        item { SectionTitle("プレイリスト") }
        items(lists, key = { it.id }) { p ->
            GroupRow(
                if (p.id == Playlists.FAVORITES) Icons.Filled.Favorite else Icons.AutoMirrored.Filled.QueueMusic,
                p.name, "${p.items.size}曲",
            ) { stack.add(LibPage.PlaylistPage(p.id)) }
        }
    }
    if (create) TextInputDialog(
        title = "新しいプレイリスト", initial = "", label = "名前", confirmText = "作成",
        onConfirm = { Playlists.create(it.trim()); create = false },
        onDismiss = { create = false },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailPage(page: LibPage, stack: SnapshotStateList<LibPage>) {
    val d by Library.data.collectAsState()
    val stats by Stats.state.collectAsState()
    val back = { stack.removeAt(stack.lastIndex); Unit }
    var confirmClear by remember { mutableStateOf(false) }
    var hideFolder by remember { mutableStateOf(false) }

    val title: String
    val songs: List<Song>
    var header: (@Composable () -> Unit)? = null
    var extraGroup: List<Pair<String, () -> Unit>> = emptyList()
    var subLabel: ((Song) -> String)? = null
    val source = when (page) {
        is LibPage.AlbumPage -> "album:${page.id}"
        is LibPage.ArtistPage -> "artist:${page.name}"
        is LibPage.FolderPage -> "folder:${page.path}"
        is LibPage.SmartPage -> "smart:${page.kind}"
        else -> ""
    }
    when (page) {
        is LibPage.AlbumPage -> {
            val al = d.albums.firstOrNull { it.id == page.id }
            title = al?.name ?: ""
            songs = al?.songs ?: emptyList()
            if (al != null) header = {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArt(al.songs.first(), 112.dp, corner = 8.dp)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(al.name, style = MaterialTheme.typography.titleMedium)
                        Text(al.artist, color = SubText, fontSize = 13.sp)
                        al.songs.firstOrNull { it.year > 0 }?.let { Text("${it.year}", color = SubText, fontSize = 12.sp) }
                    }
                }
            }
        }
        is LibPage.ArtistPage -> {
            title = page.name
            songs = d.artists.firstOrNull { it.name == page.name }?.songs ?: emptyList()
        }
        is LibPage.FolderPage -> {
            title = page.path.trimEnd('/').substringAfterLast('/').ifEmpty { page.path }
            songs = d.folders.firstOrNull { it.path == page.path }?.songs ?: emptyList()
            extraGroup = listOf("このフォルダを隠す" to { hideFolder = true })
        }
        is LibPage.SmartPage -> {
            title = SMART[page.kind]
            songs = remember(d, stats, page.kind) {
                when (page.kind) {
                    0 -> d.songs.sortedByDescending { it.dateAdded }.take(200)
                    1 -> Stats.mostPlayed().mapNotNull { Library.song(it) }.filterNot { Hidden.isHidden(it) }
                    else -> Stats.recentlyPlayed().mapNotNull { Library.song(it) }.filterNot { Hidden.isHidden(it) }
                }
            }
            if (page.kind == 1) subLabel = { "${stats[it.id]?.count ?: 0}回" }
            if (page.kind != 0) extraGroup = listOf("再生の記録を消す" to { confirmClear = true })
        }
        else -> return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
                actions = { GroupMenuButton(songs, source, extraGroup) },
            )
        },
    ) { pad ->
        if (songs.isEmpty() && header == null) Box(Modifier.padding(pad)) { Empty("曲がありません") }
        else SongList(songs, source, Modifier.padding(pad), header = header, label = subLabel ?: { initial(it.title) })
    }
    if (confirmClear) ConfirmDialog(
        title = "再生の記録を消す", text = "再生回数と最近聞いた曲の記録をすべて消します", confirmText = "消す",
        onConfirm = { confirmClear = false; Stats.clear() },
        onDismiss = { confirmClear = false },
    )
    if (hideFolder && page is LibPage.FolderPage) ConfirmDialog(
        title = "フォルダを隠す",
        text = "「${page.path}」とその中のフォルダの曲をライブラリに出さないようにします。ファイルは消えません（ライブラリの「⋮」→ プレーヤーの設定 から戻せます）",
        confirmText = "隠す",
        onConfirm = { hideFolder = false; Hidden.hideFolder(page.path); back() },
        onDismiss = { hideFolder = false },
    )
}

/** プレイリスト。右端の ≡ をドラッグして並べ替える。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistPage(id: Long, stack: SnapshotStateList<LibPage>) {
    val a = LocalActions.current
    val lists by Playlists.state.collectAsState()
    @Suppress("UNUSED_VARIABLE") val d by Library.data.collectAsState()
    val p = lists.firstOrNull { it.id == id }
    val back = { stack.removeAt(stack.lastIndex); Unit }
    var rename by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    val title = p?.name ?: ""
    // 端末から消えた曲は表示しないが、並べ替えの番号はプレイリストの中の位置で扱う
    val entries = p?.items.orEmpty().mapIndexedNotNull { i, sid -> Library.song(sid)?.let { i to it } }
    val songs = entries.map { it.second }
    val current = PlayerConn.currentId
    val sel = rememberSelection()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
                actions = {
                    GroupMenuButton(
                        songs,
                        "playlist:$id",
                        if (id != Playlists.FAVORITES) listOf("名前を変更" to { rename = true }, "プレイリストを削除" to { delete = true }) else emptyList(),
                    )
                },
            )
        },
    ) { pad ->
        if (songs.isEmpty()) Box(Modifier.padding(pad)) { Empty("曲がありません\nライブラリの曲の「⋮」から追加できます") }
        else Box(Modifier.padding(pad).fillMaxSize()) {
            ReorderableList(
                items = entries,
                onMove = { from, to -> Playlists.move(id, entries[from].first, entries[to].first) },
                headerCount = 1,
                header = { item { PlayAllBar(songs, "playlist:$id") } },
                footer = { item { Spacer(Modifier.height(if (sel.active) 80.dp else 0.dp)) } },
                handleWidth = 44.dp,
                handleEnd = 0.dp,
            ) { i, (realIndex, s), _ ->
                val on = sel.active && s.id in sel.ids
                SongRow(
                    s, highlighted = s.id == current && !sel.active,
                    onClick = { if (sel.active) sel.toggle(s.id) else playFrom(a, "playlist:$id", songs, i) },
                    onLongClick = { sel.toggle(s.id) },
                    modifier = selectedBg(on),
                    leading = if (sel.active) ({ SelectLeading(on, s) }) else null,
                ) {
                    if (!sel.active) SongMenuButton(s, listOf("プレイリストから外す" to { Playlists.removeAt(id, realIndex) }))
                    Icon(Icons.Filled.DragHandle, "並べ替え", tint = SubText, modifier = Modifier.padding(end = 12.dp).size(28.dp))
                }
            }
            SelectionBar(
                sel, songs,
                listOf(
                    "プレイリストから外す" to { picked ->
                        val ids = picked.map { it.id }.toSet()
                        entries.filter { it.second.id in ids }.map { it.first }.sortedDescending().forEach { Playlists.removeAt(id, it) }
                    },
                ),
            )
        }
    }
    if (rename) TextInputDialog(
        title = "名前を変更", initial = title, label = "名前",
        onConfirm = { Playlists.rename(id, it.trim()); rename = false },
        onDismiss = { rename = false },
    )
    if (delete) ConfirmDialog(
        title = "プレイリストを削除", text = "「$title」を削除します（曲のファイルは消えません）", confirmText = "削除",
        onConfirm = { delete = false; Playlists.delete(id); back() },
        onDismiss = { delete = false },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchPage(stack: SnapshotStateList<LibPage>) {
    val a = LocalActions.current
    val d by Library.data.collectAsState()
    var q by rememberSaveable { mutableStateOf("") }
    val sel = rememberSelection()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val key = q.trim().lowercase()
    val songs = remember(key, d) {
        if (key.isEmpty()) emptyList() else d.songs.filter {
            it.title.lowercase().contains(key) || it.artist.lowercase().contains(key) ||
                it.album.lowercase().contains(key) || it.displayName.lowercase().contains(key)
        }
    }
    val albums = remember(key, d) { if (key.isEmpty()) emptyList() else d.albums.filter { it.name.lowercase().contains(key) }.take(20) }
    val artists = remember(key, d) { if (key.isEmpty()) emptyList() else d.artists.filter { it.name.lowercase().contains(key) }.take(20) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = { stack.removeAt(stack.lastIndex) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
                title = {
                    TextField(
                        value = q, onValueChange = { q = it },
                        placeholder = { Text("曲名・アーティスト・アルバム") },
                        singleLine = true,
                        trailingIcon = { if (q.isNotEmpty()) IconButton(onClick = { q = "" }) { Icon(Icons.Filled.Clear, "消す") } },
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                        ),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                },
            )
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (artists.isNotEmpty()) {
                item { SectionTitle("アーティスト") }
                items(artists, key = { "ar:" + it.name }) { ar ->
                    GroupRow(Icons.Filled.Person, ar.name, "${ar.songs.size}曲") { stack.add(LibPage.ArtistPage(ar.name)) }
                }
            }
            if (albums.isNotEmpty()) {
                item { SectionTitle("アルバム") }
                items(albums, key = { "al:" + it.id }) { al ->
                    Row(
                        Modifier.fillMaxWidth().clickable { stack.add(LibPage.AlbumPage(al.id)) }.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AlbumArt(al.songs.first(), 44.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(al.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(al.artist, fontSize = 12.sp, color = SubText, maxLines = 1)
                        }
                    }
                }
            }
            if (songs.isNotEmpty()) {
                item { SectionTitle("曲（${songs.size}）") }
                item { PlayAllBar(songs, "search") }
                items(songs.size, key = { "s:" + songs[it].id }) { i ->
                    val s = songs[i]
                    val on = sel.active && s.id in sel.ids
                    SongRow(
                        s, highlighted = s.id == PlayerConn.currentId && !sel.active,
                        onClick = { if (sel.active) sel.toggle(s.id) else playFrom(a, "search", songs, i) },
                        onLongClick = { sel.toggle(s.id) },
                        modifier = selectedBg(on),
                        leading = if (sel.active) ({ SelectLeading(on, s) }) else null,
                    ) { if (!sel.active) SongMenuButton(s) }
                }
                if (sel.active) item { Spacer(Modifier.height(80.dp)) }
            }
            if (key.isNotEmpty() && songs.isEmpty() && albums.isEmpty() && artists.isEmpty()) {
                item { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Text("見つかりません", color = SubText) } }
            }
        }
        SelectionBar(sel, songs)
        }
    }
}

@Composable
fun SectionTitle(t: String) {
    Text(t, color = Accent, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp))
}
