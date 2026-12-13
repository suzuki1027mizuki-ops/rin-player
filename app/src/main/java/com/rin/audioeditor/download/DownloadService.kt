package com.rin.audioeditor.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.rin.audioeditor.MainActivity

/** ダウンロード中にアプリを閉じても止まらないようにするためのサービス（通知に進み具合を出す）。 */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        startForeground(ID_PROGRESS, progressNotification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!Downloads.hasActive) stopSelf()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // dataSync は長時間動かせないので、時間切れになったら止める
        stopSelf()
    }

    companion object {
        private const val CHANNEL = "download"
        private const val ID_PROGRESS = 2001
        private const val ID_DONE = 2002
        private var running = false

        fun start(ctx: Context) {
            running = true
            ctx.startForegroundService(Intent(ctx, DownloadService::class.java))
        }

        /** 進み具合の通知を更新する。全部終わっていたらサービスを止めて完了通知を出す。 */
        fun refresh(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (Downloads.hasActive) {
                if (running) nm.notify(ID_PROGRESS, progressNotification(ctx))
                return
            }
            if (!running) return
            running = false
            ctx.stopService(Intent(ctx, DownloadService::class.java))
            val done = Downloads.tasks.count { it.status == DlStatus.DONE }
            val failed = Downloads.tasks.count { it.status == DlStatus.FAILED }
            ensureChannel(ctx)
            nm.notify(
                ID_DONE,
                Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("ダウンロードが終わりました")
                    .setContentText("完了 $done 件" + if (failed > 0) "・失敗 $failed 件" else "")
                    .setContentIntent(openIntent(ctx))
                    .setAutoCancel(true)
                    .build(),
            )
        }

        private fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "ダウンロード", NotificationManager.IMPORTANCE_LOW))
            }
        }

        private fun openIntent(ctx: Context) = PendingIntent.getActivity(
            ctx, 1,
            Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun progressNotification(ctx: Context): Notification {
            val t = Downloads.runningTask
            val waiting = Downloads.tasks.count { it.status == DlStatus.WAITING }
            val b = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(t?.title ?: "ダウンロード準備中")
                .setContentText((t?.message ?: "") + if (waiting > 0) "（ほか $waiting 件待ち）" else "")
                .setContentIntent(openIntent(ctx))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            val p = t?.progress ?: -1f
            if (p >= 0) b.setProgress(100, (p * 100).toInt(), false) else b.setProgress(0, 0, true)
            return b.build()
        }
    }
}
