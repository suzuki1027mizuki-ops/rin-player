package com.rin.audioeditor.ui.player

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlin.math.abs

enum class SwipeAxis { Horizontal, Vertical }

/**
 * 縦か横のスワイプを受け取る。最初に動いた向きで縦横を決め、受け取らない向きなら何もしない
 * （一覧の縦スクロールなど、ほかの操作に任せる）。タップはそのまま子に届く。
 * onDrag はずれた量（px）、onEnd はその向きの速さ（px/秒）。
 */
@Composable
fun Modifier.swipe(
    horizontal: Boolean,
    vertical: Boolean,
    onDrag: (SwipeAxis, Float) -> Unit,
    onEnd: (SwipeAxis, Float) -> Unit,
): Modifier {
    // 画面が描き直されても、動いている指の処理は最新の onDrag / onEnd を呼ぶ
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    return pointerInput(horizontal, vertical) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val vt = VelocityTracker()
        vt.addPosition(down.uptimeMillis, down.position)
        var axis: SwipeAxis? = null
        var total = Offset.Zero
        val slop = viewConfiguration.touchSlop
        while (true) {
            val ev = awaitPointerEvent()
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
            if (!ch.pressed) break
            // ほかの操作（並べ替えのつまみなど）が先に取ったら手を出さない
            if (axis == null && ch.isConsumed) return@awaitEachGesture
            vt.addPosition(ch.uptimeMillis, ch.position)
            val d = ch.positionChange()
            val a = axis
            if (a == null) {
                total += d
                if (total.getDistance() > slop) {
                    val dir = if (abs(total.x) > abs(total.y)) SwipeAxis.Horizontal else SwipeAxis.Vertical
                    if ((dir == SwipeAxis.Horizontal && !horizontal) || (dir == SwipeAxis.Vertical && !vertical)) return@awaitEachGesture
                    axis = dir
                    ch.consume()
                }
            } else {
                ch.consume()
                drag(a, if (a == SwipeAxis.Horizontal) d.x else d.y)
            }
        }
        axis?.let {
            val v = vt.calculateVelocity()
            end(it, if (it == SwipeAxis.Horizontal) v.x else v.y)
        }
    }
    }
}
