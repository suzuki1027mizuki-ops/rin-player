package com.rin.audioeditor.ui

import android.graphics.Paint
import android.graphics.Path
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import com.rin.audioeditor.edit.Clip
import com.rin.audioeditor.edit.EditorController
import com.rin.audioeditor.edit.LoopInfo
import com.rin.audioeditor.edit.Markers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

val LOOP_COLORS = intArrayOf(
    0xFF42A5F5.toInt(), 0xFFAB47BC.toInt(), 0xFF66BB6A.toInt(),
    0xFFFFA726.toInt(), 0xFFEC407A.toInt(), 0xFF26C6DA.toInt(),
)

private const val MAX_LANES = 4

/** ループごとの表示段（重ならないように振り分ける）。 */
fun loopLanes(loops: List<LoopInfo>): IntArray {
    val lanes = IntArray(loops.size)
    val laneEnd = ArrayList<Double>()
    val order = loops.indices.sortedBy { loops[it].start }
    for (i in order) {
        val l = loops[i]
        val end = l.end
        var lane = laneEnd.indexOfFirst { it < l.start }
        if (lane < 0) {
            lane = laneEnd.size; laneEnd += end
        } else laneEnd[lane] = end
        lanes[i] = min(lane, MAX_LANES - 1)
    }
    return lanes
}

/**
 * 波形タイムライン。カーソルは中央に固定で、音声側をスライドさせる（iMovie と同じ）。
 * ドラッグ: スクロール / ピンチ: 時間方向の拡大縮小 / タップ: クリップ選択 / 長押し→ドラッグ: クリップ移動
 */
