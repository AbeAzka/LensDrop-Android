package com.indodevstudio.lensdrop.services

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
import com.indodevstudio.lensdrop.MainActivity
import com.indodevstudio.lensdrop.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class TransferForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "lensdrop_transfer_channel"
        const val NOTIFICATION_ID = 4031
        const val ACTION_START = "com.indodevstudio.lensdrop.action.START_TRANSFER"
        const val ACTION_UPDATE = "com.indodevstudio.lensdrop.action.UPDATE_TRANSFER"
        const val ACTION_CANCEL = "com.indodevstudio.lensdrop.action.CANCEL_TRANSFER"
        const val ACTION_STOP = "com.indodevstudio.lensdrop.action.STOP_TRANSFER"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_PROGRESS = "extra_progress"
        const val EXTRA_MAX = "extra_max"

        private val _isCancelled = MutableStateFlow(false)
        val isCancelled = _isCancelled.asStateFlow()

        fun resetCancelFlag() {
            _isCancelled.value = false
        }

        fun startOrUpdate(context: Context, title: String, current: Int, max: Int) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = if (current == 0) ACTION_START else ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_PROGRESS, current)
                putExtra(EXTRA_MAX, max)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TransferForegroundService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                _isCancelled.value = true
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, ACTION_UPDATE -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "LensDrop Transferring..."
                val current = intent.getIntExtra(EXTRA_PROGRESS, 0)
                val max = intent.getIntExtra(EXTRA_MAX, 100)
                val notification = buildNotification(title, current, max)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(title: String, current: Int, max: Int) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("LensDrop Studio")
            .setContentText(title)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(max.coerceAtLeast(1), current.coerceIn(0, max.coerceAtLeast(1)), max <= 0)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.btn_cancel),
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, TransferForegroundService::class.java).apply {
                        action = ACTION_CANCEL
                    },
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LensDrop Media Transfer",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress while transferring and syncing camera media"
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }
}