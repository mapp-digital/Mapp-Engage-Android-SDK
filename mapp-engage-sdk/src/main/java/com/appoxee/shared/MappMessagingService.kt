package com.appoxee.shared

import android.annotation.SuppressLint
import com.appoxee.Appoxee
import com.appoxee.internal.ui.push.base.isMappPush
import com.appoxee.internal.util.Logger
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import org.jetbrains.annotations.TestOnly

@SuppressLint("MissingFirebaseInstanceTokenRefresh")
open class MappMessagingService : FirebaseMessagingService() {

    private val TAG = MappMessagingService::class.java.name

    override fun onCreate() {
        Logger.d(TAG, "MappMessagingService - onCreate()")
        super.onCreate()
        instance = this
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        Logger.d(TAG, "MappMessagingService - onMessageReceived()")
        log(message)
        if (!message.isMappPush()) return
        if (message.priority == RemoteMessage.PRIORITY_HIGH) {
            Appoxee.handleHighPriorityPush(application, message)
            return
        }

        // Firebase calls this on a worker thread. Keep the callback active until WorkManager
        // acknowledges persistence, without performing migration or delivery on this thread.
        try {
            runBlocking { Appoxee.persistPendingPush(application, message) }
        } catch (error: Exception) {
            Logger.e(TAG, "Could not persist an incoming push", error)
        }
    }

    override fun onDestroy() {
        Logger.d(TAG, "MappMessagingService - onDestroy()")
        instance = null
        super.onDestroy()
    }

    private fun log(message: RemoteMessage) {
        val sb = StringBuilder()
        sb.append("\"messageId\": ").append(message.messageId).append("\n")
        sb.append("\"messageType\": ").append(message.messageType).append("\n")
        sb.append("\"priority\": ").append(message.priority).append("\n")
        sb.append("{").append("\n")
        for ((k, v) in message.data) {
            sb.append("\t").append("\"$k\"").append(" : ").append("\"$v\"").append("\n")
        }
        sb.append("}")
        Logger.i(TAG, "RemoteMessage.data: $sb")
    }

    companion object {
        @Volatile
        @JvmStatic
        @TestOnly
        var instance: MappMessagingService? = null
            private set
    }
}
