package com.appoxee

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.annotation.VisibleForTesting
import com.appoxee.internal.AppoxeeImpl
import com.appoxee.internal.container.AppoxeeContainer
import com.appoxee.internal.container.PushContainer
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.internal.network.Call
import com.appoxee.internal.ui.push.base.PendingPushWorker
import com.appoxee.internal.ui.push.base.PushDelivery
import com.appoxee.internal.ui.push.base.PushTarget
import com.appoxee.internal.ui.push.base.deliverPush
import com.appoxee.internal.ui.push.base.readPushRegistration
import com.appoxee.internal.util.DispatchersProvider
import com.appoxee.internal.util.DispatchersProviderImpl
import com.appoxee.internal.util.Logger
import com.appoxee.shared.AppoxeeObserver
import com.appoxee.shared.AppoxeeOptions
import com.appoxee.shared.GeoStatus
import com.appoxee.shared.InboxMessage
import com.appoxee.shared.InboxMessagesResponse
import com.appoxee.shared.LocalPushBroadcast
import com.appoxee.shared.MessageStatus
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Engage SDK public API for usage in client's application
 * It defines actions supported by the SDK.
 */
interface Appoxee {
    companion object {
        private val TAG = Appoxee::class.java.name
        @Volatile
        private var mInstance: Appoxee? = null
        private val instanceLock = Any()
        private val defaultInstanceFactory: (Application, AppoxeeOptions?, DispatchersProvider) -> Appoxee =
            { application, options, dispatcherProvider ->
                AppoxeeImpl(
                    application = application,
                    options = options,
                    dispatcherProvider = dispatcherProvider
                )
            }
        @VisibleForTesting
        internal var instanceFactory: (Application, AppoxeeOptions?, DispatchersProvider) -> Appoxee =
            defaultInstanceFactory
        private val dispatchersProvider: DispatchersProvider = DispatchersProviderImpl()
        private val messagingScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

        /**
         * Initialization method for the SDK.
         * This method must be called from a main thread.
         * Throws [IllegalAccessException] when called from a background thread
         * Reuses a ready or initializing SDK when its configuration is unchanged.
         * Calls without options retain the active configuration. Failed initialization
         * can be retried; explicit configuration changes reinitialize the same instance.
         */
        @JvmStatic
        fun engage(
            context: Context,
            options: AppoxeeOptions? = null,
        ) {
            if (Thread.currentThread() != Looper.getMainLooper().thread) {
                throw IllegalAccessException("Must be called from a main thread!")
            }
            val application = context.applicationContext as Application
            synchronized(instanceLock) {
                val current = mInstance as? AppoxeeImpl
                if (current != null) {
                    require(current.application === application) {
                        "Engage SDK is already associated with another Application"
                    }
                    current.reengage(options)
                    return
                }
                // Capture mutable options before starting asynchronous work.
                val requested = options?.engagementSnapshot()
                mInstance = instanceFactory(application, requested, dispatchersProvider)
            }
            Logger.d(TAG, "engage(context=${context::class.java.name}, optionsProvided=${options != null})")
        }

        /**
         * @returns singleton instance of Engage SDK.
         * Throws [NullPointerException] if SDK is not initialized (if [engage] was not called first).
         */
        @Throws(NullPointerException::class)
        @JvmStatic
        fun instance(): Appoxee {
            return mInstance ?: synchronized(instanceLock) {
                mInstance ?: throw NullPointerException("Must call engage() first!!!")
            }
        }

        internal fun handleHighPriorityPush(application: Application, message: RemoteMessage) {
            messagingScope.launch {
                try {
                    val sdk = mInstance as? AppoxeeImpl
                    if (sdk?.isReady() == true) {
                        sdk.handlePushMessage(message)
                        return@launch
                    }
                    val container = sdk?.appoxeeContainer ?: AppoxeeContainer.getInstance(application)
                    val cached = deliverCachedPush(application, container, message, target = null)
                    if (cached != null && cached != PushDelivery.RETRY) return@launch

                    engage(application)
                    instance().handlePushMessage(message)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.e(TAG, "Could not dispatch a high-priority push", error)
                }
            }
        }

        internal suspend fun persistPendingPush(application: Application, message: RemoteMessage) {
            val sdk = mInstance as? AppoxeeImpl
            val container = sdk?.appoxeeContainer ?: AppoxeeContainer.getInstance(application)
            val registration = container.readPushRegistration(sdk?.initialization?.configuration)
            val target = registration?.targetFor(message)
            if (registration == null || target == null) {
                Logger.d(TAG, "Discarding a pending push without a known registration target")
                return
            }

            // An established v7 device can display a regular push from local data.
            val needsNetwork = !registration.canRenderLocally || message.data["content_available"].toBoolean()
            PendingPushWorker.enqueue(application, message, target, needsNetwork)
        }

        private fun currentPushOptions(): AppoxeeOptions? =
            (mInstance as? AppoxeeImpl)?.initialization?.configuration

        private suspend fun deliverCachedPush(
            application: Application,
            container: AppoxeeContainer,
            message: RemoteMessage,
            target: PushTarget?,
            expiresAt: Long = Long.MAX_VALUE,
        ): PushDelivery? {
            if (message.data["content_available"].toBoolean()) return null
            return container.pushBroadcastMutex.withLock {
                val cached = container.readPushRegistration(currentPushOptions()) ?: return@withLock null
                val active = currentPushOptions()
                val boundTarget = target ?: cached.targetFor(message)
                if (!cached.canRenderLocally) return@withLock null
                if (boundTarget != null &&
                    (!boundTarget.matchesChannel(active ?: cached.options) ||
                        !boundTarget.matchesDevice(checkNotNull(cached.device)))
                ) return@withLock PushDelivery.DISCARDED
                if (System.currentTimeMillis() >= expiresAt) return@withLock PushDelivery.DISCARDED
                Logger.init(application, cached.options.logType)
                PushContainer(application, container).deliverPush(application, message)
            }
        }

        internal suspend fun processPendingPush(
            application: Application,
            message: RemoteMessage,
            target: PushTarget,
            expiresAt: Long,
        ): PushDelivery {
            val container = (mInstance as? AppoxeeImpl)?.appoxeeContainer ?: AppoxeeContainer.getInstance(application)
            val registration = container.readPushRegistration(currentPushOptions()) ?: return PushDelivery.RETRY
            if (!target.matchesChannel(registration.options)) return PushDelivery.DISCARDED
            deliverCachedPush(application, container, message, target, expiresAt)?.let { return it }
            val sdk = withContext(Dispatchers.Main.immediate) {
                val configured = currentPushOptions()
                if (configured != null && !target.matchesChannel(configured)) return@withContext null
                engage(application)
                instance() as AppoxeeImpl
            } ?: return PushDelivery.DISCARDED
            return sdk.processPendingPush(message, target, expiresAt)
        }

        @VisibleForTesting
        internal fun resetForTests() {
            synchronized(instanceLock) {
                mInstance = null
                instanceFactory = defaultInstanceFactory
            }
        }
    }

