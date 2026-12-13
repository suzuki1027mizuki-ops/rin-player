package com.rin.audioeditor.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
import android.util.Size
import android.util.SizeF
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaButtonReceiver
import com.rin.audioeditor.MainActivity
import com.rin.audioeditor.R
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.PlaybackService
import com.rin.audioeditor.player.PlayerPrefs
import com.rin.audioeditor.player.Playlists
import com.rin.audioeditor.player.Queues
import java.util.concurrent.Executors

/**
 * ホーム画面のウィジェット。大きさに合わせてボタンが増える。
 * ボタンはこの受信側で直接プレーヤーを操作する（アプリは開かない）。ジャケットと曲名をタップしたときだけアプリを開く。
 */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION) {
            handle(context.applicationContext, intent.getStringExtra(EXTRA_CMD) ?: return)
            return
        }
        super.onReceive(context, intent)
    }

    @OptIn(UnstableApi::class)
    private fun handle(ctx: Context, cmd: String) {
        val p = PlaybackService.currentPlayer()
        if (p != null && p.mediaItemCount > 0) {
            // 再生サービスが動いている: その場で操作する（結果はサービスからの通知で描き直す）
            when (cmd) {
                CMD_PLAY -> Util.handlePlayPauseButtonAction(p)
                CMD_PREV -> p.seekToPrevious()
                CMD_NEXT -> p.seekToNext()
                CMD_SHUFFLE -> p.shuffleModeEnabled = !p.shuffleModeEnabled
                CMD_REPEAT -> p.repeatMode = nextRepeat(p.repeatMode)
                CMD_FAV -> p.currentMediaItem?.mediaId?.toLongOrNull()?.let { Playlists.toggleFavorite(it) }
            }
            update(ctx, p)
            return
        }
        if (cmd == CMD_PLAY) {
            // 止まっているとき: イヤホンの再生ボタンと同じ扱いでサービスを起こし、前回の続きから再生する
            val i = Intent(Intent.ACTION_MEDIA_BUTTON)
                .setComponent(ComponentName(ctx, MediaButtonReceiver::class.java))
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            MediaButtonReceiver().onReceive(ctx, i)
            return
        }
        // 止まっているときのほかのボタン: 保存してあるキューと設定を書き換える（次に再生したときに反映される）
        val pending = goAsync()
        bg.execute {
            try {
                runCatching { Library.ensureLoaded() }
                val prefs = PlayerPrefs(ctx)
                val q = Queues.current.active
                when (cmd) {
                    CMD_PREV, CMD_NEXT -> if (q.items.isNotEmpty()) {
                        val n = q.items.size
                        val i = when {
                            cmd == CMD_NEXT -> (q.index + 1) % n
                            q.positionMs > 3000 -> q.index
                            else -> (q.index - 1 + n) % n
                        }
                        Queues.edit(q.id) { it.copy(index = i, positionMs = 0L) }
                    }
                    CMD_SHUFFLE -> prefs.shuffle = !prefs.shuffle
                    CMD_REPEAT -> prefs.repeatMode = nextRepeat(prefs.repeatMode)
                    CMD_FAV -> q.items.getOrNull(q.index)?.let { Playlists.toggleFavorite(it) }
                }
                renderNow(ctx, idleState(ctx))
            } finally {
                pending.finish()
            }
        }
    }

    private data class State(
        val songId: Long,
        val title: String,
        val artist: String,
        val playing: Boolean,
        val shuffle: Boolean,
        val repeat: Int,
        val favorite: Boolean,
        val upNext: String,
        /** 再開できる曲があるか（無ければ再生ボタンでアプリを開く） */
        val canPlay: Boolean,
    )

    companion object {
        private const val ACTION = "com.rin.audioeditor.widget.CONTROL"
        private const val EXTRA_CMD = "cmd"
        private const val CMD_PLAY = "play"
        private const val CMD_PREV = "prev"
        private const val CMD_NEXT = "next"
        private const val CMD_SHUFFLE = "shuffle"
        private const val CMD_REPEAT = "repeat"
        private const val CMD_FAV = "fav"

        private const val ON = 0xFF80CBC4.toInt()
        private const val OFF = 0xFF8A8A94.toInt()

        /** 描画はすべてこのスレッドで行う（ジャケットの読み込みもここ） */
        private val bg = Executors.newSingleThreadExecutor()
        private var artFor = Long.MIN_VALUE
        private var art: Bitmap? = null
        @Volatile private var last: State? = null

        private fun ids(ctx: Context): IntArray =
            AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, PlayerWidget::class.java))

        private fun nextRepeat(m: Int) = when (m) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }

        /** 再生サービスから呼ぶ（メインスレッド）。ウィジェットが置かれていなければ何もしない。 */
        fun update(ctx: Context, p: Player?) {
            val app = ctx.applicationContext
            if (ids(app).isEmpty()) return
            if (p == null || p.mediaItemCount == 0) {
                refresh(app)
                return
            }
            val item = p.currentMediaItem
            val id = item?.mediaId?.toLongOrNull() ?: -1L
            val song = Library.song(id)
            val ni = p.nextMediaItemIndex
            val next = if (ni == C.INDEX_UNSET) null else p.getMediaItemAt(ni).let { m ->
                m.mediaId.toLongOrNull()?.let { Library.song(it)?.title } ?: m.mediaMetadata.title?.toString()
            }
            val st = State(
                songId = id,
                title = song?.title ?: item?.mediaMetadata?.title?.toString().orEmpty(),
                artist = song?.artist ?: item?.mediaMetadata?.artist?.toString().orEmpty(),
                playing = p.isPlaying,
                shuffle = p.shuffleModeEnabled,
                repeat = p.repeatMode,
                favorite = id >= 0 && Playlists.isFavorite(id),
                upNext = next.orEmpty(),
                canPlay = item != null,
            )
            if (st == last) return
            last = st
            bg.execute { renderNow(app, st) }
        }

        /** 保存してあるキューから描き直す（サービスが止まっているときや、ウィジェットを置いたとき）。 */
        fun refresh(ctx: Context) {
            val app = ctx.applicationContext
            bg.execute { runCatching { renderNow(app, idleState(app)) } }
        }

        /** bg スレッドで呼ぶ。 */
        private fun idleState(ctx: Context): State {
            runCatching { Library.ensureLoaded() }
            val prefs = PlayerPrefs(ctx)
            val q = Queues.current.active
            val id = q.items.getOrNull(q.index) ?: -1L
            val song = Library.song(id)
            val n = q.items.size
            val nextIdx = when {
                n <= 1 && prefs.repeatMode != Player.REPEAT_MODE_ONE -> -1
                prefs.repeatMode == Player.REPEAT_MODE_ONE -> q.index
                q.index + 1 < n -> q.index + 1
                prefs.repeatMode == Player.REPEAT_MODE_ALL -> 0
                else -> -1
            }
            // シャッフル中は次の曲が決まっていないので出さない
            val next = if (prefs.shuffle || nextIdx < 0) null else q.items.getOrNull(nextIdx)?.let { Library.song(it)?.title }
            return State(
                songId = id,
                title = song?.title.orEmpty(),
                artist = song?.artist.orEmpty(),
                playing = false,
                shuffle = prefs.shuffle,
                repeat = prefs.repeatMode,
                favorite = id >= 0 && Playlists.isFavorite(id),
                upNext = next.orEmpty(),
                canPlay = song != null,
            )
        }

        /** bg スレッドで呼ぶ。 */
        private fun renderNow(ctx: Context, st: State) {
            last = st
            val ids = ids(ctx)
            if (ids.isEmpty()) return
            if (st.songId != artFor) {
                art = if (st.songId < 0) null else runCatching {
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, st.songId)
                    ctx.contentResolver.loadThumbnail(uri, Size(360, 360), null)
                }.getOrNull()
                artFor = st.songId
            }
            // 同じ Bitmap を使い回すので、大きさ違いのレイアウトが何枚あっても画像は 1 枚分しか送らない
            val views = mapOf(
                SizeF(50f, 30f) to build(ctx, R.layout.widget_player_s, st, art),
                SizeF(250f, 30f) to build(ctx, R.layout.widget_player, st, art),
                SizeF(110f, 110f) to build(ctx, R.layout.widget_player_sq, st, art),
                SizeF(240f, 110f) to build(ctx, R.layout.widget_player_l, st, art),
                SizeF(200f, 240f) to build(ctx, R.layout.widget_player_xl, st, art),
            )
            runCatching { AppWidgetManager.getInstance(ctx).updateAppWidget(ids, RemoteViews(views)) }
        }

        private fun build(ctx: Context, layout: Int, st: State, bmp: Bitmap?): RemoteViews {
            val v = RemoteViews(ctx.packageName, layout)
            v.setTextViewText(R.id.w_title, st.title.ifEmpty { "Rin Player" })
            v.setTextViewText(R.id.w_artist, st.artist)
            v.setViewVisibility(R.id.w_artist, if (st.artist.isEmpty()) View.GONE else View.VISIBLE)
            v.setTextViewText(R.id.w_up_next, "次: ${st.upNext}")
            v.setViewVisibility(R.id.w_up_next, if (st.upNext.isEmpty()) View.GONE else View.VISIBLE)
            if (bmp != null) v.setImageViewBitmap(R.id.w_art, bmp) else v.setImageViewResource(R.id.w_art, R.drawable.ic_w_note)
            if (layout == R.layout.widget_player_xl) {
                if (bmp != null) v.setImageViewBitmap(R.id.w_art_big, bmp)
                v.setViewVisibility(R.id.w_art_big, if (bmp != null) View.VISIBLE else View.GONE)
            }
            v.setImageViewResource(R.id.w_play, if (st.playing) R.drawable.ic_w_pause else R.drawable.ic_w_play)
            v.setContentDescription(R.id.w_play, if (st.playing) "一時停止" else "再生")

            v.setImageViewResource(R.id.w_repeat, if (st.repeat == Player.REPEAT_MODE_ONE) R.drawable.ic_w_repeat_one else R.drawable.ic_w_repeat)
            v.setInt(R.id.w_repeat, "setColorFilter", if (st.repeat == Player.REPEAT_MODE_OFF) OFF else ON)
            v.setContentDescription(R.id.w_repeat, when (st.repeat) {
                Player.REPEAT_MODE_ONE -> "1曲リピート"
                Player.REPEAT_MODE_ALL -> "キューをリピート"
                else -> "リピートしない"
            })
            v.setInt(R.id.w_shuffle, "setColorFilter", if (st.shuffle) ON else OFF)
            v.setContentDescription(R.id.w_shuffle, if (st.shuffle) "シャッフル：オン" else "シャッフル：オフ")
            v.setImageViewResource(R.id.w_fav, if (st.favorite) R.drawable.ic_w_fav else R.drawable.ic_w_fav_border)
            v.setInt(R.id.w_fav, "setColorFilter", if (st.favorite) ON else OFF)
            v.setContentDescription(R.id.w_fav, if (st.favorite) "お気に入りから外す" else "お気に入りに追加")

            val open = PendingIntent.getActivity(
                ctx, 10,
                Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            v.setOnClickPendingIntent(R.id.w_art, open)
            v.setOnClickPendingIntent(R.id.w_art_box, open)
            v.setOnClickPendingIntent(R.id.w_text, open)
            // 再開できる曲が無いときだけ、再生ボタンでアプリを開く
            v.setOnClickPendingIntent(R.id.w_play, if (st.canPlay) control(ctx, CMD_PLAY, 1) else open)
            v.setOnClickPendingIntent(R.id.w_prev, control(ctx, CMD_PREV, 2))
            v.setOnClickPendingIntent(R.id.w_next, control(ctx, CMD_NEXT, 3))
            v.setOnClickPendingIntent(R.id.w_shuffle, control(ctx, CMD_SHUFFLE, 4))
            v.setOnClickPendingIntent(R.id.w_repeat, control(ctx, CMD_REPEAT, 5))
            v.setOnClickPendingIntent(R.id.w_fav, control(ctx, CMD_FAV, 6))
            return v
        }

        private fun control(ctx: Context, cmd: String, code: Int): PendingIntent {
            val i = Intent(ctx, PlayerWidget::class.java).setAction(ACTION).putExtra(EXTRA_CMD, cmd)
            return PendingIntent.getBroadcast(ctx, 100 + code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}
