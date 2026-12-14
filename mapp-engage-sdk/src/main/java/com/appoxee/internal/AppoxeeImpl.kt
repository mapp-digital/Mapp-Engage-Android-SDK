@file:Suppress("PrivatePropertyName")

package com.appoxee.internal

import android.app.Activity
import android.app.Application
import androidx.annotation.Keep
import androidx.annotation.VisibleForTesting
import com.appoxee.Appoxee
import com.appoxee.internal.container.ActionContainer
import com.appoxee.internal.container.AppoxeeContainer
import com.appoxee.internal.container.InAppContainer
import com.appoxee.internal.container.PushContainer
import com.appoxee.internal.ui.push.base.PushDelivery
import com.appoxee.internal.ui.push.base.PushTarget
import com.appoxee.internal.ui.push.base.deliverPush
import com.appoxee.internal.migration.MigrationHelper
import com.appoxee.internal.migration.data.OldRegistration
import com.appoxee.internal.migration.sameRegistrationChannel
import com.appoxee.internal.model.request.RegisterDevice
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.internal.model.response.inbox.InboxMessageDto
import com.appoxee.internal.model.response.inbox.toDto
import com.appoxee.internal.model.response.inbox.toPublic
import com.appoxee.internal.network.Call
import com.appoxee.internal.network.HttpCall
import com.appoxee.internal.provider.DeviceProvider
import com.appoxee.internal.provider.ObserversProvider
import com.appoxee.internal.storage.Storage
import com.appoxee.internal.util.DispatchersProvider
import com.appoxee.internal.util.Logger
import com.appoxee.shared.AppoxeeObserver
import com.appoxee.shared.AppoxeeOptions
import com.appoxee.shared.GeoStatus
import com.appoxee.shared.GeofenceException
import com.appoxee.shared.InboxMessage
import com.appoxee.shared.LocalPushBroadcast
import com.appoxee.shared.MappResult
import com.appoxee.shared.MessageStatus
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import com.appoxee.shared.InboxMessagesResponse as PublicInboxMessagesResponse

