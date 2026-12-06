package dev.relaydictate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Holds a microphone foreground service while a recording runs, so Android keeps delivering
 * audio even though no activity of ours is on screen.
 */
class RecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Dictation", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Relay Dictate is listening"
            },
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Listening…")
            .setContentText("Tap the tick on the bubble when you are done")
            .setOngoing(true)
            .build()
        try {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            // Recording still gets a chance; the accessibility service usually keeps mic access.
        }
        DictationService.instance?.onForegroundReady()
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "dictation"
        private const val ID = 1

        fun start(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, RecordingService::class.java))
            true
        } catch (e: Exception) {
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RecordingService::class.java))
        }
    }
}
