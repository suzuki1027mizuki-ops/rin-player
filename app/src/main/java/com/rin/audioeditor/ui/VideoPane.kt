package com.rin.audioeditor.ui

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.rin.audioeditor.edit.EditOps
import com.rin.audioeditor.edit.EditorController
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 映像をカーソル位置（の元動画の時刻）に合わせる係。
 *
 * 音は PlaybackEngine が鳴らすので、こちらは音声トラックを使わず映像だけを再生する。
 * 再生中のずれは再生速度をわずかに変えて吸収し、シークは大きく飛んだときだけにする
 * （シークのたびにデコードがやり直しになるので、繰り返すと映像がコマ落ちし続けてしまう）。
 */
@OptIn(UnstableApi::class)
class VideoSync(ctx: Context, uri: String) {
    var failed by mutableStateOf(false); private set
    var aspect by mutableFloatStateOf(16f / 9f); private set

    private var seekAt = 0L
    private var pending = false
    /** シークの結果待ち（このあいだは毎フレーム見る） */
    val busy: Boolean get() = pending
    private var rendered = false
    private var lastTarget = Long.MIN_VALUE
    private var exactDone = true
    /** 正確なシークにかかる時間の目安（ms） */
    private var seekCost = 150.0
    private var lastMap = 0.0
    private var driftWait = 5000L
    private var checkAt = 0L
    private var checkRendered = 0
    private var checkDropped = 0
    private var slowUntil = 0L
    private var recoveries = 0
    private var recoverAt = 0L
    private var recoverWait = 1000L
    private var healthySince = 0L
    /** 映像を音よりわずかに遅らせる量（ms）。端末の処理が間に合わないときだけ増える。 */
    private var bias = 0L
    private var speed = 1f
    private var logAt = 0L
    private var logCount = 0
    private var seeks = 0
    private var retries = 0

