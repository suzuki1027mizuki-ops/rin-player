package com.rin.audioeditor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.edit.Clip
import java.util.Locale
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

private const val MIN_DB = -40.0
private const val MAX_DB = 20.0

/** クリップの音量を dB で変える。いちばん下まで下げると無音。peak はクリップ内の元の最大音量（0〜1）。 */
@Composable
fun VolumeDialog(clip: Clip, number: Int, peak: Double, onConfirm: (Double) -> Unit, onDismiss: () -> Unit) {
    var db by remember { mutableDoubleStateOf(if (clip.gain <= 0.0) MIN_DB else (round(clip.gainDb * 10) / 10).coerceIn(MIN_DB, MAX_DB)) }
    fun put(v: Double) {
        db = (round(v * 10) / 10).coerceIn(MIN_DB, MAX_DB)
    }
    val mute = db <= MIN_DB
    val peakDb = if (peak > 0) 20 * log10(peak) else -120.0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("クリップ${number}の音量") },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (mute) "無音" else String.format(Locale.US, "%+.1f dB", db), fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Slider(value = db.toFloat(), onValueChange = { put(round(it * 2.0) / 2) }, valueRange = MIN_DB.toFloat()..MAX_DB.toFloat())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(onClick = { put(db - 1) }) { Text("−1") }
                    TextButton(onClick = { put(db - 0.1) }) { Text("−0.1") }
                    TextButton(onClick = { put(0.0) }) { Text("0") }
                    TextButton(onClick = { put(db + 0.1) }) { Text("+0.1") }
                    TextButton(onClick = { put(db + 1) }) { Text("+1") }
                }
                if (!mute && db + peakDb > 0.05) {
                    Text(String.format(Locale.US, "音割れします（最大 %+.1f dB）", db + peakDb), color = Color(0xFFFF8A80), fontSize = 13.sp)
                }
                if (peak > 0) {
                    TextButton(onClick = { put(floor(-peakDb * 10) / 10) }) { Text("音割れしない最大にする") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(if (mute) 0.0 else if (db == 0.0) 1.0 else 10.0.pow(db / 20)) }) { Text("決定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}
