package dev.zedlink.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Receives high-priority data-only FCM notifications from zedlink-gateway. */
class ZedLinkMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        // Persist latest token so the next ViewModel connect/refresh re-registers it even if
        // the gateway previously pruned an expired token.
        getSharedPreferences("zedlink-profile", Context.MODE_PRIVATE)
            .edit().putString("fcm_last_token", token).apply()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val payload = message.data
        val title = payload["title"]?.takeIf { it.isNotBlank() }
            ?: message.notification?.title?.takeIf { it.isNotBlank() }
            ?: "ZedLink"
        val body = payload["body"]?.takeIf { it.isNotBlank() }
            ?: message.notification?.body?.takeIf { it.isNotBlank() }
            ?: "A Zed Agent session updated."
        val kind = payload["kind"].orEmpty()
        val gatewayId = payload["gateway_id"]
        val targetId = payload["target_id"]
        val threadId = payload["thread_id"]
        val sessionTitle = payload["session_title"]?.takeIf { it.isNotBlank() }
            ?: runCatching {
                runBlocking(Dispatchers.IO) {
                    SessionTitleCache.resolveForPush(applicationContext, gatewayId, targetId, threadId)
                }
            }.getOrNull()
        val (displayTitle, displayBody) = SessionTitleCache.formatPushNotification(title, body, sessionTitle)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val manager = getSystemService(NotificationManager::class.java) ?: return
        val isApproval = kind == "approval" || kind == "input"
        val channelId = if (isApproval) "zedlink-approvals" else "zedlink-activity"
        val channelName = if (isApproval) "Agent approvals" else "Agent activity"
        manager.createNotificationChannel(
            NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_HIGH),
        )

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            setData(Uri.parse("zedlink://fcm/${threadId ?: "home"}"))
            if (!gatewayId.isNullOrBlank()) putExtra("zedlink_push_gateway_id", gatewayId)
            if (!targetId.isNullOrBlank()) putExtra("zedlink_push_target_id", targetId)
            if (!threadId.isNullOrBlank()) putExtra("zedlink_push_thread_id", threadId)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            (threadId ?: body).hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val tag = if (!threadId.isNullOrBlank()) "zedlink-fcm-$threadId" else "zedlink-fcm-general"
        val notification = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(displayTitle)
            .setContentText(displayBody)
            .setStyle(Notification.BigTextStyle().bigText(displayBody))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager.notify(tag, 3, notification)
    }
}
