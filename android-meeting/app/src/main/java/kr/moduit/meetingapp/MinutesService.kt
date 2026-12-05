package kr.moduit.meetingapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * 회의록을 쓰는 동안 앱을 깨어 있게 하는 전경 서비스.
 * 다른 앱(카톡 등)으로 넘어가도 안드로이드가 앱을 얼리지 않게 해서, 작성이 끝까지 진행된다.
 * 끝나면 '회의록 완성' 푸시를 보낸다.
 */
class MinutesService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ONGOING_ID, build(this, "회의록 작성 중", intent?.getStringExtra("text") ?: "끝나면 알려 드릴게요", true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        return START_NOT_STICKY
    }

    companion object {
        private const val CH_WORK = "minutes_work"
        private const val CH_DONE = "minutes_done"
        private const val ONGOING_ID = 41
        private const val DONE_ID = 42

        private fun channels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_WORK, "회의록 작성 중", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "회의록 완성 알림", NotificationManager.IMPORTANCE_HIGH))
        }

        private fun build(ctx: Context, title: String, text: String, ongoing: Boolean, meetingId: Long = 0, tab: Int = 0): Notification {
            channels(ctx)
            // 누르면 앱 처음 화면이 아니라 그 회의의 해당 탭으로 연다
            val open = PendingIntent.getActivity(ctx, (meetingId % 100000).toInt() * 10 + tab,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra("meetingId", meetingId).putExtra("tab", tab),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Builder(ctx, if (ongoing) CH_WORK else CH_DONE)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title).setContentText(text)
                .setContentIntent(open).setOngoing(ongoing).setAutoCancel(!ongoing)
                .build()
        }

        fun start(ctx: Context, text: String) {
            try { ctx.startForegroundService(Intent(ctx, MinutesService::class.java).putExtra("text", text)) } catch (_: Exception) {}
        }

        /** 작업 끝: 진행 알림을 내리고 완성 푸시를 띄운다. */
        fun finish(ctx: Context, title: String, text: String, meetingId: Long = 0, tab: Int = 0) {
            try { ctx.stopService(Intent(ctx, MinutesService::class.java)) } catch (_: Exception) {}
            try { ctx.getSystemService(NotificationManager::class.java).notify((meetingId % 100000).toInt() + DONE_ID, build(ctx, title, text, false, meetingId, tab)) } catch (_: Exception) {}
        }
    }
}
