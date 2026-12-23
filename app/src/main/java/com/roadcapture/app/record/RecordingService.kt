package com.roadcapture.app.record

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.roadcapture.app.R
import com.roadcapture.app.RoadApp
import com.roadcapture.app.ui.MainActivity

class RecordingService : Service(), RecordingController.Host {
    private var wakeLock: PowerManager.WakeLock? = null

    private val controller: RecordingController
        get() = (application as RoadApp).controller

    override fun onCreate() {
        super.onCreate()
        createChannel()
        controller.host = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> controller.requestStop("user")
            ACTION_MARK -> controller.mark()
            else -> {
                startInForeground("Starting")
                acquireWakeLock()
                controller.onForegroundStarted()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (controller.host === this) controller.host = null
        controller.requestStop("service_destroyed")
        releaseWakeLock()
        super.onDestroy()
    }

    override fun updateStatus(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onRecordingEnded() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startInForeground(text: String) {
        startForeground(
            NOTIFICATION_ID,
            buildNotification(text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Road Capture")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW)
        channel.description = "Shown while a drive is being recorded"
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "roadcapture:record").apply {
            setReferenceCounted(false)
            acquire(12L * 60L * 60L * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: RuntimeException) {
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.roadcapture.app.START"
        const val ACTION_STOP = "com.roadcapture.app.STOP"
        const val ACTION_MARK = "com.roadcapture.app.MARK"
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 42
    }
}