    val player: ExoPlayer = ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)).build().apply {
        trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = true
            }

            override fun onVideoSizeChanged(s: VideoSize) {
                if (s.width > 0 && s.height > 0) aspect = s.width * s.pixelWidthHeightRatio / s.height
            }

            override fun onRenderedFirstFrame() {
                rendered = true
            }
        })
        setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
        prepare()
    }

    private fun seek(ms: Long, exact: Boolean, now: Long) {
        val dur = player.duration
        var to = if (dur > 0) ms.coerceIn(0, max(0, dur - 1)) else max(0, ms)
        // 今と同じ位置へのシークはプレーヤーが無視する（絵が描き直されない）ので 1ms ずらす
        if (to == player.currentPosition) to = if (to > 0) to - 1 else 1
        player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        rendered = false
        player.seekTo(to)
        pending = true
        seekAt = now
        exactDone = exact
        seeks++
    }

    private fun setSpeed(v: Float) {
        if (abs(v - speed) < 0.01f) return
        speed = v
        player.setPlaybackSpeed(v)
    }

    /**
     * コマが「表示に間に合わない」として捨てられ続けているか。
     * デコードがわずかに遅れたまま実時間と同じ速さで進むと、ずっと全コマが遅刻扱いになり、
     * 保険の 0.1 秒に1コマしか出なくなる（9fps ほどで固まり、開き直すまで戻らない）。
     */
    private fun isFallingBehind(now: Long): Boolean {
        if (now - checkAt < 400) return false
        val dc = player.videoDecoderCounters
        val r = dc?.renderedOutputBufferCount ?: 0
        val d = dc?.droppedBufferCount ?: 0
        val late = now - checkAt < 800 && d - checkDropped >= 4 && d - checkDropped > r - checkRendered
        // 効かない（端末の性能が足りない）ときに繰り返さないよう、間隔を伸ばしていく。しばらく順調なら元に戻す
        if (late) healthySince = now
        else if (now - healthySince > 5000) recoverWait = 1000
        val bad = late && now - recoverAt > recoverWait
        checkAt = now
        checkRendered = r
        checkDropped = d
        return bad
    }

    /** 画面の更新ごとに呼ぶ。 */
    fun tick(c: EditorController) {
        val now = SystemClock.uptimeMillis()
        if (pending) {
            val t = now - seekAt
            if (rendered) {
                if (exactDone) seekCost = seekCost * 0.7 + t * 0.3
                pending = false
                retries = 0
            } else if (t > 1500) {
                // 絵が出ないまま終わった。一時停止中は放っておくと黒いままなので、もう一度描かせる
                pending = false
                if (retries++ < 8) lastTarget = Long.MIN_VALUE
            }
        }
        val cur = c.cursor
        val clip = EditOps.topClipAt(c.clips, cur)
        if (clip == null) {
            if (player.playWhenReady) player.pause()
            return
        }
        val src = ((clip.srcStart + (cur - clip.tlStart)) * 1000.0 / c.sampleRate).toLong() + c.source.audioStartUs / 1000
        val map = (clip.srcStart - clip.tlStart) * 1000.0 / c.sampleRate
        if (c.isPlaying) {
            // クリップの境目で元動画の時刻が飛んだか。再生位置の進み方で判断すると、処理が重いときの揺れを
            // 「飛んだ」と誤解してシークを繰り返してしまうので、クリップと元動画の対応が変わったかで見る
            val jumped = abs(map - lastMap) > 50
            if (!player.playWhenReady) {
                // 一時停止中にもう同じ位置の絵が出ていれば、シークせずそのまま再生する
                if (abs(player.currentPosition - src) > 60) seek(src, true, now)
                player.play()
                driftWait = 5000
            } else if (jumped) {
                // シークにかかる時間のぶん先を狙う
                setSpeed(1f)
                seek(src + seekCost.toLong().coerceAtMost(800), true, now)
            } else if (!pending) {
                val drift = (player.currentPosition - (src - bias)).toDouble()
                if (abs(drift) > 3000 && now - seekAt > driftWait) {
                    // よほどずれたときだけシークで直す。効かない端末で繰り返さないよう、間隔を伸ばしていく
                    setSpeed(1f)
                    seek(src, true, now)
                    driftWait = min(driftWait * 2, 60_000)
                } else if (isFallingBehind(now)) {
                    // 映像の時計を一瞬だけ遅らせて、デコードに追いつかせる
                    bias = min(bias + 40, 120)
                    slowUntil = now + 300
                    recoverAt = now
                    recoverWait = min(recoverWait * 2, 30_000)
                    recoveries++
                    setSpeed(0.7f)
                } else if (now < slowUntil) {
                    // 待つ
                } else {
                    val want = when {
                        abs(drift) > 400 -> 0.25f
                        abs(drift) > 200 -> 0.1f
                        abs(drift) > 80 -> 0.03f
                        else -> 0f
                    }
                    // 速度の変更も映像側の負担になるので、ずれが目立つ間だけ一定の速度で寄せる
                    if (want > 0f) setSpeed(if (drift > 0) 1f - want else 1f + want)
                    else if (if (speed < 1f) drift < 15 else drift > -15) setSpeed(1f)
                }
            }
            lastTarget = src
        } else {
            if (player.playWhenReady) {
                player.pause()
                setSpeed(1f)
                lastTarget = Long.MIN_VALUE
            }
            // 前のシークの絵が出るまで次のシークを出さない（出し続けると、いつまでも絵が変わらない）
            if (!pending && (lastTarget == Long.MIN_VALUE || abs(src - lastTarget) > 10)) {
                seek(src, !c.isTouching || seekCost < 160, now)
                lastTarget = src
            } else if (!pending && !c.isTouching && !exactDone) {
                seek(src, true, now)
                lastTarget = src
            }
        }
        lastMap = map

        if (now - logAt >= 1000 && Log.isLoggable(TAG, Log.DEBUG)) {
            val dc = player.videoDecoderCounters
            val n = dc?.renderedOutputBufferCount ?: 0
            Log.d(TAG, "rendered=${n - logCount}/s drift=${player.currentPosition - src}ms speed=$speed seeks=$seeks dropped=${dc?.droppedBufferCount} skippedIn=${dc?.skippedInputBufferCount} recov=$recoveries bias=$bias init=${dc?.decoderInitCount} playing=${c.isPlaying} seekCost=${seekCost.toInt()}")
            logAt = now
            logCount = n
        }
    }

    fun attach(v: SurfaceView) {
        player.setVideoSurfaceView(v)
        // 表示先が作り直されると絵が消え、一時停止中は次のコマが来ないので黒いままになる。もう一度同じ位置を描かせる
        v.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                lastTarget = Long.MIN_VALUE
                pending = false
                retries = 0
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })
    }

    fun release() = player.release()

    private companion object {
        const val TAG = "RinVideo"
    }
}

