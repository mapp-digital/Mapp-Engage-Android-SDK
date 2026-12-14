package com.appoxee.internal.ui.push.base

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.annotation.Keep
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import com.appoxee.Appoxee
import com.appoxee.internal.util.Logger
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Keeps a normal-priority message until SDK initialization can use the network. */
@Keep
internal class PendingPushWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val expiresAt = inputData.getLong(EXPIRES_AT, 0L)
        if (System.currentTimeMillis() >= expiresAt) return Result.success()
        val channel = inputData.getString(CHANNEL) ?: return Result.failure()
        val target = PushTarget(channel, inputData.getString(CONTACT), inputData.getString(ALIAS))
        if (target.contact == null && target.alias == null) return Result.failure()
        val payload = inputData.getString(PAYLOAD) ?: return Result.failure()
        val data = try {
            JSONObject(payload)
        } catch (_: JSONException) {
            return Result.failure()
        }
        val message = RemoteMessage(Bundle().apply {
            data.keys().forEach { key -> putString(key, data.getString(key)) }
            putString("google.message_id", inputData.getString(MESSAGE_ID))
            putString("google.delivered_priority", "normal")
        })

        return try {
            val application = applicationContext as Application
            when (Appoxee.processPendingPush(application, message, target, expiresAt)) {
                PushDelivery.HANDLED, PushDelivery.DISCARDED -> Result.success()
                PushDelivery.FAILED -> Result.failure()
                PushDelivery.RETRY -> {
                    Logger.d(TAG, "Retrying pending push after incomplete SDK initialization or delivery")
                    Result.retry()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Logger.e(TAG, "Could not initialize the SDK for a pending push", error)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "MappPendingPush"
        private const val PAYLOAD = "payload"
        private const val MESSAGE_ID = "message_id"
        private const val EXPIRES_AT = "expires_at"
        private const val CHANNEL = "channel"
        private const val CONTACT = "contact"
        private const val ALIAS = "alias"

        internal suspend fun enqueue(
            context: Context,
            message: RemoteMessage,
            target: PushTarget,
            needsNetwork: Boolean,
        ) {
            val network = if (needsNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED
            val work = OneTimeWorkRequestBuilder<PendingPushWorker>()
                .setInputData(inputFor(message, target))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            val manager = WorkManager.getInstance(context)
            val messageId = message.messageId
            val operation = if (messageId.isNullOrBlank()) {
                manager.enqueue(work)
            } else {
                manager.enqueueUniqueWork("$TAG:$messageId", ExistingWorkPolicy.KEEP, work)
            }
            operation.await()
        }

        internal fun inputFor(message: RemoteMessage, target: PushTarget): Data {
            val expiresAt = if (message.sentTime > 0 && message.ttl > 0) {
                message.sentTime + TimeUnit.SECONDS.toMillis(message.ttl.toLong())
            } else {
                System.currentTimeMillis() + TimeUnit.DAYS.toMillis(28)
            }
            return Data.Builder()
                .putString(PAYLOAD, JSONObject(message.data).toString())
                .putString(MESSAGE_ID, message.messageId)
                .putLong(EXPIRES_AT, expiresAt)
                .putString(CHANNEL, target.channel)
                .putString(CONTACT, target.contact)
                .putString(ALIAS, target.alias)
                .build()
        }
    }
}
