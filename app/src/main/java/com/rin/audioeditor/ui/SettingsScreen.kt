package com.rin.audioeditor.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rin.audioeditor.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(settings: Settings, onClose: () -> Unit) {
    BackHandler { onClose() }
    var version by remember { mutableIntStateOf(0) }
    var folderLabel by remember { mutableStateOf("") }
    LaunchedEffect(version) { folderLabel = withContext(Dispatchers.IO) { settings.saveTreeLabel() } }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            settings.setSaveTree(uri)
            version++
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("設定") },
                    navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
                )
            },
        ) { pad ->
            Column(
                Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            ) {
                Section("保存先")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(folderLabel, Modifier.weight(1f))
                    FilledTonalButton(onClick = { treeLauncher.launch(null) }) { Text("フォルダを選ぶ") }
                }
                Hint("書き出しは毎回このフォルダに確認なしで保存します。")

                Section("フェード（ボタンで使う秒数）")
                NumberField("フェードイン n", "秒", settings.fadeInSec, { it > 0 && it <= 600 }) { settings.fadeInSec = it }
                NumberField("フェードアウト m", "秒", settings.fadeOutSec, { it > 0 && it <= 600 }) { settings.fadeOutSec = it }

                Section("無音の表示")
                NumberField("無音（赤）のしきい値", "dB", settings.silentDb, { it < 0 && it >= -120 }) { settings.silentDb = it }
                NumberField("ほぼ無音（黄）のしきい値", "dB", settings.nearDb, { it < 0 && it >= -120 }) { settings.nearDb = it }
                NumberField("色を付ける最短の長さ", "秒", settings.silenceMinSec, { it >= 0.01 && it <= 60 }) { settings.silenceMinSec = it }
                Hint("ピーク音量がしきい値より小さい部分に色を付けます。")

                Section("ループ検出")
                NumberField("検出する最短の周期", "秒", settings.minLoopSec, { it >= 1 && it <= 600 }) { settings.minLoopSec = it }
                var strict by remember { mutableIntStateOf(settings.loopStrictness) }
                Text("判定の厳しさ", fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ゆるい", "標準", "厳しい").forEachIndexed { i, name ->
                        FilterChip(selected = strict == i, onClick = { strict = i; settings.loopStrictness = i }, label = { Text(name) })
                    }
                }
                Hint("違うのに同じと判定されるなら「厳しい」、あるはずのループが出ない・効果音や声が重なった録音なら「ゆるい」にしてください。")
                Hint("変更は次に読み込むファイルから使われます。開いているプロジェクトは編集画面のメニュー「ループを再検出」で反映できます。")
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title,
        Modifier.padding(top = 20.dp, bottom = 6.dp),
        color = MaterialTheme.colorScheme.primary,
        fontSize = 14.sp,
    )
}

@Composable
private fun Hint(text: String) {
    Text(text, fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun NumberField(label: String, unit: String, initial: Double, valid: (Double) -> Boolean, onChange: (Double) -> Unit) {
    var text by remember { mutableStateOf(fmtShort(initial)) }
    val v = text.trim().toDoubleOrNull()
    val ok = v != null && valid(v)
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            val nv = it.trim().toDoubleOrNull()
            if (nv != null && valid(nv)) onChange(nv)
        },
        label = { Text(label) },
        suffix = { Text(unit) },
        isError = !ok,
        supportingText = if (!ok) ({ Text("この値は使えません") }) else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    )
}
