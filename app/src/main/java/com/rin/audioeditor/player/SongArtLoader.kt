package com.rin.audioeditor.player

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.util.concurrent.Executors

/**
 * 通知・ロック画面のジャケット画像。曲（MediaStore の音声）の URI が来たら、その曲に埋め込まれた画像を読む
 * （アルバムの画像を使うと、アルバムのタグが無い曲どうしで同じ画像になってしまう）。
 */
@UnstableApi
class SongArtLoader(ctx: Context) : BitmapLoader {
    private val app = ctx.applicationContext
    private val exec = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
    private val fallback = DataSourceBitmapLoader(app)

    override fun supportsMimeType(mimeType: String): Boolean = fallback.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = fallback.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
        if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
            exec.submit<Bitmap> { app.contentResolver.loadThumbnail(uri, Size(512, 512), null) }
        } else fallback.loadBitmap(uri)
}
