package com.rin.audioeditor.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.rin.audioeditor.MainActivity
import com.rin.audioeditor.widget.PlayerWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * バックグラウンド再生。通知・ロック画面・イヤホンのボタンからも操作できる。
 * 再生中のキューの中身・位置はここで Queues に書き戻す。
 *
 * クロスフェードのときは、もう1台のプレーヤーで次の曲を鳴らし始め、
 * 重なり終わったら MediaSession のプレーヤーをそちらに入れ替える。
 */
@UnstableApi
class PlaybackService : MediaSessionService() {
    /** プレーヤーと、その音量そろえ係の組。 */
    private class Deck(val player: ExoPlayer, val norm: Normalizer)

    private lateinit var main: Deck
    private val player: ExoPlayer get() = main.player
    /** クロスフェードで入ってくる側 */
    private var incoming: Deck? = null
    /** 使い回し用（クロスフェードで出ていった側） */
    private var spare: Deck? = null

    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bg = Executors.newSingleThreadExecutor()
    private var audioSessionId = C.AUDIO_SESSION_ID_UNSET
    private val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

    /** プレーヤーに今入っている曲がどのキューのものか（-1 = まだ読み込んでいない）。 */
    private var playerQueueId = -1L

    // 再生中だけ動かす：位置の保存
    private val saveTick = object : Runnable {
        override fun run() {
            persist()
            handler.postDelayed(this, 15_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = PlayerPrefs(this)
        audioSessionId = (getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
        main = buildDeck(focus = true)
        player.repeatMode = prefs.repeatMode
        player.shuffleModeEnabled = prefs.shuffle
        player.setPlaybackSpeed(prefs.speed)
        player.addListener(listener)

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player).setCallback(callback).setSessionActivity(open)
            .setBitmapLoader(CacheBitmapLoader(SongArtLoader(this)))
            .build()
        instance = this

        // 曲の一覧を読み終えたら、前回のキューを復元する
        scope.launch {
            Library.data.collect { d -> if (d.loaded && playerQueueId < 0) restore() }
        }
        // 設定が変わったら反映する
        scope.launch {
            combine(PlaybackOptions.normalize, PlaybackOptions.crossfadeSec, Eq.enabledFlow) { n, x, e -> Triple(n, x, e) }
                .collect { (n, _, _) ->
                    main.norm.enabled = n
                    incoming?.norm?.enabled = n
                    if (PlaybackOptions.crossfadeSec.value == 0) cancelCrossfade()
                    updateOffload()
                    scheduleCrossfade()
                }
        }
        // お気に入りが変わったらウィジェットのハートも変える
        scope.launch {
            Playlists.state.map { l -> l.firstOrNull { it.id == Playlists.FAVORITES }?.items }.distinctUntilChanged()
                .collect { PlayerWidget.update(this@PlaybackService, player) }
        }
        bg.execute { runCatching { Library.ensureLoaded() } }
    }

    private fun buildDeck(focus: Boolean): Deck {
        val norm = Normalizer().also { it.enabled = PlaybackOptions.normalize.value }
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(norm, EqProcessor()))
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
        }
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(LoopPlay.Factory(this)))
            .setAudioAttributes(attrs, focus)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        p.audioSessionId = audioSessionId
        return Deck(p, norm).also { applyOffload(it.player) }
    }

    /**
     * 電池のため、エフェクトを何も使っていないときは音声のデコードを端末の専用回路に任せる。
     * （イコライザー・音量そろえ・クロスフェードを使うときは使えない）
     */
    private fun applyOffload(p: ExoPlayer) {
        val ok = !Eq.enabled && !PlaybackOptions.normalize.value && PlaybackOptions.crossfadeSec.value == 0
        val pref = AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(if (ok) AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED else AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
            .setIsGaplessSupportRequired(true)
            .build()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setAudioOffloadPreferences(pref).build()
    }

    private fun updateOffload() {
        applyOffload(main.player)
        incoming?.let { applyOffload(it.player) }
        spare?.let { applyOffload(it.player) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        persist()
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        countTick()
        persist()
        Stats.flush()
        instance = null
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        SleepTimer.cancel()
        PlayerWidget.update(this, null)
        session?.release()
        session = null
        main.player.release()
        incoming?.player?.release()
        spare?.player?.release()
        incoming = null
        spare = null
        super.onDestroy()
    }

    // ---- キューの読み込みと保存 ----

    private fun restore() {
        val s = Queues.current
        loadQueue(s.active, s.active.index, s.active.positionMs, play = false)
    }

    private fun loadQueue(q: PlayQueue, index: Int, positionMs: Long, play: Boolean) {
        cancelCrossfade()
        // 端末から消えた曲は除く（位置は残った曲で数え直す）
        val kept = ArrayList<MediaItem>()
        var found = -1
        var keptBefore = 0
        q.items.forEachIndexed { i, id ->
            val s = Library.song(id) ?: return@forEachIndexed
            if (i == index) found = kept.size
            if (i < index) keptBefore++
            kept += s.toMediaItem()
        }
        playerQueueId = q.id
        if (kept.isEmpty()) {
            player.clearMediaItems()
        } else {
            val idx = (if (found >= 0) found else keptBefore).coerceIn(0, kept.size - 1)
            player.setMediaItems(kept, idx, if (found >= 0) positionMs else 0L)
            player.prepare()
            if (play) player.play()
        }
        persist()
    }

    private fun persist() {
        if (playerQueueId < 0) return
        val p = player
        val ids = (0 until p.mediaItemCount).mapNotNull { p.getMediaItemAt(it).mediaId.toLongOrNull() }
        val idx = p.currentMediaItemIndex.coerceAtLeast(0)
        val pos = p.currentPosition.coerceAtLeast(0)
        val id = playerQueueId
        val cur = Queues.current.byId(id) ?: return
        if (cur.items == ids && cur.index == idx && cur.positionMs == pos) return
        Queues.edit(id) { it.copy(items = ids, index = idx, positionMs = pos) }
    }

    private fun switchQueue(id: Long, index: Int, play: Boolean) {
        val q = Queues.current.byId(id) ?: return
        val keepPlaying = play || player.isPlaying
        if (playerQueueId == id && index < 0) {
            if (play) player.play()
            return
        }
        persist()
        Queues.update { it.copy(activeId = id) }
        val target = Queues.current.byId(id) ?: q
        if (index >= 0) loadQueue(target, index, 0L, keepPlaying)
        else loadQueue(target, target.index, target.positionMs, keepPlaying)
    }

    private fun deleteQueue(id: Long) {
        val s = Queues.current
        if (s.queues.size <= 1) {
            // 最後の1つは消さずに空にする
            if (id == playerQueueId) player.clearMediaItems() else Queues.edit(id) { PlayQueue(id) }
            return
        }
        if (id == s.activeId) {
            val i = s.queues.indexOfFirst { it.id == id }
            val next = s.queues.getOrNull(i + 1) ?: s.queues[i - 1]
            switchQueue(next.id, -1, false)
        }
        Queues.remove(id)
    }

    // ---- 再生回数 ----
    // 曲の半分か 30 秒以上（短いほう）聞いたら 1 回と数える。時間を見張らず、必要なときだけタイマーを置く。

    private var countId = -1L
    private var countAcc = 0L
    private var countFrom = 0L
    private var counted = false
    private val countCheck = Runnable { countTick() }

    private fun countNeed(): Long {
        val dur = Library.song(countId)?.durationMs ?: 60_000L
        return min(30_000L, dur / 2).coerceAtLeast(1_000L)
    }

    private fun countTick() {
        val now = SystemClock.elapsedRealtime()
        if (countFrom > 0) { countAcc += now - countFrom; countFrom = now }
        handler.removeCallbacks(countCheck)
        if (counted || countId < 0) return
        val need = countNeed()
        if (countAcc >= need) {
            counted = true
            Stats.played(countId)
        } else if (countFrom > 0) {
            handler.postDelayed(countCheck, need - countAcc + 50)
        }
    }

    private fun onSongStarted() {
        countTick()
        countId = player.currentMediaItem?.mediaId?.toLongOrNull() ?: -1L
        main.norm.songId = countId
        countAcc = 0
        counted = false
        countFrom = if (player.isPlaying) SystemClock.elapsedRealtime() else 0L
        countTick()
    }

    private fun onPlayingChanged(playing: Boolean) {
        countTick()
        countFrom = if (playing) SystemClock.elapsedRealtime() else 0L
        countTick()
        handler.removeCallbacks(saveTick)
        if (playing) handler.postDelayed(saveTick, 15_000)
    }

    // ---- クロスフェード ----

    private val crossfadeStart = Runnable { startCrossfade() }
    private var fadeMs = 0L

    private fun isLoopItem(item: MediaItem?): Boolean =
        item?.mediaId?.toLongOrNull()?.let { LoopPlay.pointFor(it) } != null

    /** 曲の終わり（クロスフェードの秒数ぶん前）にタイマーを置く。 */
    private fun scheduleCrossfade() {
        handler.removeCallbacks(crossfadeStart)
        if (incoming != null) return
        val sec = PlaybackOptions.crossfadeSec.value
        val p = player
        if (sec <= 0 || !p.isPlaying || p.repeatMode == Player.REPEAT_MODE_ONE || !p.hasNextMediaItem()) return
        if (isLoopItem(p.currentMediaItem)) return
        val dur = p.duration
        if (dur == C.TIME_UNSET || dur < sec * 3000L) return
        val left = dur - p.currentPosition - sec * 1000L
        if (left < 0) return
        handler.postDelayed(crossfadeStart, (left / p.playbackParameters.speed).toLong())
    }

    private fun startCrossfade() {
        val p = player
        if (incoming != null || !p.isPlaying) return
        val next = p.nextMediaItemIndex
        if (next == C.INDEX_UNSET) return
        val d = spare ?: buildDeck(focus = false)
        spare = null
        val items = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }
        d.player.setAudioAttributes(attrs, false)
        d.player.repeatMode = p.repeatMode
        d.player.shuffleModeEnabled = p.shuffleModeEnabled
        d.player.playbackParameters = p.playbackParameters
        d.player.volume = 0f
        d.norm.enabled = PlaybackOptions.normalize.value
        d.norm.songId = items[next].mediaId.toLongOrNull() ?: -1L
        d.player.setMediaItems(items, next, 0L)
        d.player.addListener(incomingListener)
        d.player.prepare()
        d.player.play()
        incoming = d
        fadeMs = PlaybackOptions.crossfadeSec.value * 1000L
        handler.post(fadeStep)
    }

    private val fadeStep = object : Runnable {
        override fun run() {
            val d = incoming ?: return
            // 入ってくる側が実際に鳴り始めてからの時間で進める
            val t = (d.player.currentPosition.toFloat() / fadeMs).coerceIn(0f, 1f)
            d.player.volume = sin(t * PI / 2).toFloat()
            main.player.volume = cos(t * PI / 2).toFloat()
            if (t >= 1f) completeCrossfade() else handler.postDelayed(this, 50)
        }
    }

    private fun completeCrossfade() {
        val d = incoming ?: return
        incoming = null
        handler.removeCallbacks(fadeStep)
        d.player.removeListener(incomingListener)
        val old = main
        countTick()
        old.player.removeListener(listener)
        old.player.stop()
        old.player.clearMediaItems()
        old.player.volume = 1f
        spare = old
        main = d
        d.player.volume = 1f
        d.player.setAudioAttributes(attrs, true)
        d.player.addListener(listener)
        session?.player = d.player
        onSongStarted()
        onPlayingChanged(d.player.isPlaying)
        persist()
        PlayerWidget.update(this, d.player)
        scheduleCrossfade()
    }

    /** 途中で操作されたら、クロスフェードをやめて元の曲だけにする。 */
    private fun cancelCrossfade() {
        handler.removeCallbacks(crossfadeStart)
        val d = incoming ?: return
        incoming = null
        handler.removeCallbacks(fadeStep)
        d.player.removeListener(incomingListener)
        d.player.stop()
        d.player.clearMediaItems()
        d.player.volume = 1f
        spare = d
        main.player.volume = 1f
    }

    private val incomingListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            cancelCrossfade()
        }
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (incoming != null) {
                // 前の曲が先に終わったら、そのまま入れ替える
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    completeCrossfade()
                    return
                } else cancelCrossfade()
            }
            onSongStarted()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SKIP || reason == Player.DISCONTINUITY_REASON_REMOVE) cancelCrossfade()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying && incoming != null && player.playbackState != Player.STATE_ENDED) cancelCrossfade()
            onPlayingChanged(isPlaying)
        }

        override fun onEvents(p: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_IS_PLAYING_CHANGED,
                )
            ) persist()
            if (events.containsAny(Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)) {
                PlayerPrefs(this@PlaybackService).apply {
                    repeatMode = p.repeatMode
                    shuffle = p.shuffleModeEnabled
                    speed = p.playbackParameters.speed
                }
            }
            if (events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                )
            ) scheduleCrossfade()
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                )
            ) {
                PlayerWidget.update(this@PlaybackService, p)
            }
        }
    }

    private val callback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            if (controller.packageName != packageName) return base
            val cmds = base.availableSessionCommands.buildUpon()
                .add(SessionCommand(CMD_SWITCH, Bundle.EMPTY))
                .add(SessionCommand(CMD_DELETE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.accept(cmds, base.availablePlayerCommands)
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_SWITCH -> switchQueue(args.getLong(ARG_ID), args.getInt(ARG_INDEX, -1), args.getBoolean(ARG_PLAY))
                CMD_DELETE -> deleteQueue(args.getLong(ARG_ID))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        // 画面から送られた曲は URI が落ちているので、ID から作り直す
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(
                mediaItems.map { item ->
                    item.mediaId.toLongOrNull()?.let { Library.song(it)?.toMediaItem() } ?: item
                }.toMutableList()
            )

        // Bluetooth やウィジェットの再生ボタンなどで、アプリを開かずに再開されたとき
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val f = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            bg.execute {
                runCatching { Library.ensureLoaded() }
                val q = Queues.current.active
                // 端末から消えた曲は除く（位置は残った曲で数え直す）
                val items = ArrayList<MediaItem>()
                var found = -1
                var before = 0
                q.items.forEachIndexed { i, id ->
                    val s = Library.song(id) ?: return@forEachIndexed
                    if (i == q.index) found = items.size
                    if (i < q.index) before++
                    items += s.toMediaItem()
                }
                handler.post { playerQueueId = q.id }
                f.set(
                    MediaSession.MediaItemsWithStartPosition(
                        items,
                        (if (found >= 0) found else before).coerceIn(0, (items.size - 1).coerceAtLeast(0)),
                        if (found >= 0) q.positionMs else 0L,
                    )
                )
            }
            return f
        }
    }

    companion object {
        const val CMD_SWITCH = "rin.SWITCH_QUEUE"
        const val CMD_DELETE = "rin.DELETE_QUEUE"
        const val ARG_ID = "id"
        const val ARG_INDEX = "index"
        const val ARG_PLAY = "play"

        private var instance: PlaybackService? = null

        /** 動いていれば今のプレーヤー（ウィジェットから直接操作する。メインスレッドで使う）。 */
        fun currentPlayer(): Player? = instance?.player

        /** スリープタイマーから呼ぶ。 */
        fun pauseNow() {
            instance?.player?.pause()
        }
    }
}

/** 再生の設定（リピート・シャッフル・速度）。イコライザーは Eq。 */
class PlayerPrefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    var repeatMode: Int
        get() = sp.getInt("repeat", Player.REPEAT_MODE_ALL)
        set(v) = sp.edit().putInt("repeat", v).apply()
    var shuffle: Boolean
        get() = sp.getBoolean("shuffle", false)
        set(v) = sp.edit().putBoolean("shuffle", v).apply()
    var speed: Float
        get() = sp.getFloat("speed", 1f)
        set(v) = sp.edit().putFloat("speed", v).apply()
}