@Composable
fun TimelineView(ctrl: EditorController, modifier: Modifier = Modifier) {
    val density = LocalDensity.current.density
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    var flingJob by remember { mutableStateOf<Job?>(null) }
    val paints = remember { TimelinePaints(density) }
    val mm = remember { FloatArray(2) }
    val lines = remember { arrayOf(FloatArray(0)) }

    fun maxSpp(width: Int) = max(64.0, ctrl.length.toDouble() / max(1, width) * 4)
    val minSpp = 2.0

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged { sz ->
                if (ctrl.samplesPerPx <= 0.0 && sz.width > 0) {
                    ctrl.samplesPerPx = max(minSpp, ctrl.length.toDouble() / sz.width)
                }
            }
            .pointerInput(ctrl) {
                gestures(
                    ctrl = ctrl,
                    minSpp = minSpp,
                    maxSpp = { maxSpp(size.width) },
                    onDown = { flingJob?.cancel() },
                    onLongPressPicked = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                    onFling = { v ->
                        flingJob = scope.launch {
                            var last = 0f
                            AnimationState(0f, v).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                                val d = value - last
                                last = value
                                ctrl.setCursorClamped(ctrl.cursor - d * ctrl.samplesPerPx)
                            }
                        }
                    },
                )
            }
    ) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cursor = ctrl.cursor
        val spp = if (ctrl.samplesPerPx > 0) ctrl.samplesPerPx else 1000.0
        val clips = ctrl.clips
        val loops = Markers.visibleLoops(clips, ctrl.loops)
        val silence = ctrl.silence
        val selected = ctrl.selectedId
        val preview = ctrl.dragPreview
        val sr = ctrl.sampleRate
        val length = ctrl.length

        fun xOf(f: Double): Float = (cx + (f - cursor) / spp).toFloat()
        fun frameAt(x: Float): Double = cursor + (x - cx) * spp

        val rulerH = 20 * density
        val laneH = 12 * density
        val lanes = loopLanes(loops)
        val nLanes = if (loops.isEmpty()) 0 else (lanes.maxOrNull() ?: 0) + 1
        val clipTop = rulerH + nLanes * laneH + 4 * density
        val silH = 6 * density
        val clipBottom = h - silH - 3 * density

        drawIntoCanvas { canvasC ->
            val nc = canvasC.nativeCanvas
            nc.drawRect(0f, 0f, w, h, paints.background)

            // タイムラインの外側を暗く
            val xStart = xOf(0.0)
            val xEnd = xOf(length.toDouble())
            if (xStart > 0) nc.drawRect(0f, 0f, xStart, h, paints.outside)
            if (xEnd < w) nc.drawRect(xEnd, 0f, w, h, paints.outside)

            // 無音・ほぼ無音
            silence?.let { s ->
                for (r in s.near) {
                    val a = max(0f, xOf(r.start.toDouble())); val b = min(w, xOf(r.end.toDouble()))
                    if (b > a) {
                        nc.drawRect(a, clipTop, b, clipBottom, paints.nearOverlay)
                        nc.drawRect(a, h - silH, b, h, paints.nearStrip)
                    }
                }
                for (r in s.silent) {
                    val a = max(0f, xOf(r.start.toDouble())); val b = min(w, xOf(r.end.toDouble()))
                    if (b > a) {
                        nc.drawRect(a, clipTop, b, clipBottom, paints.silentOverlay)
                        nc.drawRect(a, h - silH, b, h, paints.silentStrip)
                    }
                }
            }

            // クリップ
            val drawOrder = clips.sortedBy { if (it.id == selected) 1 else 0 }
            val mid = (clipTop + clipBottom) / 2f
            val half = (clipBottom - clipTop) / 2f - 2 * density
            for (c0 in drawOrder) {
                val c = if (preview != null && preview.first == c0.id) {
                    c0.copy(tlStart = max(0L, c0.tlStart + preview.second))
                } else c0
                val x0 = xOf(c.tlStart.toDouble())
                val x1 = xOf(c.tlEnd.toDouble())
                if (x1 < 0 || x0 > w) continue
                val isSel = c.id == selected
                nc.drawRect(max(x0, -10f), clipTop, min(x1, w + 10f), clipBottom, if (isSel) paints.clipSelFill else paints.clipFill)

                // 波形
                val px0 = max(0, floor(x0).toInt())
                val px1 = min(w.toInt(), ceil(x1).toInt())
                val need = (px1 - px0 + 1) * 4
                if (lines[0].size < need) lines[0] = FloatArray(need)
                val buf = lines[0]
                var k = 0
                val len = c.length.toDouble()
                for (px in px0 until px1) {
                    val f0 = frameAt(px.toFloat())
                    val l0 = (f0 - c.tlStart).coerceIn(0.0, len)
                    val l1 = (f0 + spp - c.tlStart).coerceIn(0.0, len)
                    if (l1 <= l0) continue
                    val s0 = c.srcStart + l0.toLong()
                    val s1 = max(s0 + 1, c.srcStart + ceil(l1).toLong())
                    if (!ctrl.peaks.minMax(s0, s1, mm)) ctrl.pcm.minMaxRaw(s0, s1, mm)
                    val g = c.maxGainIn(l0, l1).toFloat()
                    val yTop = (mid - mm[1] * g * half).coerceIn(clipTop, clipBottom)
                    var yBot = (mid - mm[0] * g * half).coerceIn(clipTop, clipBottom)
                    if (yBot - yTop < 1f) yBot = yTop + 1f
                    buf[k++] = px + 0.5f; buf[k++] = yTop; buf[k++] = px + 0.5f; buf[k++] = yBot
                }
                if (k > 0) nc.drawLines(buf, 0, k, if (isSel) paints.waveSel else paints.wave)

                // フェードの音量線
                if (c.fadeIn != null || c.fadeOut != null) drawEnvelope(nc, c, ::xOf, clipTop, clipBottom, paints)

                // 枠と番号
                nc.drawRect(x0, clipTop, x1, clipBottom, if (isSel) paints.clipSelBorder else paints.clipBorder)
                val number = clips.indexOfFirst { it.id == c0.id } + 1
                if (x1 - x0 > 14 * density) {
                    nc.drawText("$number${gainLabel(c)}", max(x0, 0f) + 4 * density, clipTop + 12 * density, paints.clipLabel)
                }
            }

            // ループ
            for ((i, l) in loops.withIndex()) {
                val color = LOOP_COLORS[l.group % LOOP_COLORS.size]
                paints.loopLine.color = (color and 0x00FFFFFF) or 0xB0000000.toInt()
                paints.loopFill.color = (color and 0x00FFFFFF) or 0x55000000
                paints.loopText.color = color
                val laneTop = rulerH + lanes[i] * laneH
                var prevX: Float? = null
                for (pt in Markers.points(l, sr)) {
                    val pos = Markers.mapSource(clips, pt.pos)
                    if (pos.isEmpty()) {
                        prevX = null; continue
                    }
                    for (t in pos) {
                        val x = xOf(t)
                        if (prevX != null) {
                            val a = max(0f, min(prevX, x)); val b = min(w, max(prevX, x))
                            if (b > a) nc.drawRect(a, laneTop + 3 * density, b, laneTop + laneH - 3 * density, paints.loopFill)
                        }
                        if (x >= -40 && x <= w + 40) {
                            paints.loopLine.strokeWidth = if (pt.kind == 0) 2.5f * density else 1.5f * density
                            nc.drawLine(x, laneTop, x, clipBottom, paints.loopLine)
                            val label = when (pt.kind) {
                                0 -> "L${l.group + 1}"
                                1 -> "${pt.round}"
                                else -> "${pt.round}途中"
                            }
                            nc.drawText(label, x + 2 * density, laneTop + laneH - 2 * density, paints.loopText)
                        }
                        prevX = x
                    }
                }
            }

            // 目盛り
            drawRuler(nc, w, rulerH, sr, spp, ::frameAt, ::xOf, paints, density)

            // カーソル（中央固定）
            nc.drawLine(cx, 0f, cx, h, paints.cursor)
            val tri = Path().apply {
                moveTo(cx - 6 * density, 0f); lineTo(cx + 6 * density, 0f); lineTo(cx, 8 * density); close()
            }
            nc.drawPath(tri, paints.cursorFill)
        }
    }
}