    /**
     * Checks if initialization is completed and SDK is ready to use.
     * @return [Boolean] ready state as true if SDK is ready to use; otherwise returns false.
     */
    fun isReady(): Boolean

    /**
     * Get data for the registered device.
     * @return [DevicePayload] instance if device is successfully registered.
     */
    fun getDevice(): Call<DevicePayload?>

    /**
     * Set custom alias for a registered device/user
     * @param alias custom alias to set
     * @return [String] dmcDeviceId string identification for a registered device if setAlias was successful
     * @param [resendCustomAttributes] if set to true and alias value was changed compared to the last saved one,
     * all cached custom attributes will be synced again to a backend
     */
    fun setAlias(alias: String, resendCustomAttributes: Boolean = false): Call<String?>

    /**
     * Get alias for a registered device
     * @return [String] alias for a registered device
     */
    fun getAlias(): Call<String?>

    /**
     * Opt In or Opt Out device to receive push messages or not.
     * @param enabled true to OptIn device. false to OptOut device.
     * @param token optional Firebase token override, trimmed before use. If null or blank, the SDK
     * retrieves the token from Firebase for both opt-in and opt-out. Normally omit this parameter;
     * a custom messaging service does not by itself require supplying a token.
     * @return [Boolean] true if the operation succeeds; false if token retrieval or the update fails.
     */
    fun enablePush(enabled: Boolean, token: String? = null): Call<Boolean>

    /**
     * Checks if device is opted in or not
     * @return true if device is opted in, or false if device is opted out.
     */
    fun isPushEnabled(): Call<Boolean>

    /**
     * Gets current firebase client token used for device subscribe on a Firebase
     * @return [String] firebase client token of a device
     */
    fun getFirebaseToken(): Call<String?>

    /**
     * Get list of active inbox messages
     * @return [InboxMessagesResponse] that holds list of inbox messages
     */
    fun fetchInboxMessages(
    ): Call<InboxMessagesResponse?>

    /**
     * Get inbox messages of requested templateId
     * @param templateId to filter inbox messages
     * @return [InboxMessage] the inbox message with a requested templateId
     */
    fun fetchInboxMessage(templateId: Long): Call<InboxMessage?>

    /**
     * Get latest inbox message
     * @return [InboxMessage] the latest inbox message
     */
    fun fetchLatestInboxMessage(): Call<InboxMessage?>

