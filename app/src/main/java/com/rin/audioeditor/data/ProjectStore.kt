package com.rin.audioeditor.data

import android.content.Context
import com.rin.audioeditor.edit.Clip
import com.rin.audioeditor.edit.Fade
import com.rin.audioeditor.edit.LoopInfo
import com.rin.audioeditor.edit.Peaks
import com.rin.audioeditor.edit.Project
import com.rin.audioeditor.edit.SourceInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * プロジェクトと元音声の保存先。
 * store/projects/<id>.json … 編集内容
 * store/sources/<id>/ … デコード済み音声・ピーク・ループ解析結果（複製したプロジェクト同士で共有する）
 */
class ProjectStore(ctx: Context) {
    private val app = ctx.applicationContext
    /** プロジェクトごとの、最後に保存した更新時刻（古い内容で上書きしないため）。 */
    private val lastSaved = HashMap<String, Long>()
    private val root = File(ctx.filesDir, "store")
    private val projectsDir = File(root, "projects").apply { mkdirs() }
    private val sourcesDir = File(root, "sources").apply { mkdirs() }

    fun newId(): String = UUID.randomUUID().toString()

    fun sourceDir(id: String) = File(sourcesDir, id)
    fun pcmFile(id: String) = File(sourceDir(id), "audio.pcm")

    // ---- プロジェクト ----