private fun gainLabel(c: Clip): String = when {
    c.gain == 1.0 -> ""
    c.gain <= 0.0 -> "  無音"
    else -> String.format(Locale.US, "  %+.1fdB", c.gainDb)
}

private fun drawEnvelope(
    nc: android.graphics.Canvas,
    c: Clip,
    xOf: (Double) -> Float,
    top: Float,
    bottom: Float,
    paints: TimelinePaints,
) {
    val shape = c.copy(gain = 1.0)
    val len = c.length.toDouble()
    val pts = sortedSetOf(0.0, len)
    c.fadeIn?.let { pts += it.a.coerceIn(0.0, len); pts += it.b.coerceIn(0.0, len) }
    c.fadeOut?.let { pts += it.a.coerceIn(0.0, len); pts += it.b.coerceIn(0.0, len) }
    val p = Path()
    var first = true
    for (l in pts) {
        val x = xOf(c.tlStart + l)
        val y = bottom - (shape.gainAt(l) * (bottom - top - 4)).toFloat() - 2
        if (first) {
            p.moveTo(x, y); first = false
        } else p.lineTo(x, y)
    }
    nc.drawPath(p, paints.envelope)
}

private val STEPS = doubleArrayOf(0.001, 0.002, 0.005, 0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0, 15.0, 30.0, 60.0, 120.0, 300.0, 600.0)

private fun drawRuler(
    nc: android.graphics.Canvas,
    w: Float,
    rulerH: Float,
    sr: Int,
    spp: Double,
    frameAt: (Float) -> Double,
    xOf: (Double) -> Float,
    paints: TimelinePaints,
    density: Float,
) {
    nc.drawRect(0f, 0f, w, rulerH, paints.rulerBg)
    val pxPerSec = sr / spp
    val step = STEPS.firstOrNull { it * pxPerSec >= 70 * density } ?: 1200.0
    val t0 = floor(frameAt(0f) / sr / step) * step
    val t1 = frameAt(w) / sr
    val decimals = when {
        step < 0.01 -> 3
        step < 0.1 -> 2
        step < 1 -> 1
        else -> 0
    }
    var t = t0
    var guard = 0
    while (t <= t1 && guard++ < 500) {
        if (t >= -1e-9) {
            val x = xOf(t * sr)
            nc.drawLine(x, rulerH * 0.55f, x, rulerH, paints.tick)
            val label = if (t >= 60) {
                val m = floor(t / 60).toInt()
                String.format(Locale.US, "%d:%0${if (decimals > 0) decimals + 3 else 2}.${decimals}f", m, t - m * 60)
            } else String.format(Locale.US, "%.${decimals}f", t)
            nc.drawText(label, x + 2 * density, rulerH * 0.5f, paints.rulerText)
            // 半分の目盛り
            val xh = xOf((t + step / 2) * sr)
            nc.drawLine(xh, rulerH * 0.8f, xh, rulerH, paints.tick)
        }
        t += step
    }
}

