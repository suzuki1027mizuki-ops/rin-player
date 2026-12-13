package com.rin.audioeditor.player

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Executors

data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    /** 端末内のフォルダ（例: "Music/Rin/"）。 */
    val folder: String,
    val displayName: String,
    val dateAdded: Long,
    val track: Int,
    val year: Int,
    val size: Long,
    val mime: String,
) {
    val uri: Uri get() = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
    val artUri: Uri get() = ContentUris.withAppendedId(ALBUM_ART, albumId)

    fun toMediaItem(): MediaItem {
        val b = MediaItem.Builder().setMediaId(id.toString())
        val lp = LoopPlay.pointFor(id)
        if (lp != null) b.setUri(LoopPlay.uriFor(id, lp)).setMimeType(MimeTypes.AUDIO_WAV) else b.setUri(uri)
        return b.setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album)
                .setArtworkUri(artUri)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .build()
        ).build()
    }

    companion object {
        val ALBUM_ART: Uri = Uri.parse("content://media/external/audio/albumart")
        const val UNKNOWN = "<不明>"
    }
}

data class Album(val id: Long, val name: String, val artist: String, val songs: List<Song>)
data class Artist(val name: String, val songs: List<Song>) {
    val albumCount: Int get() = songs.map { it.albumId }.distinct().size
}
data class Folder(val path: String, val songs: List<Song>) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
}

/** 端末内の音楽（MediaStore）の一覧。変更を監視して自動で読み直す。 */
object Library {
    data class Data(
        val songs: List<Song> = emptyList(),
        val albums: List<Album> = emptyList(),
        val artists: List<Artist> = emptyList(),
        val folders: List<Folder> = emptyList(),
        val loaded: Boolean = false,
        /** 隠した曲（フォルダごと隠したものも含む） */
        val hidden: List<Song> = emptyList(),
    )

    private lateinit var app: Context
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val _data = MutableStateFlow(Data())
    val data: StateFlow<Data> = _data
    /** 隠した曲も含むすべての曲（キューやプレイリストからは隠した曲も引ける） */
    @Volatile private var byId: Map<Long, Song> = emptyMap()
    @Volatile private var all: List<Song> = emptyList()
    private var observerRegistered = false
    private val reloadTask = Runnable { refresh() }

    fun init(ctx: Context) {
        app = ctx.applicationContext
        Hidden.init(app)
    }

    /** 隠す設定が変わったとき、読み直さずに一覧だけ作り直す。 */
    fun rebuild() {
        exec.execute { runCatching { if (_data.value.loaded) build(all) } }
    }

    fun song(id: Long): Song? = byId[id]

    fun hasPermission(): Boolean =
        app.checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 別スレッドで読み直す。 */
    fun refresh() {
        exec.execute { runCatching { loadNow() } }
    }

    /** まだ読んでいなければ、この場で読む（バックグラウンドスレッドから呼ぶ）。 */
    fun ensureLoaded() {
        if (!_data.value.loaded) loadNow()
    }

    @Synchronized
    private fun loadNow() {
        if (!hasPermission()) return
        registerObserver()
        val songs = query()
        byId = songs.associateBy { it.id }
        all = songs
        build(songs)
    }

    @Synchronized
    private fun build(everything: List<Song>) {
        val (hidden, songs) = everything.partition { Hidden.isHidden(it) }
        val coll = Collator.getInstance(Locale.JAPANESE)
        val sorted = songs.sortedWith { a, b -> coll.compare(a.title, b.title) }
        val albums = songs.groupBy { it.albumId }.map { (id, s) ->
            val list = s.sortedWith(compareBy<Song> { it.track }.thenBy { it.displayName })
            Album(id, s.first().album, s.groupingBy { it.artist }.eachCount().maxBy { it.value }.key, list)
        }.sortedWith { a, b -> coll.compare(a.name, b.name) }
        val artists = songs.groupBy { it.artist }.map { (name, s) ->
            Artist(name, s.sortedWith(compareBy<Song> { it.album }.thenBy { it.track }.thenBy { it.displayName }))
        }.sortedWith { a, b -> coll.compare(a.name, b.name) }
        val folders = songs.groupBy { it.folder }.map { (path, s) ->
            Folder(path, s.sortedWith { a, b -> coll.compare(a.displayName, b.displayName) })
        }.sortedWith { a, b -> coll.compare(a.path, b.path) }
        _data.value = Data(sorted, albums, artists, folders, loaded = true, hidden = hidden.sortedWith { a, b -> coll.compare(a.title, b.title) })
    }

    private fun registerObserver() {
        if (observerRegistered) return
        observerRegistered = true
        main.post {
            app.contentResolver.registerContentObserver(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true,
                object : ContentObserver(main) {
                    override fun onChange(selfChange: Boolean) {
                        // 連続して届くので、落ち着いてから読み直す
                        main.removeCallbacks(reloadTask)
                        main.postDelayed(reloadTask, 1500)
                    }
                },
            )
        }
    }

    private fun query(): List<Song> {
        val cols = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
        )
        // 着信音・通知音・アラーム音は除く（録音した BGM も聞けるように、それ以外はすべて含める）
        val sel = "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND ${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND " +
            "${MediaStore.Audio.Media.IS_ALARM} = 0 AND ${MediaStore.Audio.Media.DURATION} >= 3000"
        val out = ArrayList<Song>()
        app.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols, sel, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(7) ?: ""
                val artist = c.getString(2)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: Song.UNKNOWN
                out += Song(
                    id = c.getLong(0),
                    // タグの文字コードが壊れて「???」になっている曲はファイル名で表示する
                    title = c.getString(1)?.takeIf { it.isNotBlank() && !it.contains("???") } ?: name.substringBeforeLast('.'),
                    artist = artist,
                    album = c.getString(3)?.takeIf { it.isNotBlank() } ?: Song.UNKNOWN,
                    albumId = c.getLong(4),
                    durationMs = c.getLong(5),
                    folder = c.getString(6) ?: "",
                    displayName = name,
                    dateAdded = c.getLong(8),
                    track = c.getInt(9) % 1000,
                    year = c.getInt(10),
                    size = c.getLong(11),
                    mime = c.getString(12) ?: "",
                )
            }
        }
        return out
    }
}

/** ライブラリに出さない曲とフォルダ（フォルダは下のフォルダも含む）。 */
object Hidden {
    private lateinit var sp: android.content.SharedPreferences
    @Volatile var songs: Set<Long> = emptySet(); private set
    @Volatile var folders: Set<String> = emptySet(); private set

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("hidden", Context.MODE_PRIVATE)
        songs = sp.getStringSet("songs", emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()
        folders = sp.getStringSet("folders", emptySet())!!.toSet()
    }

    fun isHidden(s: Song): Boolean = s.id in songs || folders.any { s.folder.startsWith(it) }

    fun hideSongs(ids: Collection<Long>) { songs = songs + ids; save() }
    fun showSong(id: Long) { songs = songs - id; save() }
    fun hideFolder(path: String) { folders = folders + path; save() }
    fun showFolder(path: String) { folders = folders - path; save() }
    fun showAll() { songs = emptySet(); folders = emptySet(); save() }

    private fun save() {
        sp.edit().putStringSet("songs", songs.map { it.toString() }.toSet()).putStringSet("folders", folders).apply()
        Library.rebuild()
    }
}