    @Synchronized
    fun listProjects(): List<Project> =
        (projectsDir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { runCatching { parseProject(JSONObject(it.readText())) }.getOrNull() }
            .sortedByDescending { it.updated }

    @Synchronized
    fun loadProject(id: String): Project? =
        File(projectsDir, "$id.json").takeIf { it.exists() }?.let { runCatching { parseProject(JSONObject(it.readText())) }.getOrNull() }

    @Synchronized
    fun saveProject(p: Project) {
        // 保存は別スレッドでも行うので、後から来た古い内容で新しい内容を上書きしない
        if (p.updated < (lastSaved[p.id] ?: Long.MIN_VALUE)) return
        lastSaved[p.id] = p.updated
        atomicWrite(File(projectsDir, "${p.id}.json"), projectJson(p).toString())
    }

    @Synchronized
    fun deleteProject(id: String) {
        val p = loadProject(id)
        File(projectsDir, "$id.json").delete()
        if (p != null && listProjects().none { it.sourceId == p.sourceId }) {
            val uri = runCatching { loadSource(p.sourceId)?.uri }.getOrNull()
            sourceDir(p.sourceId).deleteRecursively()
            // 元ファイルを読む許可は数に上限があるので、ほかに使っていなければ返す
            if (uri != null && sourcesDir.listFiles().orEmpty().none { runCatching { loadSource(it.name)?.uri == uri }.getOrDefault(false) }) {
                runCatching {
                    app.contentResolver.releasePersistableUriPermission(android.net.Uri.parse(uri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }
    }

    @Synchronized
    fun duplicateProject(id: String, name: String): Project? {
        val p = loadProject(id) ?: return null
        val now = System.currentTimeMillis()
        val copy = p.copy(id = newId(), name = name, created = now, updated = now)
        saveProject(copy)
        return copy
    }

    @Synchronized
    fun renameProject(id: String, name: String) {
        val p = loadProject(id) ?: return
        saveProject(p.copy(name = name, updated = System.currentTimeMillis()))
    }

    /** どのプロジェクトからも使われていない元音声（取り込み中断の残りなど）を消す。 */
    @Synchronized
    fun cleanupOrphans() {
        val used = listProjects().map { it.sourceId }.toSet()
        val old = System.currentTimeMillis() - 60 * 60 * 1000L // 取り込み中のものを消さないよう、1時間以上前のものだけ
        sourcesDir.listFiles()?.forEach { if (it.name !in used && it.lastModified() < old) it.deleteRecursively() }
    }

    // ---- 元音声 ----

    fun saveSource(s: SourceInfo) {
        val o = JSONObject()
            .put("id", s.id).put("uri", s.uri).put("displayName", s.displayName).put("mime", s.mime)
            .put("isVideo", s.isVideo).put("sampleRate", s.sampleRate).put("channels", s.channels)
            .put("frames", s.frames).put("bitrate", s.bitrate).put("audioStartUs", s.audioStartUs)
        atomicWrite(File(sourceDir(s.id), "source.json"), o.toString())
    }

    fun loadSource(id: String): SourceInfo? {
        val f = File(sourceDir(id), "source.json")
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        return SourceInfo(
            id = o.getString("id"),
            uri = o.getString("uri"),
            displayName = o.getString("displayName"),
            mime = o.getString("mime"),
            isVideo = o.getBoolean("isVideo"),
            sampleRate = o.getInt("sampleRate"),
            channels = o.getInt("channels"),
            frames = o.getLong("frames"),
            bitrate = o.getInt("bitrate"),
            audioStartUs = o.optLong("audioStartUs", 0L),
        )
    }

    fun savePeaks(id: String, min0: ShortArray, max0: ShortArray) {
        val f = File(sourceDir(id), "peaks.bin")
        DataOutputStream(f.outputStream().buffered()).use { os ->
            os.writeInt(min0.size)
            val bb = ByteBuffer.allocate(min0.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.asShortBuffer().put(min0).put(max0)
            os.write(bb.array())
        }
    }

    fun loadPeaks(id: String): Peaks? {
        val f = File(sourceDir(id), "peaks.bin")
        if (!f.exists()) return null
        DataInputStream(f.inputStream().buffered()).use { ins ->
            val n = ins.readInt()
            val bytes = ByteArray(n * 4)
            ins.readFully(bytes)
            val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val mn = ShortArray(n); val mx = ShortArray(n)
            sb.get(mn); sb.get(mx)
            return Peaks.build(mn, mx)
        }
    }

    fun saveLoops(id: String, loops: List<LoopInfo>) {
        val arr = JSONArray()
        for (l in loops) arr.put(
            JSONObject().put("start", l.start).put("period", l.period).put("count", l.count).put("score", l.score)
                .put("end", l.end).put("group", l.group)
        )
        atomicWrite(File(sourceDir(id), "loops.json"), JSONObject().put("v", LOOPS_VERSION).put("loops", arr).toString())
    }

    /** 検出結果がないか、古い検出方法のものなら null（検出し直す）。 */
    fun loadLoops(id: String): List<LoopInfo>? = runCatching {
        val f = File(sourceDir(id), "loops.json")
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        if (o.getInt("v") != LOOPS_VERSION) return null
        val arr = o.getJSONArray("loops")
        (0 until arr.length()).map {
            val l = arr.getJSONObject(it)
            LoopInfo(
                start = l.getDouble("start"), period = l.getDouble("period"), count = l.getInt("count"),
                score = l.getDouble("score"), end = l.getDouble("end"), group = l.getInt("group"),
            )
        }
    }.getOrNull()

    // ---- JSON ----

    private fun projectJson(p: Project): JSONObject {
        val clips = JSONArray()
        for (c in p.clips) {
            val o = JSONObject().put("id", c.id).put("ss", c.srcStart).put("se", c.srcEnd).put("ts", c.tlStart)
            c.fadeIn?.let { o.put("fi", JSONArray().put(it.a).put(it.b)) }
            c.fadeOut?.let { o.put("fo", JSONArray().put(it.a).put(it.b)) }
            if (c.gain != 1.0) o.put("g", c.gain)
            clips.put(o)
        }
        return JSONObject()
            .put("id", p.id).put("name", p.name).put("sourceId", p.sourceId)
            .put("created", p.created).put("updated", p.updated)
            .put("cursor", p.cursor).put("spp", p.samplesPerPx)
            .put("clips", clips)
    }

    private fun parseProject(o: JSONObject): Project {
        val arr = o.getJSONArray("clips")
        fun fade(a: JSONArray?) = a?.let { Fade(it.getDouble(0), it.getDouble(1)) }
        val clips = (0 until arr.length()).map {
            val c = arr.getJSONObject(it)
            Clip(
                id = c.getLong("id"),
                srcStart = c.getLong("ss"),
                srcEnd = c.getLong("se"),
                tlStart = c.getLong("ts"),
                fadeIn = fade(c.optJSONArray("fi")),
                fadeOut = fade(c.optJSONArray("fo")),
                gain = c.optDouble("g", 1.0),
            )
        }
        return Project(
            id = o.getString("id"),
            name = o.getString("name"),
            sourceId = o.getString("sourceId"),
            created = o.getLong("created"),
            updated = o.getLong("updated"),
            clips = clips,
            cursor = o.optDouble("cursor", 0.0),
            samplesPerPx = o.optDouble("spp", 0.0),
        )
    }

    private fun atomicWrite(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete(); tmp.renameTo(f)
        }
    }

    private companion object {
        /** ループ検出の方法を変えたら増やす（古い結果は開いたときに検出し直される）。 */
        const val LOOPS_VERSION = 3
    }
}
