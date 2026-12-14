package com.appoxee.internal.ui.push.base

import android.app.Notification
import android.content.Context
import androidx.annotation.Keep
import com.appoxee.internal.container.PushContainer
import com.appoxee.internal.network.exceptions.DeviceNotRegisteredException
import com.appoxee.internal.network.exceptions.ServerException
import com.appoxee.internal.network.exceptions.UnknownNetworkException
import com.appoxee.internal.ui.push.model.PushData
import com.appoxee.internal.util.Logger
import com.google.firebase.messaging.RemoteMessage
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal fun RemoteMessage.isMappPush(): Boolean = try {
    !data["p"].isNullOrBlank()
} catch (e: Exception) {
    false
}

internal suspend fun PushContainer.deliverPush(context: Context, message: RemoteMessage): PushDelivery =
    try {
        pushManager.handlePushMessage(context, message)
        PushDelivery.HANDLED
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        if (error is Error) throw error
        Logger.e("MappPush", "Could not process an incoming push", error)
        when (error) {
            is DeviceNotRegisteredException, is IOException, is ServerException,
            is UnknownNetworkException -> PushDelivery.RETRY
            else -> PushDelivery.FAILED
        }
    }

@Keep
internal interface PushManager {
    suspend fun handlePushMessage(context: Context, remoteMessage: RemoteMessage)

    fun isPushMessageFromMapp(remoteMessage: RemoteMessage): Boolean

    suspend fun handleSilentPush(pushData: PushData)

    suspend fun createNotification(pushData: PushData, notificationId: Int): Notification

    fun createNotificationChannel()

    fun showNotification(notification: Notification, notificationId: Int)

    fun dismissNotification(notificationId: Int)

    fun reportPushReceived(context: Context, pushData: PushData, action: String)
}
