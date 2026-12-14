package com.rin.audioeditor.player

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

/** 画面からプレーヤー（PlaybackService）を操作する窓口。状態は Compose から直接読める。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object PlayerConn {
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = ArrayList<(MediaController) -> Unit>()

    var connected by mutableStateOf(false)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var currentId by mutableStateOf<Long?>(null)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var repeatMode by mutableIntStateOf(Player.REPEAT_MODE_ALL)
        private set
    var shuffle by mutableStateOf(false)
        private set
    var speed by mutableFloatStateOf(1f)
        private set
    /** シーク・曲の切り替えのたびに増える（止まっているときの位置表示を更新するため）。 */
    var posVersion by mutableIntStateOf(0)
        private set

    fun connect(ctx: Context) {
        if (future != null) return
        val app = ctx.applicationContext
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val f = MediaController.Builder(app, token)
            .setListener(object : MediaController.Listener {
                // プレーヤーとの接続が切れたら（サービスが作り直されたときなど）つなぎ直す
                override fun onDisconnected(c: MediaController) {
                    if (controller !== c) return // release() で切った
                    controller = null
                    future = null
                    connected = false
                    isPlaying = false
                    connect(app)
                }
            })
            .buildAsync()
        future = f
        f.addListener({
            val c = runCatching { f.get() }.getOrNull() ?: run { future = null; return@addListener }
            controller = c
            connected = true
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYBACK_STATE_CHANGED)) posVersion++
                    sync(c)
                }
            })
            sync(c)
            pending.forEach { it(c) }
            pending.clear()
        }, ContextCompat.getMainExecutor(app))
    }

    fun release() {
        future?.let { MediaController.releaseFuture(it) }
        future = null
        controller = null
        connected = false
    }

    private fun sync(c: MediaController) {
        isPlaying = c.playWhenReady && c.mediaItemCount > 0
        currentId = c.currentMediaItem?.mediaId?.toLongOrNull()
        durationMs = c.duration.takeIf { it > 0 } ?: (currentId?.let { Library.song(it)?.durationMs } ?: 0L)
        repeatMode = c.repeatMode
        shuffle = c.shuffleModeEnabled
        speed = c.playbackParameters.speed
    }

    private fun withC(f: (MediaController) -> Unit) {
        val c = controller
        if (c != null) f(c) else pending += f
    }

    private fun items(songs: List<Song>) = songs.map { MediaItem.Builder().setMediaId(it.id.toString()).build() }

    val currentSong: Song? get() = currentId?.let { Library.song(it) }
    fun position(): Long = controller?.currentPosition ?: 0L

    // ---- 再生操作 ----

    fun togglePlay() = withC { c ->
        if (c.mediaItemCount == 0) return@withC
        if (c.playWhenReady) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(0)
            c.play()
        }
    }

    fun next() = withC { it.seekToNext() }
    fun prev() = withC { it.seekToPrevious() }
    /** スワイプ用。曲の途中でも頭に戻らず、前の曲へ行く */
    fun prevItem() = withC { if (it.hasPreviousMediaItem()) it.seekToPreviousMediaItem() else it.seekTo(0) }
    fun hasNext(): Boolean = controller?.hasNextMediaItem() == true
    fun hasPrev(): Boolean = controller?.hasPreviousMediaItem() == true
    fun seekTo(ms: Long) = withC { it.seekTo(ms) }

    fun cycleRepeat() = withC { c ->
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun toggleShuffle() = withC { it.shuffleModeEnabled = !it.shuffleModeEnabled }
    fun changeSpeed(v: Float) = withC { it.setPlaybackSpeed(v) }
    fun pause() = withC { it.pause() }

    /** 今の曲の次に入れる。 */
    fun playNext(songs: List<Song>) = withC { c ->
        if (c.mediaItemCount == 0) {
            c.setMediaItems(items(songs)); c.prepare()
        } else c.addMediaItems(c.currentMediaItemIndex + 1, items(songs))
    }

    /** キューの最後に追加する。 */
    fun addToQueue(queueId: Long, songs: List<Song>) {
        if (queueId == Queues.current.activeId) withC { c ->
            val empty = c.mediaItemCount == 0
            c.addMediaItems(items(songs))
            if (empty) c.prepare()
        } else Queues.edit(queueId) { it.copy(items = it.items + songs.map { s -> s.id }) }
    }

    /**
     * 一覧（source）から曲を選んで再生する。設定により、一覧ごとのキューで再生するか、再生中のキューを置き換える。
     * 画面に出すメッセージがあれば返す。
     */
    fun playFrom(source: String, songs: List<Song>, start: Int, shuffled: Boolean = false): String? {
        if (songs.isEmpty()) return null
        var list = songs.map { it.id }
        var idx = start.coerceIn(0, songs.size - 1)
        if (shuffled) {
            list = list.shuffled()
            idx = 0
        }
        val s = Queues.current
        val active = s.active
        val ctl = controller
        val activeEmpty = active.items.isEmpty() && (ctl == null || ctl.mediaItemCount == 0)
        // 今のキューで続ける：同じ一覧のキュー・空のキュー・置き換える設定のとき
        if (active.source == source || activeEmpty || !PlaybackOptions.separateQueues.value) {
            if (active.source != source) Queues.edit(active.id) { it.copy(source = source) }
            playInActive(list, idx)
            return null
        }
        // 同じ一覧のキューがほかにあれば、そちらに切り替える
        s.queues.firstOrNull { it.source == source }?.let { q ->
            Queues.edit(q.id) { it.copy(items = list, index = idx, positionMs = 0L) }
            switchQueue(q.id, idx, true)
            return "キュー${s.number(q.id)}に切り替えました"
        }
        Queues.create(list, idx, source)?.let { id ->
            switchQueue(id, idx, true)
            return "キュー${Queues.current.number(id)}で再生します（前のキューも残っています）"
        }
        // キューがいっぱい：一覧から自動で作ったキューのうち一番古いものを使う
        s.queues.firstOrNull { it.source != null && it.id != s.activeId }?.let { q ->
            Queues.edit(q.id) { it.copy(items = list, index = idx, positionMs = 0L, source = source) }
            switchQueue(q.id, idx, true)
            return "キューが${Queues.MAX}個あるので、キュー${s.number(q.id)}を置き換えて再生します"
        }
        Queues.edit(active.id) { it.copy(source = source) }
        playInActive(list, idx)
        return "キューが${Queues.MAX}個あるので、今のキューを置き換えて再生します"
    }

    /** 再生中のキューで list を再生する（中身が同じなら位置を変えるだけ）。 */
    private fun playInActive(list: List<Long>, idx: Int) = withC { c ->
        val same = c.mediaItemCount == list.size && (0 until c.mediaItemCount).all { c.getMediaItemAt(it).mediaId == list[it].toString() }
        if (same) c.seekToDefaultPosition(idx)
        else c.setMediaItems(list.map { MediaItem.Builder().setMediaId(it.toString()).build() }, idx, 0L)
        if (c.playbackState == Player.STATE_IDLE || c.playbackState == Player.STATE_ENDED) c.prepare()
        c.play()
    }

    /** 新しいキューを作る。上限なら false。 */
    fun newQueue(songs: List<Song>, play: Boolean): Boolean {
        val id = Queues.create(songs.map { it.id }) ?: return false
        if (play) switchQueue(id, 0, true)
        return true
    }

    fun switchQueue(id: Long, index: Int = -1, play: Boolean = false) = withC { c ->
        val args = Bundle().apply {
            putLong(PlaybackService.ARG_ID, id)
            putInt(PlaybackService.ARG_INDEX, index)
            putBoolean(PlaybackService.ARG_PLAY, play)
        }
        c.sendCustomCommand(SessionCommand(PlaybackService.CMD_SWITCH, Bundle.EMPTY), args)
    }

    fun deleteQueue(id: Long) = withC { c ->
        c.sendCustomCommand(
            SessionCommand(PlaybackService.CMD_DELETE, Bundle.EMPTY),
            Bundle().apply { putLong(PlaybackService.ARG_ID, id) },
        )
    }

    fun playAt(queueId: Long, index: Int) {
        if (queueId == Queues.current.activeId) withC { c ->
            if (index !in 0 until c.mediaItemCount) return@withC
            c.seekToDefaultPosition(index)
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            c.play()
        } else switchQueue(queueId, index, true)
    }

    fun removeAt(queueId: Long, index: Int) {
        if (queueId == Queues.current.activeId) withC { it.removeMediaItem(index) }
        else Queues.edit(queueId) { q ->
            if (index !in q.items.indices) return@edit q
            val items = q.items.filterIndexed { i, _ -> i != index }
            q.copy(
                items = items,
                index = if (index < q.index) q.index - 1 else q.index.coerceAtMost((items.size - 1).coerceAtLeast(0)),
                // 途中まで聞いていた曲を外したら、次の曲は頭から
                positionMs = if (index == q.index) 0L else q.positionMs,
            )
        }
    }

    /** キューの index の位置に曲を入れる（外したのを元に戻すとき）。 */
    fun insertAt(queueId: Long, index: Int, song: Song) {
        if (queueId == Queues.current.activeId) withC { c ->
            val empty = c.mediaItemCount == 0
            c.addMediaItem(index.coerceIn(0, c.mediaItemCount), items(listOf(song)).first())
            if (empty) c.prepare()
        } else Queues.edit(queueId) { q ->
            val at = index.coerceIn(0, q.items.size)
            val l = q.items.toMutableList().apply { add(at, song.id) }
            q.copy(items = l, index = if (q.items.isNotEmpty() && at <= q.index) q.index + 1 else q.index)
        }
    }

    /** 消した曲をすべてのキューから外す。 */
    fun removeSongs(ids: Set<Long>) {
        val s = Queues.current
        withC { c ->
            for (i in c.mediaItemCount - 1 downTo 0) if (c.getMediaItemAt(i).mediaId.toLongOrNull() in ids) c.removeMediaItem(i)
        }
        s.queues.filter { it.id != s.activeId && it.items.any { id -> id in ids } }.forEach { q ->
            Queues.edit(q.id) { cur ->
                val before = cur.items.take(cur.index).count { it !in ids }
                val items = cur.items.filter { it !in ids }
                cur.copy(items = items, index = before.coerceAtMost((items.size - 1).coerceAtLeast(0)), positionMs = if (cur.items.getOrNull(cur.index) in ids) 0L else cur.positionMs)
            }
        }
    }

    fun move(queueId: Long, from: Int, to: Int) {
        if (from == to) return
        if (queueId == Queues.current.activeId) withC { it.moveMediaItem(from, to) }
        else Queues.edit(queueId) { q ->
            val l = q.items.toMutableList()
            if (from !in l.indices || to !in l.indices) return@edit q
            l.add(to, l.removeAt(from))
            val idx = when {
                q.index == from -> to
                from < q.index && to >= q.index -> q.index - 1
                from > q.index && to <= q.index -> q.index + 1
                else -> q.index
            }
            q.copy(items = l, index = idx)
        }
    }

    fun clear(queueId: Long) {
        if (queueId == Queues.current.activeId) withC { it.clearMediaItems() }
        else Queues.edit(queueId) { PlayQueue(it.id) }
    }

    /**
     * 曲の再生方法（無限ループのオン・オフ）が変わったので、再生中のキューにあるその曲を入れ直す。
     * old は変更前のループ区間（位置の換算に使う）。
     */
    fun refreshSong(id: Long, old: LoopPoint?) = withC { c ->
        val new = LoopPlay.pointFor(id)
        for (i in 0 until c.mediaItemCount) {
            if (c.getMediaItemAt(i).mediaId != id.toString()) continue
            val isCurrent = i == c.currentMediaItemIndex
            var pos = if (isCurrent) c.currentPosition else 0L
            if (isCurrent) {
                pos = old?.songPosMs(pos) ?: pos
                if (new != null && pos >= new.endMs) pos = new.songPosMs(pos)
            }
            c.replaceMediaItem(i, MediaItem.Builder().setMediaId(id.toString()).build())
            if (isCurrent) c.seekTo(i, pos)
        }
    }

    /** 今の曲が無限ループ再生中なら、その区間。 */
    val currentLoop: LoopPoint? get() = currentId?.let { LoopPlay.pointFor(it) }

    /** 画面に出す位置（無限ループ中は曲の中の位置に直す）。 */
    fun songPosition(): Long {
        val p = position()
        return currentLoop?.songPosMs(p) ?: p
    }

    /** キューの順番を混ぜる（今の曲を先頭に残す）。 */
    fun shuffleQueue(queueId: Long) {
        if (queueId == Queues.current.activeId) withC { c ->
            val n = c.mediaItemCount
            if (n < 2) return@withC
            val cur = c.currentMediaItemIndex
            val others = (0 until n).filter { it != cur }.map { c.getMediaItemAt(it) }.shuffled()
            if (cur + 1 < n) c.removeMediaItems(cur + 1, n)
            if (cur > 0) c.removeMediaItems(0, cur)
            c.addMediaItems(others)
        } else Queues.edit(queueId) { q ->
            val cur = q.items.getOrNull(q.index)
            val rest = q.items.filterIndexed { i, _ -> i != q.index }.shuffled()
            q.copy(items = listOfNotNull(cur) + rest, index = 0, positionMs = 0)
        }
    }
}
