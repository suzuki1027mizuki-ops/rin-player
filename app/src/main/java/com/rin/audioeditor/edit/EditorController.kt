package com.rin.audioeditor.edit

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rin.audioeditor.audio.PcmFile
import com.rin.audioeditor.audio.PlaybackEngine
import com.rin.audioeditor.data.Jobs
import com.rin.audioeditor.data.ProjectStore
import com.rin.audioeditor.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

/** 編集画面の状態と操作。UI スレッドから呼ぶ。 */
class EditorController(
    private val ctx: Context,
    private val store: ProjectStore,
    val settings: Settings,
    initial: Project,
    val source: SourceInfo,
    val peaks: Peaks,
    private val scope: CoroutineScope,
) {
    val pcm = PcmFile(store.pcmFile(source.id), source.channels, source.sampleRate)
    val sampleRate = source.sampleRate
    private val engine = PlaybackEngine(pcm)

    var project by mutableStateOf(initial); private set
    var clips by mutableStateOf(EditOps.sorted(initial.clips)); private set
    var loops by mutableStateOf(emptyList<LoopInfo>()); private set
    var selectedId by mutableStateOf<Long?>(null)
    var cursor by mutableDoubleStateOf(initial.cursor)
    var samplesPerPx by mutableDoubleStateOf(initial.samplesPerPx)
    var silence by mutableStateOf<SilenceResult?>(null); private set
    var markers by mutableStateOf<List<Marker>>(emptyList()); private set
    var isPlaying by mutableStateOf(false); private set
    var isTouching by mutableStateOf(false)
    /** クリップをドラッグで動かしている途中のずれ（クリップID → フレーム） */
    var dragPreview by mutableStateOf<Pair<Long, Long>?>(null)
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf<String?>(null); private set
    var busyProgress by mutableStateOf(0f); private set
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set

    private val undoStack = ArrayDeque<List<Clip>>()
    private val redoStack = ArrayDeque<List<Clip>>()
    private var nextId = (initial.clips.maxOfOrNull { it.id } ?: 0L) + 1
    private var saveJob: Job? = null
    private var recomputeJob: Job? = null
    @Volatile private var cancelBusy = false

    val length: Long get() = EditOps.length(clips)

    init {
        val saved = store.loadLoops(source.id)
        if (saved != null) loops = saved
        recompute()
        // 古い検出方法で作られたプロジェクトは、開いたときに検出し直す
        if (saved == null) redetectLoops()
    }

    // ---- 共通 ----

    private fun commit(newClips: List<Clip>, newCursor: Double? = null) {
        undoStack.addLast(clips)
        if (undoStack.size > 200) undoStack.removeFirst()
        redoStack.clear()
        clips = EditOps.sorted(newClips)
        newCursor?.let { cursor = it }
        clampCursor()
        afterChange()
    }

    private fun afterChange() {
        canUndo = undoStack.isNotEmpty()
        canRedo = redoStack.isNotEmpty()
        if (selectedId != null && clips.none { it.id == selectedId }) selectedId = null
        recompute()
        scheduleSave()
    }

    fun undo() {
        stopPlayback()
        val prev = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(clips)
        clips = prev
        clampCursor()
        afterChange()
    }

    fun redo() {
        stopPlayback()
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(clips)
        clips = next
        clampCursor()
        afterChange()
    }

    fun recompute() {
        val c = clips
        val l = loops
        val sDb = settings.silentDb
        val nDb = settings.nearDb
        val minSec = settings.silenceMinSec
        recomputeJob?.cancel()
        recomputeJob = scope.launch {
            val (s, m) = withContext(Dispatchers.Default) {
                val s = Silence.compute(c, peaks, sampleRate, sDb, nDb, minSec)
                s to Markers.build(c, l, s, sampleRate)
            }
            silence = s
            markers = m
        }
    }

    fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(400)
            saveNow()
        }
    }

    fun saveNow() {
        val p = project.copy(
            clips = clips,
            cursor = cursor,
            samplesPerPx = samplesPerPx,
            updated = System.currentTimeMillis(),
        )
        project = p
        scope.launch(Dispatchers.IO) { store.saveProject(p) }
    }

    private fun clampCursor() {
        cursor = cursor.coerceIn(0.0, length.toDouble())
    }

    fun secToFrames(sec: Double): Long = (sec * sampleRate).roundToLong()

    // ---- カーソル・再生 ----

    fun setCursorClamped(v: Double) {
        cursor = v.coerceIn(0.0, length.toDouble())
    }

    fun jumpTo(frame: Double) {
        stopPlayback()
        setCursorClamped(frame)
        scheduleSave()
    }

    private fun markerFrames(): List<Long> = markers.map { it.frame }.distinct().sorted()

    fun nextMarker() {
        val c = cursor.roundToLong()
        markerFrames().firstOrNull { it > c }?.let { jumpTo(it.toDouble()) }
    }

    fun prevMarker() {
        val c = cursor.roundToLong()
        markerFrames().lastOrNull { it < c }?.let { jumpTo(it.toDouble()) }
    }

    fun togglePlay() {
        if (isPlaying) stopPlayback() else startPlayback()
    }

    fun startPlayback() {
        var from = cursor.roundToLong()
        if (from >= length) from = 0
        cursor = from.toDouble()
        engine.play(from, clips) {
            scope.launch(Dispatchers.Main) {
                isPlaying = false
                cursor = engine.position()
            }
        }
        isPlaying = engine.isPlaying
    }

    fun stopPlayback() {
        if (!isPlaying && !engine.isPlaying) return
        engine.stop()
        cursor = engine.position()
        isPlaying = false
    }

    /** 再生中に UI から毎フレーム呼ぶ。 */
    fun pollPlayback() {
        if (isPlaying) cursor = engine.position()
    }

    // ---- 選択 ----

    fun selectAt(frame: Double) {
        val c = EditOps.topClipAt(clips, frame)
        selectedId = if (c == null || c.id == selectedId) null else c.id
    }

    /** 長押しされた位置のクリップを選んで ID を返す。 */
    fun pickForMove(frame: Double): Long? {
        val c = EditOps.topClipAt(clips, frame) ?: return null
        selectedId = c.id
        return c.id
    }

    fun commitMove(id: Long, delta: Long) {
        dragPreview = null
        if (delta == 0L) return
        val c = clips.firstOrNull { it.id == id } ?: return
        commit(EditOps.move(clips, id, c.tlStart + delta))
    }

    /** 選択中のクリップ、なければカーソル位置のクリップ。 */
    private fun targetClip(fadeIn: Boolean = false): Clip? {
        val c = cursor
        fun inside(cl: Clip) = if (fadeIn) c > cl.tlStart && c <= cl.tlEnd else c >= cl.tlStart && c < cl.tlEnd
        val sel = clips.firstOrNull { it.id == selectedId }
        if (sel != null && inside(sel)) return sel
        return clips.lastOrNull { inside(it) } ?: sel
    }

    // ---- 編集操作 ----

    fun cut() {
        stopPlayback()
        val r = EditOps.split(clips, cursor.roundToLong(), selectedId) { nextId++ }
        if (r == null) {
            message = "カーソルの位置にクリップの途中がありません"
            return
        }
        commit(r)
    }

    fun discard() {
        stopPlayback()
        val t = clips.firstOrNull { it.id == selectedId } ?: run {
            message = "捨てるクリップをタップして選んでください"
            return
        }
        commit(EditOps.delete(clips, t.id))
        selectedId = null
    }

    fun join() {
        stopPlayback()
        val t = clips.firstOrNull { it.id == selectedId } ?: run {
            message = "つなげるクリップ（後ろ側）をタップして選んでください"
            return
        }
        val r = EditOps.join(clips, t.id)
        if (r == clips) {
            message = "すでにつながっています"
            return
        }
        commit(r)
    }

    fun fadeInQuick() = fadeInTo(settings.fadeInSec)
    fun fadeOutQuick() = fadeOutFrom(settings.fadeOutSec)

    fun fadeInTo(sec: Double) {
        stopPlayback()
        val t = targetClip(fadeIn = true)
        if (t == null || !(cursor > t.tlStart && cursor <= t.tlEnd)) {
            message = "フェードインを終える位置にカーソルを合わせてください"
            return
        }
        val r = EditOps.fadeInTo(clips, t.id, cursor, secToFrames(sec)) ?: return
        selectedId = t.id
        commit(r.clips, r.cursor)
    }

    fun fadeOutFrom(sec: Double) {
        stopPlayback()
        val t = targetClip()
        if (t == null || !(cursor >= t.tlStart && cursor < t.tlEnd)) {
            message = "フェードアウトを始める位置にカーソルを合わせてください"
            return
        }
        val r = EditOps.fadeOutFrom(clips, t.id, cursor, secToFrames(sec)) ?: return
        selectedId = t.id
        commit(r.clips, r.cursor)
    }

    fun fadeWholeIn() {
        stopPlayback()
        val t = clips.firstOrNull { it.id == selectedId } ?: run {
            message = "クリップをタップして選んでください"; return
        }
        commit(EditOps.fadeWholeIn(clips, t.id))
    }

    fun fadeWholeOut() {
        stopPlayback()
        val t = clips.firstOrNull { it.id == selectedId } ?: run {
            message = "クリップをタップして選んでください"; return
        }
        commit(EditOps.fadeWholeOut(clips, t.id))
    }

    fun clearFades() {
        stopPlayback()
        val t = clips.firstOrNull { it.id == selectedId } ?: targetClip() ?: run {
            message = "クリップをタップして選んでください"; return
        }
        if (t.fadeIn == null && t.fadeOut == null) {
            message = "このクリップにフェードはありません"; return
        }
        commit(EditOps.clearFades(clips, t.id))
    }

    /** 音量を変える対象（選択中のクリップ、なければカーソル位置のクリップ）。 */
    fun gainTarget(): Clip? = clips.firstOrNull { it.id == selectedId } ?: EditOps.topClipAt(clips, cursor)

    fun setGain(id: Long, gain: Double) {
        stopPlayback()
        val c = clips.firstOrNull { it.id == id } ?: return
        if (c.gain != gain) commit(EditOps.setGain(clips, id, gain))
    }

    // ---- 重い処理 ----

    fun cancelBusy() {
        cancelBusy = true
    }

    /** 誤検出のループを消す（同じ番号の写しもまとめて）。「ループを再検出」で元に戻る。 */
    fun removeLoopGroup(group: Int) {
        val l = loops.filter { it.group != group }
        if (l.size == loops.size) return
        store.saveLoops(source.id, l)
        loops = l
        recompute()
        message = "ループ${group + 1}を消しました（メニューの「ループを再検出」で戻せます）"
    }

    fun redetectLoops() {
        if (busy != null) return
        stopPlayback()
        busy = "ループを検出中"
        busyProgress = 0f
        cancelBusy = false
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    Jobs.detectLoops(store, source, settings.minLoopSec, settings.loopStrictness, { p -> scope.launch { busyProgress = p } }, { cancelBusy })
                }
            }
            busy = null
            result.onSuccess {
                if (!cancelBusy) {
                    store.saveLoops(source.id, it)
                    loops = it
                    recompute()
                    message = "ループを ${it.map { l -> l.group }.distinct().size} 件検出しました"
                } else message = "ループの検出を中止しました"
            }.onFailure { message = "ループ検出に失敗しました: ${it.message}" }
        }
    }

    fun export(treeUri: Uri, inputName: String) {
        if (busy != null) return
        stopPlayback()
        busy = "書き出し中"
        busyProgress = 0f
        cancelBusy = false
        val c = clips
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    Jobs.export(ctx, pcm, source, c, treeUri, inputName, { p -> scope.launch { busyProgress = p } }, { cancelBusy })
                }
            }
            busy = null
            result.onSuccess { message = "保存しました: $it" }
                .onFailure { message = if (it is InterruptedException) "書き出しを中止しました" else "保存に失敗しました: ${it.message}" }
        }
    }

    fun dispose() {
        engine.release()
        saveJob?.cancel()
        store.saveProject(project.copy(clips = clips, cursor = cursor, samplesPerPx = samplesPerPx, updated = System.currentTimeMillis()))
        pcm.close()
    }
}
