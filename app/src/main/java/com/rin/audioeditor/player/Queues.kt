package com.rin.audioeditor.player

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** 再生キュー。items は MediaStore の曲 ID。 */
data class PlayQueue(
    val id: Long,
    val items: List<Long> = emptyList(),
    val index: Int = 0,
    val positionMs: Long = 0L,
    /** 一覧から再生して自動で作ったキューの元（"folder:/Music/" など）。自分で作ったキューは null。 */
    val source: String? = null,
)

data class QueueState(val queues: List<PlayQueue>, val activeId: Long) {
    val active: PlayQueue get() = queues.firstOrNull { it.id == activeId } ?: queues.first()
    fun byId(id: Long) = queues.firstOrNull { it.id == id }
    /** 画面に出す番号（1 始まり）。 */
    fun number(id: Long) = queues.indexOfFirst { it.id == id } + 1
}

/**
 * 複数の再生キュー（Musicolet のように最大 20 個）。
 * 再生中のキューの中身はプレーヤー（PlaybackService）が書き込む。画面側は再生していないキューだけ直接書き換える。
 */
object Queues {
    const val MAX = 20

    private lateinit var file: File
    private val io = Executors.newSingleThreadExecutor()
    private val _state = MutableStateFlow(QueueState(listOf(PlayQueue(1)), 1))
    val state: StateFlow<QueueState> = _state

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "player/queues.json")
        runCatching { load() }
    }

    val current: QueueState get() = _state.value

    fun update(f: (QueueState) -> QueueState) {
        _state.update(f)
        save()
    }

    fun setQueue(q: PlayQueue) = update { s ->
        s.copy(queues = s.queues.map { if (it.id == q.id) q else it })
    }

    fun edit(id: Long, f: (PlayQueue) -> PlayQueue) = update { s ->
        s.copy(queues = s.queues.map { if (it.id == id) f(it) else it })
    }

    /** 空のキューを末尾に作って ID を返す（上限なら null）。 */
    fun create(items: List<Long> = emptyList(), index: Int = 0, source: String? = null): Long? {
        var newId: Long? = null
        update { s ->
            if (s.queues.size >= MAX) return@update s
            val id = (s.queues.maxOfOrNull { it.id } ?: 0) + 1
            newId = id
            s.copy(queues = s.queues + PlayQueue(id, items, index, source = source))
        }
        return newId
    }

    /** 再生中でないキューを消す。 */
    fun remove(id: Long) = update { s ->
        if (s.queues.size <= 1 || id == s.activeId) s else s.copy(queues = s.queues.filter { it.id != id })
    }

    private fun load() {
        if (!file.exists()) return
        val o = JSONObject(file.readText())
        val arr = o.getJSONArray("queues")
        val list = (0 until arr.length()).map { i ->
            val q = arr.getJSONObject(i)
            val items = q.getJSONArray("items")
            PlayQueue(
                id = q.getLong("id"),
                items = (0 until items.length()).map { items.getLong(it) },
                index = q.optInt("index", 0),
                positionMs = q.optLong("pos", 0L),
                source = q.optString("src").ifEmpty { null },
            )
        }
        if (list.isNotEmpty()) {
            val active = o.optLong("active", list.first().id)
            _state.value = QueueState(list, if (list.any { it.id == active }) active else list.first().id)
        }
    }

    private fun save() {
        val s = _state.value
        io.execute {
            val o = JSONObject().put("active", s.activeId)
            val arr = JSONArray()
            for (q in s.queues) {
                arr.put(
                    JSONObject().put("id", q.id).put("index", q.index).put("pos", q.positionMs)
                        .put("items", JSONArray(q.items))
                        .apply { q.source?.let { put("src", it) } }
                )
            }
            o.put("queues", arr)
            atomicWrite(file, o.toString())
        }
    }
}

data class Playlist(val id: Long, val name: String, val items: List<Long>)

/** 自分で作るプレイリスト。ID 0 は「お気に入り」。 */
object Playlists {
    const val FAVORITES = 0L

    private lateinit var file: File
    private val io = Executors.newSingleThreadExecutor()
    private val _state = MutableStateFlow(listOf(Playlist(FAVORITES, "お気に入り", emptyList())))
    val state: StateFlow<List<Playlist>> = _state

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "player/playlists.json")
        runCatching { load() }
    }

    fun byId(id: Long) = _state.value.firstOrNull { it.id == id }

    fun isFavorite(songId: Long) = byId(FAVORITES)?.items?.contains(songId) == true

    fun toggleFavorite(songId: Long) {
        if (isFavorite(songId)) edit(FAVORITES) { it.copy(items = it.items - songId) }
        else add(FAVORITES, listOf(songId))
    }

    fun create(name: String, items: List<Long> = emptyList()): Long {
        var id = 0L
        update { list ->
            id = (list.maxOfOrNull { it.id } ?: 0) + 1
            list + Playlist(id, name, items.distinct())
        }
        return id
    }

    fun rename(id: Long, name: String) = edit(id) { it.copy(name = name) }

    fun delete(id: Long) {
        if (id == FAVORITES) return
        update { list -> list.filter { it.id != id } }
    }

    fun add(id: Long, songs: List<Long>) = edit(id) { p ->
        // 同じ曲を二重に入れない
        p.copy(items = p.items + songs.distinct().filter { it !in p.items })
    }

    fun removeAt(id: Long, index: Int) = edit(id) { p ->
        p.copy(items = p.items.filterIndexed { i, _ -> i != index })
    }

    fun move(id: Long, from: Int, to: Int) = edit(id) { p ->
        val l = p.items.toMutableList()
        if (from !in l.indices || to !in l.indices) return@edit p
        l.add(to, l.removeAt(from))
        p.copy(items = l)
    }

    private fun edit(id: Long, f: (Playlist) -> Playlist) = update { list -> list.map { if (it.id == id) f(it) else it } }

    private fun update(f: (List<Playlist>) -> List<Playlist>) {
        _state.update(f)
        val s = _state.value
        io.execute {
            val arr = JSONArray()
            for (p in s) arr.put(JSONObject().put("id", p.id).put("name", p.name).put("items", JSONArray(p.items)))
            atomicWrite(file, JSONObject().put("playlists", arr).toString())
        }
    }

    private fun load() {
        if (!file.exists()) return
        val arr = JSONObject(file.readText()).getJSONArray("playlists")
        val list = (0 until arr.length()).map { i ->
            val p = arr.getJSONObject(i)
            val items = p.getJSONArray("items")
            Playlist(p.getLong("id"), p.getString("name"), (0 until items.length()).map { items.getLong(it) })
        }
        _state.value = if (list.none { it.id == FAVORITES }) listOf(Playlist(FAVORITES, "お気に入り", emptyList())) + list else list
    }
}

internal fun atomicWrite(f: File, text: String) {
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, f.name + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(f)) {
        f.delete(); tmp.renameTo(f)
    }
}
