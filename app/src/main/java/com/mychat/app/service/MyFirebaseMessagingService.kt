package com.mychat.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.mychat.app.MainActivity
import com.mychat.app.data.local.TokenManager
import com.mychat.app.data.repository.ChatRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MyFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val tokenManager = TokenManager(applicationContext)
                val repository = ChatRepository(tokenManager)
                repository.registerFcmToken(token)
            } catch (_: Exception) {}
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)

        val title = message.notification?.title
            ?: message.data["title"]
            ?: message.data["sender_name"]
            ?: "MyChat Message"

        val body = message.notification?.body
            ?: message.data["body"]
            ?: message.data["text"]
            ?: "New message received"

        val senderId = message.data["sender_id"] ?: ""
        val messageId = message.data["message_id"] ?: ""
        val backendUrl = message.data["backend_url"]
        val shouldVibrate = message.data["vibrate"] != "0"

        if (messageId.isNotBlank()) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val tokenManager = TokenManager(applicationContext)
                    val repository = ChatRepository(tokenManager)
                    repository.ackDeliveryViaHttp(messageId, backendUrl)
                } catch (_: Exception) {}
            }
        }

        showNotification(title, body, senderId, shouldVibrate)
    }

    private fun showNotification(title: String, body: String, senderId: String, vibrate: Boolean = true) {
        val channelId = if (vibrate) "mychat_channel" else "mychat_channel_silent_vibrate"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                if (vibrate) "MyChat Messages" else "MyChat Messages (No Vibrate)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Incoming message notifications from MyChat"
                enableVibration(vibrate)
            }
            notificationManager.createNotificationChannel(channel)
        }

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (senderId.isNotBlank()) {
                putExtra("chat_sender_id", senderId)
            }
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            System.currentTimeMillis().toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        notificationManager.notify(System.currentTimeMillis().toInt(), notification)
    }
}
