package com.rin.audioeditor.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** 再生回数と最後に聞いた日時。 */
object Stats {
    data class Entry(val count: Int, val last: Long)

    private lateinit var file: File
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow<Map<Long, Entry>>(emptyMap())
    val state: StateFlow<Map<Long, Entry>> = _state
    private val saveTask = Runnable { saveNow() }

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "player/stats.json")
        runCatching {
            if (!file.exists()) return
            val arr = JSONObject(file.readText()).getJSONArray("s")
            _state.value = (0 until arr.length()).associate { i ->
                val a = arr.getJSONArray(i)
                a.getLong(0) to Entry(a.getInt(1), a.getLong(2))
            }
        }
    }

    /** 1回聞いたことにする（曲の半分か30秒以上聞いたとき）。 */
    fun played(id: Long) {
        _state.update { m -> m + (id to Entry((m[id]?.count ?: 0) + 1, System.currentTimeMillis())) }
        // 続けて書かないよう、少しまとめてから保存する
        main.removeCallbacks(saveTask)
        main.postDelayed(saveTask, 10_000)
    }

    fun flush() {
        main.removeCallbacks(saveTask)
        saveNow()
    }

    fun clear() {
        _state.value = emptyMap()
        saveNow()
    }

    private fun saveNow() {
        val snap = _state.value
        io.execute {
            val arr = JSONArray()
            snap.forEach { (id, e) -> arr.put(JSONArray().put(id).put(e.count).put(e.last)) }
            atomicWrite(file, JSONObject().put("s", arr).toString())
        }
    }

    fun recentlyPlayed(limit: Int = 200): List<Long> =
        _state.value.entries.sortedByDescending { it.value.last }.take(limit).map { it.key }

    fun mostPlayed(limit: Int = 200): List<Long> =
        _state.value.entries.sortedWith(compareByDescending<Map.Entry<Long, Entry>> { it.value.count }.thenByDescending { it.value.last })
            .take(limit).map { it.key }
}
