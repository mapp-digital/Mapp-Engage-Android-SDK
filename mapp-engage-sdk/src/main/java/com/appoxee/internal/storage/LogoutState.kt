package com.appoxee.internal.storage

import com.appoxee.internal.model.response.DevicePayload

internal data class LogoutState(
    val alias: String,
    val dmcUserId: String,
    val requiresRegistration: Boolean,
    val pushEnabled: Boolean,
    val logoutComplete: Boolean,
) {
    fun matches(device: DevicePayload): Boolean =
        device.alias == alias && device.dmcUserId == dmcUserId
}
