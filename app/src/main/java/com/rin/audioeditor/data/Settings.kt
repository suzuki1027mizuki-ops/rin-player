package com.rin.audioeditor.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

class Settings(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun d(key: String, def: Double) = sp.getString(key, null)?.toDoubleOrNull() ?: def
    private fun put(key: String, v: Double) = sp.edit().putString(key, v.toString()).apply()

    var saveTree: String?
        get() = sp.getString("saveTree", null)
        set(v) = sp.edit().putString("saveTree", v).apply()

    /** 登録済みのフェードイン秒数 n */
    var fadeInSec: Double
        get() = d("fadeInSec", 1.0)
        set(v) = put("fadeInSec", v)

    /** 登録済みのフェードアウト秒数 m */
    var fadeOutSec: Double
        get() = d("fadeOutSec", 3.0)
        set(v) = put("fadeOutSec", v)

    var silentDb: Double
        get() = d("silentDb", -60.0)
        set(v) = put("silentDb", v)

    var nearDb: Double
        get() = d("nearDb", -40.0)
        set(v) = put("nearDb", v)

    var silenceMinSec: Double
        get() = d("silenceMinSec", 0.125)
        set(v) = put("silenceMinSec", v)

    var minLoopSec: Double
        get() = d("minLoopSec", 5.0)
        set(v) = put("minLoopSec", v)

    /** ループ判定の厳しさ 0=ゆるい 1=標準 2=厳しい */
    var loopStrictness: Int
        get() = sp.getInt("loopStrictness", 1)
        set(v) = sp.edit().putInt("loopStrictness", v).apply()

    /** 保存先フォルダが設定済みで、今も書き込めるか。 */
    fun isSaveTreeUsable(): Boolean {
        val s = saveTree ?: return false
        val uri = Uri.parse(s)
        val perm = ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        if (!perm) return false
        val doc = runCatching { DocumentFile.fromTreeUri(ctx, uri) }.getOrNull() ?: return false
        return runCatching { doc.exists() && doc.isDirectory && doc.canWrite() }.getOrDefault(false)
    }

    fun setSaveTree(uri: Uri) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        // 以前のフォルダの権限は返しておく
        saveTree?.let { old ->
            if (old != uri.toString()) runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    Uri.parse(old),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        saveTree = uri.toString()
    }

    fun saveTreeLabel(): String {
        val s = saveTree ?: return "未設定"
        val uri = Uri.parse(s)
        val doc = runCatching { DocumentFile.fromTreeUri(ctx, uri) }.getOrNull()
        val name = doc?.name ?: uri.lastPathSegment ?: s
        return if (isSaveTreeUsable()) name else "$name（使用できません）"
    }
}
