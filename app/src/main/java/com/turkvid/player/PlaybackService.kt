package com.turkvid.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

// Arka planda çalarken bildirim gösterir; oynatıcı MainActivity'de kalır.
class PlaybackService : Service() {
    companion object {
        var onStopRequest: (() -> Unit)? = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            onStopRequest?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("play", "Arka planda çalma", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, PlaybackService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "play") else Notification.Builder(this)
        val note = builder.setSmallIcon(R.drawable.ic_play)
            .setContentTitle(intent?.getStringExtra("title") ?: "Oynatılıyor")
            .setContentText("Arka planda çalıyor")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(R.drawable.ic_pause, "Durdur", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, note)
        return START_NOT_STICKY
    }

    // Uygulama son kullanılanlardan silinince çalma da biter.
    override fun onTaskRemoved(rootIntent: Intent?) {
        onStopRequest?.invoke()
        stopSelf()
    }
}