    /**
     * Update status of an inbox message
     * @param message [InboxMessage] instance of Inbox Message to be updated
     * @status [MessageStatus] status to update to a message
     * @return if update was successful
     */
    fun updateInboxMessageStatus(message: InboxMessage, status: MessageStatus): Call<Boolean>

    /**
     * Show inbox message as banner, dialog or fullscreen page
     * For native templates it will show type set in the Inapp message.
     * For web templates it will show Inapp message as dialog
     */
    fun showInboxMessage(context: Activity, message: InboxMessage)

    /**
     * Get list of inapp messages from server and show them as proper dialog or fullscreen page
     */
    fun triggerInApp(context: Activity, eventName: String): Call<Boolean>

    /**
     * Start Geofence tracking
     * @param enterDelaySeconds number of seconds for enter event to trigger.
     * If set to 0, Enter is triggered, otherwise DWELL is triggered.
     */
    fun <T : GeoStatus> startGeofencing(enterDelaySeconds: Int = 0): Call<T>

    /**
     * Stop Geofence tracking
     */
    fun <T : GeoStatus> stopGeofencing(): Call<T>

    /**
     * Checks whether the geofence refresh worker is enqueued or running.
     * Does not verify registered geofences, location permissions, or delivery of geofence events.
     * @return true if the first matching worker is enqueued or running; false otherwise.
     */
    fun isGeofencingActive(): Call<Boolean>

    /**
     * Log out a user. Alias will reset.
     * @param pushEnabled - Enable or disable push messages.
     */
    fun logout(pushEnabled: Boolean): Call<Boolean>

    /**
     * Add set of tags to a device
     * @param tags set of tags to add
     * @return [Boolean] status of method execution. True if successful, otherwise false.
     */
    fun addTags(tags: Set<String>): Call<Boolean>

    /**
     * Remove set of tags from a device
     * @param tags set of tags to remove
     * @return [Boolean] status of method execution. True if successful, otherwise false.
     */
    fun removeTags(tags: Set<String>): Call<Boolean>

    /**
     * Get list of of tags from a local cache
     * @return List<String> tags list
     */
    fun getTags():Call<List<String>>

    /**
     * Add custom attributes to a device
     * @param attributes map of attributes to add
     * @return [Boolean] status of method execution. True if successful, otherwise false.
     */
    fun addCustomAttributes(attributes: Map<String, Any?>): Call<Boolean>

    /**
     * Checks if custom attributes are added and exists on a device
     * @param attributes set of attribute's keys to search for
     * @return [Map] of existing attributes that are requested
     */
    fun getCustomAttributes(attributes: Set<String>): Call<Map<String, Any?>>

    /**
     * Clears previously set custom attributes from local cache and backend.
     * Attributes keys still exist on the backend side, but will be set as empty string values.
     * Requested keys are processed even when absent from the local cache.
     * Cached entries are removed only after a successful update; backend failures produce call errors.
     *
     * @param attributes set of attribute keys to clear
     * @return true on success, including when the requested set is empty
     */
    fun removeCustomAttributes(attributes:Set<String>):Call<Boolean>

    /**
     * Subscribe an observer to a SDK status updates.
     * Subscriber will get immediate update with a current status upon subscription.
     * @param instance that implements [AppoxeeObserver] interface
     */
    fun subscribe(observer: AppoxeeObserver)

    /**
     * Unsubscribe an observer from SDK status updates
     * @param instance that implements [AppoxeeObserver] interface
     */
    fun unsubscribe(observer: AppoxeeObserver)

    /**
     * Handle Mapp's push messages, received by other [FirebaseMessagingService].
     * Intended for use case when [MappMessagingService] is disabled
     * and some other service is active to receive Firebase Push Messages.
     */
    fun handlePushMessage(remoteMessage: RemoteMessage)

    /**
     * Checks if received push message is sent from Mapp service
     * @param remoteMessage Firebase Push Message
     * @return [Boolean] true if message is from Mapp service; otherwise false.
     */
    fun isPushMessageFromMapp(remoteMessage: RemoteMessage): Boolean

    /**
     * Close notification with a provided notificationId
     * @param notificationId for a notification to close
     */
    fun closeNotification(notificationId: Int)

    /**
     * Register Broadcast receiver class from client application.
     * SDK will delegate events related to push messages to this class.
     * Client app can use those events to execute some custom actions.
     * Registration takes effect in the current process before this method returns.
     * The class is persisted asynchronously for use after a process restart.
     */
    fun <T : LocalPushBroadcast> setPushBroadcast(clazz: Class<T>)

    /**
     * Update firebase token for a registered device
     *
     * OptIn/OptOut state won't be changed.
     */
    fun updateFirebaseToken(token: String): Call<Boolean>
}