private class TimelinePaints(d: Float) {
    val background = Paint().apply { color = 0xFF1B1B1B.toInt() }
    val outside = Paint().apply { color = 0xFF101010.toInt() }
    val clipFill = Paint().apply { color = 0xFF2E3D45.toInt() }
    val clipSelFill = Paint().apply { color = 0xFF3B5563.toInt() }
    val clipBorder = Paint().apply { color = 0xFF607D8B.toInt(); style = Paint.Style.STROKE; strokeWidth = 1 * d }
    val clipSelBorder = Paint().apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    val clipLabel = Paint().apply { color = 0xFFECEFF1.toInt(); textSize = 11 * d; isAntiAlias = true; isFakeBoldText = true }
    val wave = Paint().apply { color = 0xFF80CBC4.toInt(); strokeWidth = 1f }
    val waveSel = Paint().apply { color = 0xFFB2DFDB.toInt(); strokeWidth = 1f }
    val envelope = Paint().apply { color = 0xFFFFD54F.toInt(); style = Paint.Style.STROKE; strokeWidth = 2 * d; isAntiAlias = true }
    val silentOverlay = Paint().apply { color = 0x66E53935 }
    val nearOverlay = Paint().apply { color = 0x50FDD835 }
    val silentStrip = Paint().apply { color = 0xFFE53935.toInt() }
    val nearStrip = Paint().apply { color = 0xFFFDD835.toInt() }
    val loopLine = Paint().apply { isAntiAlias = true }
    val loopFill = Paint()
    val loopText = Paint().apply { textSize = 10 * d; isAntiAlias = true; isFakeBoldText = true }
    val rulerBg = Paint().apply { color = 0xFF262626.toInt() }
    val rulerText = Paint().apply { color = 0xFFB0BEC5.toInt(); textSize = 10 * d; isAntiAlias = true }
    val tick = Paint().apply { color = 0xFF78909C.toInt(); strokeWidth = 1 * d }
    val cursor = Paint().apply { color = 0xFFFF5252.toInt(); strokeWidth = 2 * d }
    val cursorFill = Paint().apply { color = 0xFFFF5252.toInt(); isAntiAlias = true }
}

private suspend fun PointerInputScope.gestures(
    ctrl: EditorController,
    minSpp: Double,
    maxSpp: () -> Double,
    onDown: () -> Unit,
    onLongPressPicked: () -> Unit,
    onFling: (Float) -> Unit,
) {
    val slop = viewConfiguration.touchSlop
    val lpTimeout = viewConfiguration.longPressTimeoutMillis
    fun frameAt(x: Float) = ctrl.cursor + (x - size.width / 2f) * ctrl.samplesPerPx

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        onDown()
        ctrl.stopPlayback()
        ctrl.isTouching = true
        val vt = VelocityTracker()
        vt.addPosition(down.uptimeMillis, down.position)
        try {
            // 1 = タップ, 2 = スクロール, 3 = ピンチ, null = 長押し
            val decision = withTimeoutOrNull(lpTimeout) {
                var res = 0
                while (res == 0) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.isEmpty()) {
                        res = 1
                    } else if (pressed.size >= 2) {
                        res = 3
                    } else {
                        val ch = pressed[0]
                        vt.addPosition(ch.uptimeMillis, ch.position)
                        if ((ch.position - down.position).getDistance() > slop) res = 2
                    }
                }
                res
            }

            suspend fun AwaitPointerEventScope.zoom() {
                var prev = -1f
                while (true) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.size < 2) break
                    val d = (pressed[0].position - pressed[1].position).getDistance()
                    if (prev > 0f && d > 0f) {
                        ctrl.samplesPerPx = (ctrl.samplesPerPx * prev / d).coerceIn(minSpp, maxSpp())
                    }
                    prev = d
                    pressed.forEach { it.consume() }
                }
                // 指が全部離れるまで待つ（片方残った指で急にスクロールしないように）
                while (awaitPointerEvent().changes.any { it.pressed }) {
                    // 待つだけ
                }
            }

            suspend fun AwaitPointerEventScope.pan() {
                while (true) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    if (pressed.size >= 2) {
                        zoom(); return
                    }
                    val ch = pressed[0]
                    val dx = ch.positionChange().x
                    ctrl.setCursorClamped(ctrl.cursor - dx * ctrl.samplesPerPx)
                    vt.addPosition(ch.uptimeMillis, ch.position)
                    ch.consume()
                }
                val v = vt.calculateVelocity().x
                if (abs(v) > 300f) onFling(v)
            }

            suspend fun AwaitPointerEventScope.move(id: Long) {
                var total = 0f
                val clip = ctrl.clips.firstOrNull { it.id == id } ?: return
                while (true) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    val ch = pressed[0]
                    total += ch.positionChange().x
                    val delta = max(-clip.tlStart, (total * ctrl.samplesPerPx).roundToLong())
                    ctrl.dragPreview = id to delta
                    ch.consume()
                }
                val delta = max(-clip.tlStart, (total * ctrl.samplesPerPx).roundToLong())
                ctrl.commitMove(id, delta)
            }

            when (decision) {
                1 -> ctrl.selectAt(frameAt(down.position.x))
                2 -> pan()
                3 -> zoom()
                else -> {
                    val id = ctrl.pickForMove(frameAt(down.position.x))
                    if (id != null) {
                        onLongPressPicked()
                        move(id)
                    } else pan()
                }
            }
        } finally {
            ctrl.isTouching = false
            ctrl.dragPreview = null
        }
    }
}
