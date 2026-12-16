package dev.zedlink.app

import android.content.Context

/** FOSS flavor: zero Google / Firebase SDK dependencies. */
object FcmBridge {
    fun isAvailable(context: Context): Boolean = false

    fun unavailableReason(context: Context): String =
        "This FOSS build does not include Firebase Cloud Messaging."

    suspend fun fetchToken(context: Context): String? = null
}
