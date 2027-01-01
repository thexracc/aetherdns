package app.aetherdns.vpn

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.aetherdns.MainActivity
import app.aetherdns.R

/**
 * Foreground notification and one-shot error notification owner. The ongoing
 * notification exposes only the resolver name (hidden on the lock screen) and
 * immutable explicit PendingIntents for Disconnect and Open app.
 */
class AndroidVpnNotifier(private val service: AetherVpnService) : VpnNotifier {
    private val manager: NotificationManager =
        service.getSystemService(NotificationManager::class.java)
    @Volatile
    private var channelsCreated = false

    fun createChannels() {
        if (channelsCreated) return
        val status = NotificationChannel(
            CHANNEL_STATUS,
            service.getString(R.string.notification_channel_status_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = service.getString(R.string.notification_channel_status_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        val errors = NotificationChannel(
            CHANNEL_ERROR,
            service.getString(R.string.notification_channel_error_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = service.getString(R.string.notification_channel_error_description)
        }
        manager.createNotificationChannel(status)
        manager.createNotificationChannel(errors)
        channelsCreated = true
    }

    override fun startConnecting() {
        createChannels()
        val notification = buildStatusNotification(service.getString(R.string.notification_connecting))
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(service, NOTIFICATION_ID, notification, type)
    }

    override fun updateConnected(resolverName: String) {
        updateStatusNotification(service.getString(R.string.notification_connected, resolverName))
    }

    override fun updateWaitingForNetwork() {
        updateStatusNotification(service.getString(R.string.notification_waiting_network))
    }

    @SuppressLint("MissingPermission")
    override fun notifyError() {
        createChannels()
        if (!canPostNotifications()) return
        val openPending = PendingIntent.getActivity(
            service,
            REQUEST_OPEN_ERROR,
            openAppIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(service, CHANNEL_ERROR)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(service.getString(R.string.notification_error_title))
            .setContentText(service.getString(R.string.notification_error_text))
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        try {
            manager.notify(ERROR_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Notification permission can be revoked at any time.
        }
    }

    override fun stopForeground() {
        ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun stopSelf() {
        service.stopSelf()
    }

    @SuppressLint("MissingPermission")
    private fun updateStatusNotification(text: String) {
        if (!canPostNotifications()) return
        try {
            manager.notify(NOTIFICATION_ID, buildStatusNotification(text))
        } catch (_: SecurityException) {
            // Foreground notification still carries the system VPN indicator.
        }
    }

    private fun buildStatusNotification(text: String): Notification {
        val openPending = PendingIntent.getActivity(
            service,
            REQUEST_OPEN,
            openAppIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPending = PendingIntent.getService(
            service,
            REQUEST_STOP,
            VpnServiceActions.stopIntent(service),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification,
            service.getString(R.string.notification_disconnect),
            stopPending,
        ).build()
        return NotificationCompat.Builder(service, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(service.getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openPending)
            .addAction(stopAction)
            .build()
    }

    private fun openAppIntent(): Intent =
        Intent(service, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun canPostNotifications(): Boolean =
        ContextCompat.checkSelfPermission(service, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val CHANNEL_STATUS = "vpn_status"
        const val CHANNEL_ERROR = "vpn_errors"
        const val NOTIFICATION_ID = 1001
        const val ERROR_NOTIFICATION_ID = 1002
        private const val REQUEST_OPEN = 10
        private const val REQUEST_STOP = 11
        private const val REQUEST_OPEN_ERROR = 12
    }
}
