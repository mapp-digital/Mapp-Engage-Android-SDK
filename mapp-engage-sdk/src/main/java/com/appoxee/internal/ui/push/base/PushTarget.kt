package com.appoxee.internal.ui.push.base

import com.appoxee.internal.container.AppoxeeContainer
import com.appoxee.internal.migration.sameRegistrationChannel
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.shared.AppoxeeOptions
import com.google.firebase.messaging.RemoteMessage
import java.security.MessageDigest
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal enum class PushDelivery { HANDLED, RETRY, DISCARDED, FAILED }

internal data class PushTarget(val channel: String, val contact: String?, val alias: String?) {
    fun matchesChannel(options: AppoxeeOptions?): Boolean = options?.pushChannelKey() == channel

    fun matchesDevice(device: DevicePayload): Boolean = if (contact != null) {
        device.dmcUserId?.pushKey() == contact
    } else {
        alias != null && device.alias?.pushKey() == alias
    }
}

internal data class PushRegistration(
    val options: AppoxeeOptions,
    val device: DevicePayload?,
    val legacyAlias: String?,
    val canRenderLocally: Boolean,
) {
    fun targetFor(message: RemoteMessage): PushTarget? {
        val contact = message.data["user_id"]?.takeIf { it.isNotBlank() }
            ?: device?.dmcUserId?.takeIf { it.isNotBlank() }
        val alias = legacyAlias ?: device?.alias?.takeIf { it.isNotBlank() }
        if (contact == null && alias == null) return null
        return PushTarget(options.pushChannelKey(), contact?.pushKey(), alias?.pushKey())
    }
}

internal suspend fun AppoxeeContainer.readPushRegistration(requested: AppoxeeOptions?): PushRegistration? =
    withContext(dispatchersProvider.ioDispatcher) {
        val saved = storage.getInitOptions()
        val legacy = migrationHelper.getRegistrationOptions()?.takeIf {
            it.sdkKey.isNotBlank() && it.appId.isNotBlank() && it.tenantId.isNotBlank()
        }
        val legacyAlias = legacy?.let { migrationHelper.fetchRegistrationData()?.alias }
            ?.takeIf { it.isNotBlank() }
        val effective = requested ?: saved ?: legacy?.takeIf { legacyAlias != null }
            ?: return@withContext null
        val sameLegacyAlias = legacyAlias?.takeIf { effective.sameRegistrationChannel(legacy) }
        val device = storage.getDevicePayload()?.takeIf { effective.sameRegistrationChannel(saved) }
        PushRegistration(
            effective,
            device,
            sameLegacyAlias,
            sameLegacyAlias == null && device?.udidHashed != null && storage.getRegistrationDevice() != null,
        )
    }

private fun AppoxeeOptions.pushChannelKey(): String =
    JSONArray(listOf(server.value, sdkKey, appId, tenantId)).toString().pushKey()

private fun String.pushKey(): String = MessageDigest.getInstance("SHA-256")
    .digest(toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