/** 動画の表示。ピンチで拡大、拡大中はドラッグで移動、ダブルタップで元に戻す。はみ出た所は見えない。 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPane(c: EditorController) {
    val ctx = LocalContext.current
    val sync = remember { VideoSync(ctx, c.source.uri) }
    DisposableEffect(sync) { onDispose { sync.release() } }
    LaunchedEffect(sync) {
        while (true) {
            if (!c.isPlaying && !sync.busy) {
                // 止まっていて絵も出ているときは、カーソルが動くまで待つ（電池のため毎フレームは回さない）
                val cur = c.cursor
                val clips = c.clips
                withTimeoutOrNull(1000) {
                    snapshotFlow { Triple(c.cursor, c.clips, c.isPlaying) }.first { it.first != cur || it.second !== clips || it.third }
                }
            }
            withFrameMillis { }
            sync.tick(c)
        }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(210.dp).background(Color.Black).clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val paneW = with(density) { maxWidth.toPx() }
        val paneH = with(density) { maxHeight.toPx() }
        val w = if (sync.aspect > paneW / paneH) paneW else paneH * sync.aspect
        val h = w / sync.aspect
        fun clamp(o: Offset, s: Float): Offset {
            val mx = max(0f, (w * s - paneW) / 2)
            val my = max(0f, (h * s - paneH) / 2)
            return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
        }
        val place by rememberUpdatedState(::clamp)
        // SurfaceView は画面の UI とは別に描画されるので、UI が忙しくても映像のコマ落ちが起きにくい。
        // ウィンドウの下に置かれ、clipToBounds された範囲だけ穴が開くので、はみ出た所は見えない。
        AndroidView(
            factory = { SurfaceView(it).also { v -> sync.attach(v) } },
            modifier = Modifier
                .layout { m, cons ->
                    val sw = (w * scale).roundToInt()
                    val sh = (h * scale).roundToInt()
                    val pl = m.measure(Constraints.fixed(sw, sh))
                    layout(cons.maxWidth, cons.maxHeight) {
                        pl.place((cons.maxWidth - sw) / 2 + offset.x.roundToInt(), (cons.maxHeight - sh) / 2 + offset.y.roundToInt())
                    }
                },
        )
        // 操作はパネル全体で受ける
        Box(
            Modifier
                .matchParentSize()
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { p ->
                        if (scale > 1f) {
                            scale = 1f; offset = Offset.Zero
                        } else {
                            scale = 2.5f
                            val center = Offset(size.width / 2f, size.height / 2f)
                            offset = place((center - p) * (scale - 1f), scale)
                        }
                    })
                }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val s = (scale * zoom).coerceIn(1f, 10f)
                        val p = centroid - Offset(size.width / 2f, size.height / 2f)
                        // つまんだ所が動かないように拡大する
                        offset = place(p + (offset - p) * (s / scale) + pan, s)
                        scale = s
                    }
                },
        )
        if (scale > 1.01f) {
            Text(
                String.format(Locale.US, "×%.1f 戻す", scale),
                color = Color.White,
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .background(Color(0x99000000))
                    .clickable { scale = 1f; offset = Offset.Zero }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        if (sync.failed) Text("動画を読み込めません（音声の編集はできます）", color = Color.White, fontSize = 13.sp)
    }
}
