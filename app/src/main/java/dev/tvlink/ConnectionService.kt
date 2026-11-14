package dev.tvlink

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service held while connected to a TV. Without it the system cuts a backgrounded
 * app's network after a few seconds (seen in user logs: "Broken pipe" ~5 s after going to the
 * background on HyperOS), dropping the connection every time the user switches apps.
 * The ongoing notification also offers "断开".
 */
class ConnectionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            Diag.i(TAG, "disconnect from notification")
            TvLink.disconnect()
            return START_NOT_STICKY
        }
        val tvName = intent?.getStringExtra(EXTRA_TV_NAME) ?: "电视"
        val notification = notification(tvName)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun notification(tvName: String): android.app.Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "电视连接", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "连接电视时显示，保持后台连接不断开"
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnect = PendingIntent.getService(
            this, 1,
            Intent(this, ConnectionService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tv)
            .setContentTitle("已连接 $tvName")
            .setContentIntent(open)
            .addAction(0, "断开", disconnect)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val TAG = "ConnectionService"
        private const val CHANNEL_ID = "connection"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_DISCONNECT = "dev.tvlink.DISCONNECT"
        private const val EXTRA_TV_NAME = "tv_name"

        /** Starts (or updates) the service for a live connection. */
        fun start(context: Context, tvName: String) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ConnectionService::class.java).putExtra(EXTRA_TV_NAME, tvName),
                )
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException when this happens in the background.
                Diag.w(TAG, "could not start foreground service", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConnectionService::class.java))
        }
    }
}
