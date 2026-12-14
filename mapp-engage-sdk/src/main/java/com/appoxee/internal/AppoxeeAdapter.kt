package com.appoxee.internal

import android.annotation.SuppressLint
import androidx.annotation.VisibleForTesting
import com.appoxee.internal.model.request.RegisterDevice
import com.appoxee.internal.model.request.UpdateDevice
import com.appoxee.internal.model.request.geo.GeoEvent
import com.appoxee.internal.model.response.AppConfigPayload
import com.appoxee.internal.model.response.DefaultResponse
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.internal.model.response.RegisterPayload
import com.appoxee.internal.model.response.ResponseData
import com.appoxee.internal.model.response.geo.RegionsResponse
import com.appoxee.internal.model.response.inapp.InappResponse
import com.appoxee.internal.model.response.inbox.InboxMessagesResponse
import com.appoxee.internal.network.EngageApi
import com.appoxee.internal.network.response.Response
import com.appoxee.internal.storage.LogoutState
import com.appoxee.internal.storage.Storage
import com.appoxee.internal.util.LibraryExtensions.toUtcString
import com.appoxee.internal.util.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date
import java.util.Objects

@SuppressLint("HardwareIds")
internal class AppoxeeAdapter(
    private val engageApi: EngageApi,
    private val storage: Storage,
) {
    private val identityMutex = Mutex()

    /**
     * Get device payload from server and save it to a local storage
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal suspend fun refreshDevicePayload(): DevicePayload? {
        return getDevice()
    }

    internal suspend fun register(deviceModel: RegisterDevice): RegisterPayload? = identityMutex.withLock {
        if (storage.getLogoutState() != null) return@withLock null
        val response = engageApi.registerDevice(deviceModel)
        val payload = response.takeIf { it.isAccepted() }?.data?.payload
            ?.takeIf { it.dmcUserId.isNotBlank() }
        payload?.let {
            val device = storage.getDevicePayload()
            storage.saveDevicePayload(
                DevicePayload(
                    dmcUserId = it.dmcUserId,
                    udidHashed = device?.udidHashed,
                    pushTokenBk = device?.pushTokenBk,
                    pushToken = device?.pushToken,
                    alias = it.alias?.takeIf { alias -> alias.isNotBlank() } ?: device?.alias
                )
            )
        }
        payload
    }

    internal suspend fun updateDevice(
        alias: String,
        params: Map<String, String>
    ): Response<ResponseData<DefaultResponse>> {
        val deviceToUpdate = UpdateDevice(params)
        val response = engageApi.updateDevice(alias = alias, updateDevice = deviceToUpdate)
        return response
    }

    internal suspend fun setAlias(
        alias: String,
        resendCustomAttributes: Boolean = false
    ): DevicePayload? = identityMutex.withLock {
        require(!(alias.isEmpty())) { throw IllegalArgumentException("Alias can not be empty!") }
        val logoutState = storage.getLogoutState()
        check(logoutState?.requiresRegistration != true || !alias.startsWith("AUTO_")) {
            "An anonymous alias cannot replace a pending logout"
        }
        val device = storage.getDevicePayload()
        // new alias same as old alias
        if (Objects.equals(device?.alias, alias)) {
            return@withLock device
        }
        // alias has changed, update value to a server
        val response = engageApi.setAlias(alias)
        if (response.isSuccess() && response.data?.metadata?.statusCode == 200 && !response.data.metadata.error
        ) {
            val dmcUserId = response.data.payload?.dmcUserId
                ?.takeIf { it.isNotBlank() }
                ?: throw Throwable("Missing dmcUserId in set alias response")
            val updatedDevice = DevicePayload(
                dmcUserId = dmcUserId,
                udidHashed = device?.udidHashed,
                pushTokenBk = device?.pushTokenBk,
                pushToken = device?.pushToken,
                alias = alias
            )
            if (logoutState == null) storage.saveDevicePayload(updatedDevice)
            else storage.saveLogoutState(null, updatedDevice)
            if (resendCustomAttributes) {
                resyncCustomAttributes()
            }
            updatedDevice
        } else {
            throw Throwable(
                response.error?.message ?: response.data?.metadata?.errorMessage
                ?: "Failed to set alias"
            )
        }
    }

    internal suspend fun getAlias(): String {
        return storage.getDevicePayload()?.alias ?: ""
    }

    internal suspend fun getDevice(): DevicePayload? = identityMutex.withLock {
        refreshDevice(storage.getLogoutState())
    }

    internal suspend fun confirmRegistration(dmcUserId: String, pushEnabled: Boolean): DevicePayload? =
        identityMutex.withLock {
            val response = engageApi.getDevice()
            val device = response.takeIf { it.isAccepted() }?.data?.payload ?: return@withLock null
            val hasPushToken = !device.pushToken.isNullOrBlank()
            if (device.dmcUserId != dmcUserId || device.udidHashed.isNullOrBlank() || hasPushToken != pushEnabled) {
                return@withLock null
            }

            storage.saveDevicePayload(device)
            storage.updateDeviceFetchTimestamp()
            device
        }

    private suspend fun refreshDevice(logoutState: LogoutState?): DevicePayload? {
        if (logoutState?.requiresRegistration == true) return null
        val result = engageApi.getDevice()
        if (result.isSuccess() && result.data?.metadata?.error != true) {
            result.data?.payload?.let { devicePayload ->
                if (logoutState != null && !logoutState.matches(devicePayload)) return null
                storage.saveDevicePayload(devicePayload)
                storage.updateDeviceFetchTimestamp()
            }
            return result.data?.payload
        }
        return null
    }

    internal suspend fun optIn(pushToken: String, refreshDevice: Boolean = true): Boolean = identityMutex.withLock {
        val logoutState = storage.getLogoutState()
        if (logoutState?.requiresRegistration == true) return@withLock false
        val device = storage.getDevicePayload()
        if (pushToken == device?.pushToken) {
            return@withLock true
        }
        val response = engageApi.optIn(pushToken = pushToken)
        if (refreshDevice) refreshDevice(logoutState)
        response.isSuccess()
    }

    internal suspend fun optOut(pushToken: String, refreshDevice: Boolean = true): Boolean = identityMutex.withLock {
        val logoutState = storage.getLogoutState()
        if (logoutState?.requiresRegistration == true) return@withLock false
        val device = storage.getDevicePayload()
        if (Objects.equals(pushToken, device?.pushTokenBk)) {
            return@withLock true
        }
        val response = engageApi.optOut(pushTokenBk = pushToken)
        if (refreshDevice) refreshDevice(logoutState)
        response.isSuccess()
    }

    internal suspend fun getAppConfig(): Response<ResponseData<AppConfigPayload>> {
        return engageApi.getAppConfig()
    }

    internal suspend fun fetchInboxMessages(event: String): InboxMessagesResponse? {
        val response = engageApi.fetchInboxMessages(eventName = event)
        return if (response.isSuccess()) response.data
        else throw Throwable(response.error)
    }

    internal suspend fun fetchInappMessages(event: String): InappResponse? {
        val response = engageApi.fetchInApp(eventName = event)
        return response.data
    }

    internal suspend fun addTags(tags: Set<String>): Response<ResponseData<DefaultResponse>> {
        val existingTags = storage.getTags()
        val tagsToSync = tags.filterNot { existingTags.contains(it) }.toList()
        if (tagsToSync.isNotEmpty()) {
            val response = engageApi.addTags(tagsToSync)
            if (response.isSuccess()) {
                storage.addTags(tagsToSync)
            }
            return response
        }
        return Response.success(200, null)
    }

    internal suspend fun removeTags(tags: Set<String>): Response<ResponseData<DefaultResponse>> {
        val existingTags = storage.getTags()
        val tagsToRemove = tags.filter { existingTags.contains(it) }.toList()
        if (tagsToRemove.isNotEmpty()) {
            val response = engageApi.removeTags(tagsToRemove)
            if (response.isSuccess()) {
                storage.removeTags(tagsToRemove)
            }
            return response
        }
        return Response.success(200, null)
    }

    internal suspend fun getTags(): List<String> {
        return storage.getTags()
    }

    internal suspend fun resyncCustomAttributes() {
        // get cached attributes
        val cachedAttributes = storage.getCustomAttributesCache().attributes
        if (cachedAttributes.isEmpty()) return
        val response = engageApi.addCustomAttributes(cachedAttributes)
        if (response.isSuccess()) {
            storage.setCustomAttributesCache(cachedAttributes)
        } else {
            Logger.e(
                "AppoxeeAdapter",
                "resyncCustomAttributes() failed: ${response.error?.message}"
            )
        }
    }

    internal suspend fun addCustomAttributes(attributes: Map<String, Any?>): Response<ResponseData<DefaultResponse>> {
        // get cached attributes
        val cachedAttributes = storage.getCustomAttributesCache()

        // holder map for real updates to a backend
        val attributesToUpdate = mutableMapOf<String, Any?>()

        // cache validity indicator
        val cacheIsValid = cachedAttributes.isCacheValid()

        // iterate over custom attributes and compare with cached values
        // take only non-existing or changed value to update to a backend
        attributes.forEach { (key, value) ->
            val cachedValue = cachedAttributes.attributes.getOrElse(key) { null }

            val valueToUpdate = if (value is Date) {
                value.toUtcString()
            } else {
                value
            }

            if (!cacheIsValid || cachedValue != valueToUpdate) {
                attributesToUpdate[key] = valueToUpdate
            }
        }

        // send custom attributes to a backend if map is not empty
        return if (attributesToUpdate.isNotEmpty()) {
            val response = engageApi.addCustomAttributes(attributesToUpdate)
            if (response.isSuccess()) {
                val mergedAttributes =
                    cachedAttributes.attributes.toMutableMap().apply { putAll(attributesToUpdate) }
                storage.setCustomAttributesCache(mergedAttributes)
            }
            response
        } else {
            // return success for case when there is no new custom attributes to update
            Response.success(
                data = ResponseData(),
                statusCode = 200
            )
        }
    }

    internal suspend fun getCustomAttributes(attributes: List<String>): Response<ResponseData<Map<String, Any?>>> {
        return engageApi.getCustomAttributes(attributes)
    }

    internal suspend fun getRegions(
        lat: Double,
        lng: Double,
        version: Int,
        pageSize: Int
    ): Response<ResponseData<RegionsResponse>> {
        return engageApi.getRegions(lat, lng, version, pageSize)
    }

    internal suspend fun eventRegions(
        geoEvent: GeoEvent,
        latitude: Double,
        longitude: Double,
        regionId: Long,
        version: Int
    ): Response<ResponseData<DefaultResponse>> {
        return engageApi.regionEvent(geoEvent, latitude, longitude, regionId, version)
    }

    internal suspend fun activate(timestamp: Long): Response<ResponseData<DefaultResponse>> {
        return engageApi.activate(timestamp)
    }

    internal suspend fun logout(
        registration: RegisterDevice,
        pushEnabled: Boolean,
        resolvePushToken: suspend () -> String?,
    ): Boolean = identityMutex.withLock {
        val existingState = storage.getLogoutState()
        val cachedDevice = storage.getDevicePayload()
        val state = existingState ?: beginLogout(cachedDevice, pushEnabled) ?: return@withLock false
        val anonymous = if (state.requiresRegistration) {
            registerAnonymous(registration, state, pushEnabled, retrying = existingState != null)
                ?: return@withLock false
        } else {
            state.copy(pushEnabled = pushEnabled).also { next ->
                val device = cachedDevice?.takeIf(next::matches)
                    ?: DevicePayload(dmcUserId = next.dmcUserId, alias = next.alias)
                storage.saveLogoutState(next, device)
            }
        }

        val pushToken = resolvePushToken()?.takeIf(String::isNotBlank) ?: return@withLock false
        val updated = if (pushEnabled) engageApi.optIn(pushToken) else engageApi.optOut(pushToken)
        if (!updated.isAccepted()) return@withLock false
        val updatedId = updated.data?.payload?.dmcUserId
        if (!updatedId.isNullOrBlank() && updatedId != anonymous.dmcUserId) return@withLock false
        val lookup = engageApi.getDevice()
        val device = lookup.data?.payload ?: return@withLock false
        if (!lookup.isAccepted() || !anonymous.matches(device)) return@withLock false

        val applied = if (pushEnabled) device.pushToken == pushToken else device.pushToken.isNullOrEmpty()
        storage.saveLogoutState(if (applied) anonymous.copy(logoutComplete = true) else anonymous, device)
        storage.updateDeviceFetchTimestamp()
        applied
    }

    private suspend fun beginLogout(cachedDevice: DevicePayload?, pushEnabled: Boolean): LogoutState? {
        val device = cachedDevice?.takeIf { !it.alias.isNullOrBlank() && !it.dmcUserId.isNullOrBlank() }
            ?: engageApi.getDevice().takeIf { it.isAccepted() }?.data?.payload
            ?: return null
        val alias = device.alias?.takeIf(String::isNotBlank) ?: return null
        val dmcUserId = device.dmcUserId?.takeIf(String::isNotBlank) ?: return null
        return LogoutState(alias, dmcUserId, requiresRegistration = true, pushEnabled = pushEnabled, logoutComplete = false)
            .also { storage.saveLogoutState(it, null) }
    }

    private suspend fun registerAnonymous(
        registration: RegisterDevice,
        previous: LogoutState,
        pushEnabled: Boolean,
        retrying: Boolean,
    ): LogoutState? {
        val pending = previous.copy(pushEnabled = pushEnabled)
        if (pending != previous) storage.saveLogoutState(pending, null)
        val response = try {
            engageApi.registerDevice(registration, alias = previous.alias)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!retrying) throw error
            null
        }
        val registered = response?.takeIf { it.isAccepted() }?.data?.payload
        val anonymous = anonymousIdentity(registered?.alias, registered?.dmcUserId, pending)
            ?: (if (retrying) findCompletedRegistration(pending) else null)
            ?: return null

        storage.saveLogoutState(anonymous, DevicePayload(alias = anonymous.alias, dmcUserId = anonymous.dmcUserId))
        storage.saveRegistrationDevice(registration)
        return anonymous
    }

    private suspend fun findCompletedRegistration(previous: LogoutState): LogoutState? {
        // A cancelled request may have reached the server. The active cache is empty,
        // so this lookup uses the device key to discover the result of that registration.
        val device = engageApi.getDevice().takeIf { it.isAccepted() }?.data?.payload ?: return null
        return anonymousIdentity(device.alias, device.dmcUserId, previous)
    }

    private fun anonymousIdentity(alias: String?, id: String?, previous: LogoutState): LogoutState? {
        if (alias == null || !alias.startsWith("AUTO_") || alias.length == "AUTO_".length) return null
        if (id.isNullOrBlank() || id == previous.dmcUserId) return null
        return previous.copy(alias = alias, dmcUserId = id, requiresRegistration = false)
    }

    private fun Response<out ResponseData<*>>.isAccepted(): Boolean =
        isSuccess() && data?.metadata?.let { !it.error && it.statusCode in 200..299 } != false
}
