package ca.silljer.lbzbalance

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * Does nothing itself. While it runs, Android leaves the app's process alone when another app is on screen, so the
 * [Recorder] can keep reading. Its notification leads back to the app and can stop the run.
 */
class ReadingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) (application as LbzApp).recorder.stop()
        else startForeground(1, notification())
        return START_NOT_STICKY
    }

    /** Swiping the app away means stop. */
    override fun onTaskRemoved(rootIntent: Intent?) = (application as LbzApp).recorder.stop()

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Reading balance rates", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ReadingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return builder
            .setSmallIcon(R.drawable.ic_reading)
            .setContentTitle("Reading balance rates")
            .setContentText("The vLinker is in use. Stop before opening Car Scanner.")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "reading"
        private const val ACTION_STOP = "stop"

        /** Call while the app is on screen: Android does not let an app out of sight start one of these. */
        fun start(context: Context) {
            context.startService(Intent(context, ReadingService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ReadingService::class.java))
        }
    }
}
