package com.compsaan.madar

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Madar push notifications, in Madar identity throughout:
 * black/yellow accent (#FFB800), Madar small icon, compact external text
 * (short outside, full text lives in the in-app bell), tap opens the bell.
 * No foreground toast: external notification + bell only, exactly once each
 * (deduplicated here by notification_id, and in the bell by the server row).
 */
class MadarMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_TOKEN, token).apply()
        MainActivity.pendingPushToken = token
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val title = data["title"] ?: message.notification?.title ?: "Madar"
        val body = data["body"] ?: message.notification?.body ?: ""
        val link = data["link"] ?: ""
        val notificationId = data["notification_id"] ?: message.messageId ?: ""

        // Exactly once externally: ignore a redelivered notification_id.
        if (notificationId.isNotEmpty()) {
            val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val seen = prefs.getStringSet(KEY_SEEN, emptySet()) ?: emptySet()
            if (seen.contains(notificationId)) return
            val updated = (seen + notificationId).toList().takeLast(200).toSet()
            prefs.edit().putStringSet(KEY_SEEN, updated).apply()
        }
        showNotification(title, body, link, notificationId)
    }

    private fun showNotification(title: String, body: String, link: String, notificationId: String) {
        ensureChannel(this)
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_BELL, true)
            putExtra(EXTRA_LINK, link)
        }
        val pending = PendingIntent.getActivity(
            this, notificationId.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_madar)
            .setColor(Color.rgb(255, 184, 0)) // Madar special yellow
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(notificationId.hashCode(), notification)
    }

    companion object {
        const val CHANNEL_ID = "madar_notifications"
        const val EXTRA_OPEN_BELL = "madar_open_bell"
        const val EXTRA_LINK = "madar_link"
        private const val PREFS = "madar_push"
        private const val KEY_TOKEN = "push_token"
        private const val KEY_SEEN = "seen_notification_ids"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID, "إشعارات Madar", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات منصة Madar"
                enableLights(true)
                lightColor = Color.rgb(255, 184, 0)
            }
            manager.createNotificationChannel(channel)
        }

        fun savedToken(context: Context): String? =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)
    }
}
