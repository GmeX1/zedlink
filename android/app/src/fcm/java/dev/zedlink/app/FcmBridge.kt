package dev.zedlink.app

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.tasks.await

/** FCM flavor: uses Firebase Cloud Messaging when google-services.json was compiled into the APK. */
object FcmBridge {
    fun isAvailable(context: Context): Boolean = runCatching {
        FirebaseApp.getApps(context).isNotEmpty() || FirebaseApp.initializeApp(context) != null
    }.getOrDefault(false)

    fun unavailableReason(context: Context): String =
        "Firebase is not initialized in this APK. Add google-services.json to android/app/src/fcm/ and rebuild."

    suspend fun fetchToken(context: Context): String? {
        if (!isAvailable(context)) return null
        return runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull()
    }
}