@Suppress("UNCHECKED_CAST")
@Keep
internal open class AppoxeeImpl(
    internal val application: Application,
    options: AppoxeeOptions?,
    private val dispatcherProvider: DispatchersProvider,
    val observersProvider: ObserversProvider = ObserversProvider(),
    val appoxeeContainer: AppoxeeContainer = AppoxeeContainer.getInstance(
        application,
        dispatcherProvider
    ),
) : Appoxee, AppoxeeObservable {

    private val TAG = AppoxeeImpl::class.java.name

    private val mutex = Mutex()
    private val registrationMutex = Mutex()

    @Volatile
    internal var initialization = SdkInitialization(options)
        private set
    // Only changed while holding initializationMutex; an older bootstrap keeps its own options.
    private var options = initialization.configuration
    private var runningInitialization = initialization
    internal lateinit var initializationJob: Job
        private set

    internal val mIsReady by lazy { AtomicBoolean(false) }

    private companion object {
        const val DEVICE_CACHE_TTL_MS = 60 * 60 * 1_000L
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val pushQueue by lazy { ConcurrentLinkedQueue<RemoteMessage>() }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val internalScope =
        CoroutineScope(SupervisorJob() + dispatcherProvider.mainDispatcher + CoroutineExceptionHandler { coroutineContext, throwable ->
            Logger.e(this.javaClass.name, "exception in sdk init: $throwable")
            observersProvider.notify(isReady(), MappResult.Error(throwable))
        })

    private inner class ChannelWork(parent: CoroutineScope) {
        val job = SupervisorJob(parent.coroutineContext[Job])
        val scope: CoroutineScope = CoroutineScope(parent.coroutineContext + job + CoroutineExceptionHandler { _, error ->
            if (channelWork === this@ChannelWork) {
                Logger.e(TAG, "Exception in SDK channel work", error)
                observersProvider.notify(isReady(), MappResult.Error(error))
            }
        })
    }

    @Volatile
    private var channelWork: ChannelWork = ChannelWork(internalScope)
    private val retiredChannelJobs = ConcurrentLinkedQueue<Job>()
    @Volatile
    private var changingChannel = false

    private val actionContainer: ActionContainer by lazy { ActionContainer(application) }

    @Volatile
    private var inappContainerDelegate = createInAppContainer(channelWork)
    private val inappContainer: InAppContainer
        get() = inappContainerDelegate.value

    private fun createInAppContainer(work: ChannelWork): Lazy<InAppContainer> = lazy {
        InAppContainer(
            appoxeeContainer.statsClient,
            actionContainer,
            CoroutineScope(work.scope.coroutineContext + dispatcherProvider.defaultDispatcher)
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val pushContainer: PushContainer by lazy {
        PushContainer(
            application,
            appoxeeContainer
        )
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val appoxeeAdapter: AppoxeeAdapter by lazy { appoxeeContainer.appoxeeAdapter }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal open val storage: Storage by lazy { appoxeeContainer.storage }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val deviceProvider: DeviceProvider by lazy { appoxeeContainer.deviceProvider }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val migrationHelper: MigrationHelper by lazy { appoxeeContainer.migrationHelper }


    init {
        // initialize logger
        Logger.init(application, options?.logType ?: AppoxeeOptions.LogLevel.DEBUG)

        // attach activity lifecycle listener
        appoxeeContainer.lifecycleCallbacksRegistration.registerOnce(
            application,
            appoxeeContainer.activityLifecycleHandler
        )

        startInitialization(initialization)
    }

    /** Called on main by Appoxee.engage; the SDK, observers and receiver keep their identity. */
    internal fun reengage(requested: AppoxeeOptions?) {
        val previous = initialization
        if (previous.canReuse(requested)) return
        val next = SdkInitialization(requested ?: previous.configuration)
        val differentChannel = !previous.hasSameChannel(next)

        initializationJob.cancel()
        previous.complete(ready = false)
        initialization = next
        mIsReady.set(false)
        if (differentChannel) {
            changingChannel = true
            val retired = channelWork.job
            retiredChannelJobs.add(retired)
            retired.invokeOnCompletion { retiredChannelJobs.remove(retired) }
            retired.cancel()
            channelWork = ChannelWork(internalScope)
            inappContainerDelegate = createInAppContainer(channelWork)
            // Messages belonging to the previous channel must not use the new credentials.
            pushQueue.clear()
        }
        startInitialization(next)
    }

    private fun startInitialization(attempt: SdkInitialization) {
        initializationJob = internalScope.launch {
            try {
                appoxeeContainer.initializationMutex.withLock {
                    // Includes work that takes time to respond to cancellation, across rapid changes.
                    retiredChannelJobs.toList().forEach { it.join() }
                    currentCoroutineContext().ensureActive()
                    if (initialization !== attempt) return@withLock
                    runningInitialization = attempt
                    options = attempt.configuration
                    Logger.init(application, options?.logType ?: AppoxeeOptions.LogLevel.DEBUG)
                    initializeSdk()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (initialization === attempt) {
                    attempt.complete(isReady())
                    observersProvider.notify(isReady(), MappResult.Error(error))
                }
                Logger.e(TAG, "Exception in SDK initialization", error)
            } finally {
                // An obsolete attempt must not change the newer attempt's outcome.
                if (initialization === attempt) attempt.complete(isReady())
            }
        }
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal suspend fun initializeSdk() = withContext(dispatcherProvider.defaultDispatcher) {
        val attempt = runningInitialization
        val requestedOptions = options
        val savedOptions = storage.getInitOptions()
        val currentOptions = requestedOptions ?: savedOptions ?: getLegacyStartupOptions()
        currentCoroutineContext().ensureActive()
        attempt.resolveSavedConfiguration(currentOptions)
        options = currentOptions
        if (requestedOptions == null) {
            Logger.init(application, currentOptions.logType)
        }
        Logger.d(TAG, "OPTIONS provided: ${requestedOptions != null}")
        if (requestedOptions != null || savedOptions == null) {
            appoxeeContainer.pushBroadcastMutex.withLock {
                if (!currentOptions.areEquals(savedOptions)) {
                    storage.clearRegistration()
                    // Initialization must not erase a receiver registered while engage() was starting.
                    appoxeeContainer.localPushBroadcast?.let { storage.setBroadcastClass(it) }
                }
                // always store options for possible changes of other attributes, not used for comparing
                storage.saveInitOptions(currentOptions)
            }
        }

        // check device registration
        // update if exist or register new device
        registrationMutex.withLock {
            val registered = validateRegistration()
            if (registered != null) {
                val device = fetchDeviceIfExpired(registered)
                currentCoroutineContext().ensureActive()
                check(initialization === attempt) { "SDK initialization was superseded" }
                notifyMappIntelligence(device)
                updateReadyStatus(true, MappResult.Success(device))
            } else if (initialization === attempt) {
                currentCoroutineContext().ensureActive()
                updateReadyStatus(false, MappResult.Error(Throwable("Device registration is unavailable")))
            }
        }

        // fetch InApp Configuration parameters
        fetchAppConfig()
    }

    private suspend fun getLegacyStartupOptions(): AppoxeeOptions {
        val legacyOptions = migrationHelper.getRegistrationOptions()?.takeIf {
            it.sdkKey.isNotBlank() && it.appId.isNotBlank() && it.tenantId.isNotBlank()
        }
        // v6 treats the persisted alias as its registration marker.
        check(legacyOptions != null && !migrationHelper.fetchRegistrationData()?.alias.isNullOrBlank()) {
            "Engage SDK wasn't supplied with initialization parameters!"
        }
        return legacyOptions
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal suspend fun validateRegistration(): DevicePayload? {
        storage.getLogoutState()?.let { state ->
            if (!state.logoutComplete) {
                applyLogout(state.pushEnabled)
                val device = storage.getDevicePayload()
                if (device != null) return device
                // Recovery failed: clear the broken logout state and fall through
                // to the normal registration path to register a fresh anonymous device.
                storage.saveLogoutState(null, null)
                return@let
            }

            val cachedDevice = storage.getDevicePayload()?.takeIf(state::matches)
                ?: appoxeeAdapter.getDevice()
                ?: return null
            val newRegistration = deviceProvider.generateRegistrationDevice()
            val updates = storage.getRegistrationDevice()?.getChangedParams(newRegistration).orEmpty()
            if (updates.isNotEmpty()) appoxeeAdapter.updateDevice(state.alias, updates)
            storage.saveRegistrationDevice(newRegistration)
            updateOptStatus(cachedDevice, null)
            return storage.getDevicePayload()?.takeIf(state::matches) ?: cachedDevice
        }

        val oldOptions = migrationHelper.getRegistrationOptions()
        val oldRegistration = oldOptions?.let { migrationHelper.fetchRegistrationData() }
        val devicePayload = storage.getDevicePayload()
        val savedRegisterPayload = storage.getRegistrationDevice()
        val newRegisterPayload = deviceProvider.generateRegistrationDevice()

        val validatedDevice = when {
            !oldRegistration?.alias.isNullOrBlank() && options?.sameRegistrationChannel(oldOptions) == true ->
                migrateSameChannelRegistration(oldRegistration)
            devicePayload?.udidHashed != null ->
                validateExistingRegistration(devicePayload, savedRegisterPayload, newRegisterPayload)
            else -> registerNewDevice(newRegisterPayload, devicePayload, oldRegistration)
        }

        // A device lookup can cache its response before the rest of migration completes.
        // Keep the v6 source until the registration and imported data have been saved.
        if (!validatedDevice.hasValidUdid()) return null
        saveValidatedRegistration(newRegisterPayload, validatedDevice)
        if (oldOptions != null) migrationHelper.deleteOldRegistration()
        return validatedDevice
    }

    private fun notifyMappIntelligence(devicePayload: DevicePayload?) {
        val dmcUserId = devicePayload?.dmcUserId?.takeIf { it.isNotEmpty() } ?: return
        try {
            appoxeeContainer.intelligenceEventSender.sendDmcUserId(dmcUserId)
        } catch (exception: Exception) {
            Logger.w(
                TAG,
                "Failed to notify Mapp Intelligence during SDK initialization",
                exception,
            )
        }
    }

    private suspend fun validateExistingRegistration(
        devicePayload: DevicePayload,
        savedRegisterPayload: RegisterDevice?,
        newRegisterPayload: RegisterDevice
    ): DevicePayload? {
        // if local device payload exist and data are not expired
        Logger.d(TAG, "has device payload")
        // check if saved registration data and currently calculated registration data differs
        return if (savedRegisterPayload != null) {
            Logger.d(TAG, "has registration payload")
            val updatedParams = savedRegisterPayload.getChangedParams(newRegisterPayload)
            val alias = devicePayload.alias

            if (!alias.isNullOrEmpty() && updatedParams.isNotEmpty()) {
                appoxeeAdapter.updateDevice(alias = alias, params = updatedParams)
            }

            // device already registered and channel is unchanged
            updateOptStatus(devicePayload, null)
            devicePayload
        } else {
            registerChangedRegistration(devicePayload, newRegisterPayload)
        }
    }

    private suspend fun registerChangedRegistration(
        devicePayload: DevicePayload?,
        newRegisterPayload: RegisterDevice
    ): DevicePayload? {
        // when registration data differs, register data again to update values on server
        appoxeeAdapter.register(newRegisterPayload)

        // update optIn or optOut status with firebase token
        // this fulfills requirement to preserve OptIn/OptOut state when channel changed
        updateOptStatus(devicePayload, null, refreshDevice = false)

        // get device payload from server after new registration
        Logger.d(TAG, "validateRegistration - savedRegistration != newRegistration")
        return appoxeeAdapter.getDevice()
    }

    private suspend fun migrateSameChannelRegistration(
        oldRegistration: OldRegistration?
    ): DevicePayload? {
        val devicePayload = appoxeeAdapter.getDevice()
        if (!devicePayload.hasValidUdid()) return null
        updateOptStatus(devicePayload, oldRegistration)
        seedMigratedRegistration(oldRegistration)
        return devicePayload
    }

    private suspend fun seedMigratedRegistration(oldRegistration: OldRegistration?) {
        // seed v7 local cache with tags and custom attributes from v6
        // so they are available without requiring a full re-sync from the server
        oldRegistration?.let { reg ->
            if (reg.tags.isNotEmpty()) storage.addTags(reg.tags.toList())
            if (reg.customAttributes.isNotEmpty()) storage.setCustomAttributesCache(reg.customAttributes)
        }
    }

    private suspend fun registerNewDevice(
        newRegisterPayload: RegisterDevice,
        devicePayload: DevicePayload?,
        oldRegistration: OldRegistration?
    ): DevicePayload? {
        val registration = appoxeeAdapter.register(newRegisterPayload) ?: return null
        if (registration.dmcUserId.isBlank()) return null

        updateOptStatus(devicePayload, oldRegistration, refreshDevice = false)

        // A lookup by hardware key could return a previous registration after reinstall.
        val stored = storage.getDevicePayload()?.takeIf { it.dmcUserId == registration.dmcUserId }
            ?: return null
        Logger.d(TAG, "validateRegistration - new device registered; udidHashed != null")
        val registered = if (stored.udidHashed != null) stored else {
            DevicePayload(
                dmcUserId = stored.dmcUserId,
                udidHashed = deviceProvider.getUniqueDeviceId(),
                pushTokenBk = stored.pushTokenBk,
                pushToken = stored.pushToken,
                alias = stored.alias,
            ).also { storage.saveDevicePayload(it) }
        }
        storage.updateDeviceFetchTimestamp()
        return registered
    }

    private suspend fun saveValidatedRegistration(
        newRegisterPayload: RegisterDevice,
        devicePayload: DevicePayload?
    ) {
        // save device registration data (device fingerprint) to a local storage for later access
        storage.saveRegistrationDevice(newRegisterPayload)

        // save device payload from server for a registered device
        // Keep the registration response cached if the follow-up GET fails.
        if (devicePayload != null) storage.saveDevicePayload(devicePayload)
    }

    private fun DevicePayload?.hasValidUdid(): Boolean = this?.udidHashed != null

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal suspend fun updateOptStatus(
        devicePayload: DevicePayload?,
        oldRegistration: OldRegistration?,
        refreshDevice: Boolean = true
    ) {
        Logger.d(TAG, "updateOptStatus()")
        val pushToken = try {
            FirebaseMessaging.getInstance().token.await()
        } catch (e: Exception) {
            Logger.e(TAG, "updateOptStatus() - failed to fetch push token: $e")
            return
        }
        Logger.d(TAG, "PUSH TOKEN: $pushToken")

        try {
            // if device opted In and optIn token is expired, update optIn token
            if (devicePayload?.pushToken?.isNotEmpty() == true || oldRegistration?.pushEnabled == true) {
                if (pushToken != devicePayload?.pushToken) {
                    appoxeeAdapter.optIn(pushToken, refreshDevice)
                }
            } else {
                // if device opted Out and optOut token is expired, update optOut token
                if (pushToken != devicePayload?.pushTokenBk) {
                    appoxeeAdapter.optOut(pushToken, refreshDevice)
                }
            }
        } catch (e: Exception) {
            Logger.e(TAG, "updateOptStatus() - failed to update opt status: $e")
        }

        Logger.d(TAG, "updateOptStatus() - Finished")
    }

    override fun isReady(): Boolean {
        return mIsReady.get()
    }

    override fun setAlias(alias: String, resendCustomAttributes: Boolean): Call<String?> =
        buildHttpCall {
            registrationMutex.withLock {
                appoxeeAdapter.setAlias(alias, resendCustomAttributes)?.dmcUserId
            }
        }

    override fun getAlias(): Call<String?> = buildHttpCall {
        appoxeeAdapter.getAlias()
    }

    override fun fetchInboxMessages(): Call<PublicInboxMessagesResponse?> = buildHttpCall {
        appoxeeAdapter.fetchInboxMessages("app_inbox")?.toPublic()
    }

    override fun fetchInboxMessage(templateId: Long): Call<InboxMessage?> =
        buildHttpCall {
            val response = appoxeeAdapter.fetchInboxMessages("app_inbox")
            response?.messages?.firstOrNull { it.templateId == templateId }?.toPublic()
        }


    override fun fetchLatestInboxMessage(): Call<InboxMessage?> =
        buildHttpCall {
            val response = appoxeeAdapter.fetchInboxMessages("app_inbox")
            response?.messages?.maxByOrNull { it.templateId }?.toPublic()
        }

    override fun updateInboxMessageStatus(
        message: InboxMessage,
        status: MessageStatus
    ): Call<Boolean> = buildHttpCall {
        val dto = InboxMessageDto(
            templateId = message.templateId,
            content = message.content,
            subject = message.subject,
            summary = message.summary,
            iconUrl = message.iconUrl,
            sentDate = message.sentDate,
            expireDate = message.expireDate,
            firstSentTs = message.firstSentTs,
            status = status.toDto(),
            isNativeInApp = message.isNativeInApp,
            extras = message.extras,
            eventId = message.eventId,
            eventKey = message.eventKey,
        )
        inappContainer.inappManager.markInboxMessageStatus(dto, status.toDto())
    }

    override fun showInboxMessage(context: Activity, message: InboxMessage) {
        val dto = InboxMessageDto(
            templateId = message.templateId,
            content = message.content,
            subject = message.subject,
            summary = message.summary,
            iconUrl = message.iconUrl,
            sentDate = message.sentDate,
            expireDate = message.expireDate,
            firstSentTs = message.firstSentTs,
            status = message.status.toDto(),
            isNativeInApp = message.isNativeInApp,
            extras = message.extras,
            eventId = message.eventId,
            eventKey = message.eventKey,
        )
        inappContainer.inappManager.showMessage(
            activity = context,
            message = dto.getInappMessage()
        )
    }

    override fun triggerInApp(context: Activity, eventName: String): Call<Boolean> = buildHttpCall {
        val inappResponse = appoxeeAdapter.fetchInappMessages(eventName)
        inappContainer.inappManager.let { inappManager ->
            val sortedMessages = inappManager.parseResponse(inappResponse)
            withContext(dispatcherProvider.mainDispatcher) {
                inappManager.handleMessages(context, sortedMessages)
            }
        }
        true
    }

    override fun <T : GeoStatus> startGeofencing(enterDelaySeconds: Int): Call<T> = buildHttpCall {
        try {
            appoxeeContainer.geoContainer.geofenceRegistry.startGeofencing(enterDelaySeconds)
        } catch (e: GeofenceException) {
            e.geoStatus
        } catch (e: Exception) {
            Logger.d(TAG, "Exception : $e")
            GeoStatus.GeoGeneralError()
        } as T
    }

    override fun <T : GeoStatus> stopGeofencing(): Call<T> = buildHttpCall {
        return@buildHttpCall try {
            appoxeeContainer.geoContainer.geofenceRegistry.stopGeofencing()
        } catch (e: GeofenceException) {
            e.geoStatus
        } catch (e: Exception) {
            Logger.d(TAG, "Exception : $e")
            GeoStatus.GeoErrorStopping()
        } as T
    }

    override fun isGeofencingActive(): Call<Boolean> = buildHttpCall {
        val geoContainer = appoxeeContainer.geoContainer
        val isWorkerActive = geoContainer.geofenceScheduler.isGeofencingActive()

        isWorkerActive
    }

    override fun logout(pushEnabled: Boolean): Call<Boolean> = buildHttpCall {
        registrationMutex.withLock { applyLogout(pushEnabled, restoreReadiness = true) }
    }

    override fun enablePush(enabled: Boolean, token: String?): Call<Boolean> = buildHttpCall {
        registrationMutex.withLock { updateOptState(enabled, token) }
    }

    override fun isPushEnabled(): Call<Boolean> = buildHttpCall {
        val devicePayload = storage.getDevicePayload()
        !devicePayload?.pushToken.isNullOrEmpty()
    }

    override fun getFirebaseToken(): Call<String?> = buildHttpCall {
        storage.getDevicePayload()?.pushToken
    }

    override fun addTags(tags: Set<String>): Call<Boolean> = buildHttpCall {
        appoxeeAdapter.addTags(tags).isSuccess()
    }

    override fun removeTags(tags: Set<String>): Call<Boolean> = buildHttpCall {
        appoxeeAdapter.removeTags(tags).isSuccess()
    }

    override fun getTags(): Call<List<String>> = buildHttpCall {
        appoxeeAdapter.getTags()
    }

    override fun addCustomAttributes(attributes: Map<String, Any?>): Call<Boolean> = buildHttpCall {
        val result = appoxeeAdapter.addCustomAttributes(attributes)

        if (result.isSuccess()) {
            true
        } else {
            throw result.error ?: Throwable("Unknown error")
        }
    }


    private suspend fun applyLogout(
        pushEnabled: Boolean,
        token: String? = null,
        restoreReadiness: Boolean = false,
    ): Boolean {
        val attempt = initialization
        val result = try {
            appoxeeAdapter.logout(deviceProvider.generateRegistrationDevice(), pushEnabled) {
                firebaseToken(token)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to complete device logout", e)
            false
        }
        if (restoreReadiness && initialization === attempt) {
            storage.getDevicePayload()?.let { device ->
                currentCoroutineContext().ensureActive()
                notifyMappIntelligence(device)
                updateReadyStatus(true, MappResult.Success(device))
            }
        }
        return result
    }

    private suspend fun firebaseToken(token: String? = null): String? =
        (token?.trim().orEmpty().ifEmpty { FirebaseMessaging.getInstance().token.await() })
            .takeIf(String::isNotBlank)

    private suspend fun updateOptState(enabled: Boolean, token: String?): Boolean {
        return try {
            val fbToken = firebaseToken(token) ?: return false
            val logoutState = storage.getLogoutState()
            if (logoutState != null && !logoutState.logoutComplete && !logoutState.requiresRegistration) {
                appoxeeAdapter.logout(deviceProvider.generateRegistrationDevice(), enabled) { fbToken }
            } else if (enabled) appoxeeAdapter.optIn(fbToken)
            else appoxeeAdapter.optOut(fbToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "updateOptState() - failed to update opt state: $e")
            false
        }
    }

    private suspend fun loadCustomAttributesFromBackend(result: MutableMap<String, Any?>) {
        val missingKeys = result.filter { it.value == null }.keys

        if (missingKeys.isNotEmpty()) {
            val response = appoxeeAdapter.getCustomAttributes(missingKeys.toList())
            if (response.isSuccess()) {
                handleAttributesResponse(response.data?.payload, result)
            }
        }
    }

    private suspend fun handleAttributesResponse(
        payload: Map<String, Any?>?,
        result: MutableMap<String, Any?>
    ) {
        if (payload.isNullOrEmpty()) return

        val updatedCache = storage.getCustomAttributesCache().attributes.toMutableMap()

        payload.forEach { (key, value) ->
            val normalized = if (!value?.toString().isNullOrEmpty()) value else null
            result[key] = normalized

            if (normalized == null) {
                updatedCache.remove(key)
            } else {
                updatedCache[key] = normalized
            }
        }

        storage.setCustomAttributesCache(updatedCache)
    }

    override fun getCustomAttributes(attributes: Set<String>): Call<Map<String, Any?>> =
        buildHttpCall {
            val cachedAttributes = storage.getCustomAttributesCache().attributes
            val result =
                attributes.associateWith { cachedAttributes.getOrElse(it) { null } }.toMutableMap()
            loadCustomAttributesFromBackend(result)
            result
        }

    override fun removeCustomAttributes(attributes: Set<String>): Call<Boolean> = buildHttpCall {
        if (attributes.isNotEmpty()) {
            // on backend we can not delete attributes, but we are setting theirs value to empty string
            val response =
                appoxeeAdapter.addCustomAttributes(attributes.associateWith { "" })
            if (response.isSuccess()) {
                storage.removeCustomAttributes(attributes)
            } else {
                throw response.error ?: Throwable("Unknown error")
            }
        }
        true
    }

    override fun getDevice(): Call<DevicePayload?> = buildHttpCall {
        appoxeeAdapter.getDevice()
    }


    override suspend fun updateReadyStatus(status: Boolean, mappResult: MappResult<DevicePayload>) {
        val attempt = runningInitialization
        withContext(dispatcherProvider.mainDispatcher) {
            currentCoroutineContext().ensureActive()
            if (initialization !== attempt) return@withContext
            val work = channelWork
            mIsReady.set(status)
            if (status) {
                changingChannel = false
                attempt.complete(ready = true)
            }
            observersProvider.notify(status, mappResult)
            if (status) work.scope.launch(dispatcherProvider.defaultDispatcher) {
                while (isReady() && initialization === attempt && channelWork === work) {
                    val msg = pushQueue.poll() ?: break
                    pushContainer.deliverPush(application.applicationContext, msg)
                }
            }
        }
    }

    override fun subscribe(observer: AppoxeeObserver) {
        // Keep the subscription on this SDK instance across every initialization attempt.
        observersProvider.addObserver(observer)
        internalScope.launch(dispatcherProvider.defaultDispatcher) {
            mutex.withLock {
                val attempt = initialization
                if (!isReady()) return@withLock
                val payload = storage.getDevicePayload()
                if (isReady() && initialization === attempt) {
                    val result =
                        if (payload != null)
                            MappResult.Success(payload)
                        else
                            MappResult.Error(
                                Throwable("Invalid initialization!\nEngage SDK wasn't supplied with initialization parameters!")
                            )
                    withContext(dispatcherProvider.mainDispatcher) {
                        if (isReady() && initialization === attempt) {
                            observersProvider.notifyIfUnnotified(observer, true, result)
                        }
                    }
                }
            }
        }
    }

    override fun unsubscribe(observer: AppoxeeObserver) {
        observersProvider.removeObserver(observer)
    }

    override fun handlePushMessage(remoteMessage: RemoteMessage) {
        val work = channelWork
        work.scope.launch {
            if (channelWork !== work) return@launch
            if (isReady()) {
                pushContainer.deliverPush(application.applicationContext, remoteMessage)
            } else {
                pushQueue.add(remoteMessage)
            }
        }
    }

    internal suspend fun processPendingPush(
        message: RemoteMessage,
        target: PushTarget,
        expiresAt: Long,
    ): PushDelivery {
        val attempt = initialization
        val work = channelWork
        if (!attempt.awaitReady()) return PushDelivery.RETRY

        val delivery = work.scope.async {
            if (initialization !== attempt || channelWork !== work || !isReady()) {
                return@async PushDelivery.RETRY
            }
            if (!target.matchesChannel(attempt.configuration)) return@async PushDelivery.DISCARDED
            val device = storage.getDevicePayload() ?: return@async PushDelivery.RETRY
            if (!target.matchesDevice(device) || System.currentTimeMillis() >= expiresAt) {
                return@async PushDelivery.DISCARDED
            }
            pushContainer.deliverPush(application.applicationContext, message)
        }
        return try {
            delivery.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            PushDelivery.RETRY
        } finally {
            delivery.cancel()
        }
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun addToQueue(remoteMessage: RemoteMessage) {
        pushQueue.add(remoteMessage)
    }

    override fun isPushMessageFromMapp(remoteMessage: RemoteMessage): Boolean {
        return pushContainer.pushManager.isPushMessageFromMapp(remoteMessage)
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal suspend fun fetchDeviceIfExpired(cachedDevice: DevicePayload): DevicePayload {
        val fetchedAt = storage.getDeviceFetchTimestamp()
        val cacheAgeMs = System.currentTimeMillis() - fetchedAt
        if (fetchedAt > 0 && cacheAgeMs >= 0 && cacheAgeMs < DEVICE_CACHE_TTL_MS) {
            return cachedDevice
        }
        return try {
            withContext(dispatcherProvider.ioDispatcher) {
                appoxeeAdapter.getDevice()
            } ?: cachedDevice
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Device refresh failed; retaining cached data", e)
            cachedDevice
        }
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal suspend fun fetchAppConfig() {
        withContext(dispatcherProvider.defaultDispatcher) {
            if (!storage.isCacheValid()) {
                val result = appoxeeAdapter.getAppConfig()
                if (result.isSuccess()) {
                    storage.saveAppConfig(result.data?.payload)
                    storage.updateCacheTimestamp()
                    Logger.d(TAG, "APP CONFIG: ${result.data?.toString()}")
                } else {
                    Logger.e(TAG, result.error?.toString() ?: "Error")
                }
            }
        }
    }

    override fun closeNotification(notificationId: Int) {
        pushContainer.pushManager.dismissNotification(notificationId = notificationId)
    }

    override fun <T : LocalPushBroadcast> setPushBroadcast(clazz: Class<T>) {
        require(LocalPushBroadcast::class.java.isAssignableFrom(clazz)) {
            "PushBroadcast must be subtype of LocalPushBroadcast"
        }
        // Make registration effective before returning, independently of the storage write.
        appoxeeContainer.localPushBroadcast = clazz
        internalScope.launch {
            appoxeeContainer.pushBroadcastMutex.withLock {
                // Read the latest registration under the lock: an older queued job must not
                // overwrite a newer receiver, including across AppoxeeImpl instances.
                val currentClass = appoxeeContainer.localPushBroadcast ?: return@withLock
                withContext(dispatcherProvider.defaultDispatcher) {
                    storage.setBroadcastClass(currentClass)
                }
            }
        }
    }

    override fun updateFirebaseToken(token: String): Call<Boolean> = buildHttpCall {
        registrationMutex.withLock {
            val pendingLogout = storage.getLogoutState()?.takeIf { !it.logoutComplete }
            if (pendingLogout != null) {
                return@withLock applyLogout(pendingLogout.pushEnabled, token, restoreReadiness = true)
            }
            val device = storage.getDevicePayload() ?: appoxeeAdapter.getDevice() ?: return@withLock false
            if (device.pushToken?.isNotEmpty() == true) {
                appoxeeAdapter.optIn(token)
            } else {
                appoxeeAdapter.optOut(token)
            }
        }
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun <T> buildHttpCall(
        call: suspend () -> T
    ): Call<T> {
        val work = channelWork
        return HttpCall(
            scope = internalScope,
            call = {
                check(channelWork === work && !changingChannel) {
                    "SDK channel changed or is reinitializing; create a new request when ready"
                }
                // All execution forms (enqueue, execute, asSuspend) belong to the channel.
                // Retirement cancels these operations; bootstrap waits for them to finish
                // before changing shared registration or cache state.
                val operation = work.scope.async(dispatcherProvider.ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    check(channelWork === work && !changingChannel) { "SDK channel changed" }
                    call()
                }
                try {
                    val result = operation.await()
                    check(channelWork === work) { "SDK channel changed" }
                    result
                } finally {
                    // Preserve caller cancellation even though the SDK also owns the operation.
                    operation.cancel()
                }
            },
            dispatchersProvider = dispatcherProvider,
            validateDelivery = { check(channelWork === work) { "SDK channel changed" } }
        )
    }
}
