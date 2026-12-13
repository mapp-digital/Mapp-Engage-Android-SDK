package com.mapp.engagesample

import android.annotation.SuppressLint
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.appoxee.Appoxee
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.sdk.BuildConfig as SdkBuildConfig
import com.appoxee.shared.MappPush
import com.appoxee.shared.MappResult
import com.mapp.engagesample.configuration.ConfigurationStatus
import com.mapp.engagesample.configuration.SdkConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.not
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ErrorCollector
import org.junit.runner.RunWith
import java.net.URI
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

@RunWith(AndroidJUnit4::class)
class LiveLogoutTest {
    @get:Rule
    val checks = ErrorCollector()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val application = instrumentation.targetContext.applicationContext as SampleApplication

    @Test
    fun logoutRetainsPushAndRepeatedLogoutRetainsAnonymousIdentity() = runBlocking {
        val sdk = readySdk()
        val identified = identifyAndEnablePush(sdk)
        val anonymous = logout(sdk)
        checks.checkThat("First logout retained the identified contact ID",
            anonymous.id(), not(equalTo(identified.id())))
        checkAnonymousPush(sdk, anonymous, "First logout")

        val repeated = logout(sdk)
        checks.checkThat("Repeated logout changed the anonymous contact ID", repeated.id(), equalTo(anonymous.id()))
        checks.checkThat("Repeated logout changed the anonymous alias", repeated.alias, equalTo(anonymous.alias))
        checkAnonymousPush(sdk, repeated, "Repeated logout")
    }

    @Test
    fun logoutDisablesPushForAnonymousDevice() = runBlocking {
        val sdk = readySdk()
        val identified = identifyAndEnablePush(sdk)
        assertTrue("SDK returned false for logout(false)",
            sdk.logout(false).asSuspend().requireSuccess("Log out with push disabled"))
        val anonymous = sdk.getDevice().asSuspend().requireSuccess("Read opted-out anonymous device")
        assertTrue("Logout did not restore an anonymous alias", anonymous.alias.orEmpty().startsWith("AUTO_"))
        assertTrue("Logout retained the identified contact ID", anonymous.id() != identified.id())
        assertTrue("The anonymous device still has an active token", anonymous.pushToken.isNullOrBlank())
        assertTrue("The SDK reports push enabled after logout(false)",
            !sdk.isPushEnabled().asSuspend().requireSuccess("Read push status"))
    }

    @Test
    fun repeatedLogoutAfterProcessRestartKeepsAnonymousIdentity() = runBlocking {
        assumeTrue("Run after a successful logout in a previous instrumentation invocation",
            arguments.getString("logoutVerifyRestart") == "true")
        val sdk = readySdk()
        val previous = sdk.getDevice().asSuspend().requireSuccess("Read previously logged-out device")
        check(previous.alias.orEmpty().startsWith("AUTO_")) { "Expected an already anonymous test device" }
        val anonymous = logout(sdk)
        assertTrue("Logout after restart changed the anonymous contact ID", anonymous.id() == previous.id())
        assertEquals("Logout after restart changed the anonymous alias", previous.alias, anonymous.alias)
        checkAnonymousPush(sdk, anonymous, "Logout after restart")
    }

    @SuppressLint("HardwareIds")
    @Test
    fun probeLogoutRequest() = runBlocking {
        val variant = arguments.getString("logoutProbe")
        assumeTrue("Set logoutProbe to alias or alias-and-token",
            variant == "alias" || variant == "alias-and-token")
        val sdk = readySdk()
        val configuration = application.sdkConfiguration.state.value.configuration
        val deviceKey = Settings.Secure.getString(application.contentResolver, Settings.Secure.ANDROID_ID)
        check(!deviceKey.isNullOrBlank()) { "Android device key is unavailable" }
        val identified = identifyAndEnablePush(sdk)
        val token = checkNotNull(identified.pushToken)
        val wire = LogoutProbeApi(configuration, deviceKey)
        val registerFields = registrationFields()
        if (variant == "alias-and-token") {
            registerFields.put("pushToken", token).put("pushToken_bk", "")
        }
        val registration = wire.request("register", identified.alias, registerFields)
        val registeredId = registration.optString("dmcUserId")
        val registeredAlias = registration.optJSONArray("register")?.let { aliases ->
            (0 until aliases.length()).map(aliases::optString).firstOrNull { it.startsWith("AUTO_") }
        }
        val changedId = registeredId.isNotBlank() && registeredId != identified.id()
        Log.i("Sdk2259LogoutProbe", "$variant register returned anonymous alias=${registeredAlias != null}, new ID=$changedId")
        assertTrue("Registration did not return a new contact ID", changedId)
        checkNotNull(registeredAlias) { "Registration did not return an anonymous alias" }

        wire.request("set", registeredAlias, JSONObject().put("pushToken", token).put("pushToken_bk", ""))
        val device = wire.request("get", registeredAlias, JSONArray(
            listOf("alias", "dmcUserId", "pushToken", "pushToken_bk", "UDIDHashed")
        )).optJSONObject("get") ?: error("Device lookup had no device payload")
        val sameAlias = device.optString("alias") == registeredAlias
        val sameId = device.optString("dmcUserId") == registeredId
        val activeTokenMatches = device.optString("pushToken") == token
        Log.i("Sdk2259LogoutProbe", "$variant opt-in accepted; lookup alias matches=$sameAlias, " +
            "ID matches=$sameId, active token matches=$activeTokenMatches")
        assertTrue("Lookup did not return the registered anonymous alias and ID", sameAlias && sameId)
        assertTrue("The anonymous device did not retain the active token", activeTokenMatches)
    }

    @Test
    fun logoutStopsOldContactPushAndDeliversAnonymousPush() = runBlocking {
        assumeTrue("Set logoutVerifyDelivery=true to run live campaign sends",
            arguments.getString("logoutVerifyDelivery") == "true")
        val sdk = readySdk()
        val sender = PushSender.load(application)
        val received = LogoutTestPushReceiver.received
        received.clear()
        sdk.setPushBroadcast(LogoutTestPushReceiver::class.java)
        try {
            val identified = identifyAndEnablePush(sdk)
            sender.send(identified.id(), sender.baseline)
            val baseline = received.pollMatching(DELIVERY_WINDOW_MS) {
                it.title == sender.baseline.title && it.userId == identified.id()
            }
            check(baseline) { "The baseline campaign did not reach the identified device" }

            val anonymous = logout(sdk)
            assertNotEquals("Logout retained the identified contact ID", identified.id(), anonymous.id())
            checkAnonymousPush(sdk, anonymous, "Logout before delivery check")
            sender.send(identified.id(), sender.verification)
            sender.send(anonymous.id(), sender.verification)

            val deadline = SystemClock.elapsedRealtime() + DELIVERY_WINDOW_MS
            var deliveredToAnonymous = false
            while (SystemClock.elapsedRealtime() < deadline) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                val push = received.poll(remaining, TimeUnit.MILLISECONDS) ?: break
                if (push.title != sender.verification.title) continue
                assertNotEquals("Push for the signed-out contact reached the device", identified.id(),
                    push.userId)
                if (push.userId == anonymous.id()) deliveredToAnonymous = true
            }
            assertTrue("The verification campaign did not reach the anonymous device",
                deliveredToAnonymous)
        } finally {
            sdk.setPushBroadcast(MyPushBroadcast::class.java)
            received.clear()
        }
    }

    private suspend fun readySdk(): Appoxee {
        val expectedAppId = arguments.getString("logoutTestAppId")
        assumeTrue("Set logoutTestAppId to the dedicated test channel's app ID",
            !expectedAppId.isNullOrBlank())
        assertEquals("The sample is configured for a different Engage app",
            expectedAppId, application.sdkConfiguration.state.value.configuration.appId)
        val state = withTimeout(READY_TIMEOUT_MS) {
            application.sdkConfiguration.state.first { it.status != ConfigurationStatus.APPLYING }
        }
        assertEquals("The sample did not initialize the SDK", ConfigurationStatus.READY, state.status)
        return Appoxee.instance()
    }

    @Suppress("DEPRECATION")
    private fun registrationFields(): JSONObject {
        val metrics = DisplayMetrics()
        application.getSystemService(WindowManager::class.java).defaultDisplay.getMetrics(metrics)
        return JSONObject()
            .put("osName", "Android")
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("clientVersion", SdkBuildConfig.VERSION_NAME)
            .put("locale", Locale.getDefault().toString())
            .put("timeZone", TimeZone.getDefault().id)
            .put("hardwareType", Build.HARDWARE)
            .put("density", metrics.densityDpi.toString())
            .put("vendorID", Build.MANUFACTURER)
            .put("osNumber", Build.VERSION.SDK_INT.toString())
            .put("resolution", "${metrics.widthPixels}x${metrics.heightPixels}")
    }

    private suspend fun identifyAndEnablePush(sdk: Appoxee): DevicePayload {
        val alias = "sdk-2259-${UUID.randomUUID()}@example.com"
        val identifiedId = sdk.setAlias(alias).asSuspend().requireSuccess("Set test contact alias")
        assertTrue("Unable to enable push for the test contact",
            sdk.enablePush(true).asSuspend().requireSuccess("Enable push"))
        val device = sdk.getDevice().asSuspend().requireSuccess("Read identified device")
        assertEquals(alias, device.alias)
        assertEquals("Device lookup returned a different identified contact", identifiedId, device.id())
        assertTrue("The identified device has no active push token", !device.pushToken.isNullOrBlank())
        return device
    }

    private suspend fun logout(sdk: Appoxee): DevicePayload {
        assertTrue("SDK returned false for logout(true)",
            sdk.logout(true).asSuspend().requireSuccess("Log out with push enabled"))
        return sdk.getDevice().asSuspend().requireSuccess("Read device after logout")
    }

    private suspend fun checkAnonymousPush(sdk: Appoxee, device: DevicePayload, stage: String) {
        checks.checkThat("$stage did not restore an anonymous alias",
            device.alias.orEmpty().startsWith("AUTO_"), equalTo(true))
        checks.checkThat("$stage left the device without an active push token",
            !device.pushToken.isNullOrBlank(), equalTo(true))
        checks.checkThat("$stage left SDK push disabled",
            sdk.isPushEnabled().asSuspend().requireSuccess("Read push status"), equalTo(true))
    }

    private fun DevicePayload.id(): String =
        checkNotNull(dmcUserId?.takeIf(String::isNotBlank)) { "The backend did not return a contact ID" }

    private fun <T> MappResult<T>.requireSuccess(operation: String): T & Any {
        check(isSuccess()) { "$operation failed (${getError()?.javaClass?.simpleName ?: "unknown error"})" }
        return checkNotNull(getData()) { "$operation returned no data" }
    }

    private fun BlockingQueue<MappPush>.pollMatching(
        timeoutMs: Long,
        matches: (MappPush) -> Boolean,
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            val push = poll(remaining, TimeUnit.MILLISECONDS) ?: return false
            if (matches(push)) return true
        }
        return false
    }

    private companion object {
        const val READY_TIMEOUT_MS = 45_000L
        const val DELIVERY_WINDOW_MS = 60_000L
    }
}

private class LogoutProbeApi(configuration: SdkConfiguration, private val deviceKey: String) {
    private val endpoint = URI("${configuration.server.value.trimEnd('/')}/api/v3/device").toURL()
    private val sdkKey = configuration.sdkKey

    suspend fun request(action: String, alias: String?, fields: Any): JSONObject =
        withContext(Dispatchers.IO) {
            val actions = JSONObject().put(action, fields)
                .put("time", System.currentTimeMillis()).put("requestId", UUID.randomUUID().toString())
            val request = JSONObject().put("key", deviceKey).put("alias", alias).put("actions", actions)
            val connection = endpoint.openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = "PUT"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.doOutput = true
                connection.setRequestProperty("X_KEY", sdkKey)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                check(status in 200..299) { "$action returned HTTP $status" }
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val response = runCatching { JSONObject(body) }.getOrNull()
                    ?: error("$action returned an invalid JSON response")
                val metadata = response.optJSONObject("metadata")
                val apiStatus = metadata?.optInt("statusCode", status) ?: status
                check(apiStatus in 200..299 && metadata?.optBoolean("error") != true) {
                    "$action returned API error status $apiStatus"
                }
                response.optJSONObject("payload") ?: JSONObject()
            } finally {
                connection.disconnect()
            }
        }
}

private data class Campaign(val id: Long, val title: String)

private class PushSender(
    private val endpoint: URI,
    private val authorization: String,
    val baseline: Campaign,
    val verification: Campaign,
) {
    suspend fun send(recipientId: String, campaign: Campaign) = withContext(Dispatchers.IO) {
        val recipient = recipientId.toLong()
        val url = URI(endpoint.scheme, null, endpoint.host, endpoint.port, endpoint.path,
            "recipientId=$recipient&campaignId=${campaign.id}", null).toURL()
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", authorization)
            assertEquals("Engage sendSingle did not accept the test push", 204, connection.responseCode)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        fun load(application: SampleApplication): PushSender {
            val fixture = application.filesDir.resolve("logout-push-test.json")
            check(fixture.isFile) { "Missing app-private logout-push-test.json fixture" }
            val config = JSONObject(fixture.readText())
            require(config.getString("appId") == application.sdkConfiguration.state.value.configuration.appId) {
                "The push fixture does not match the configured test app"
            }
            val endpoint = URI(config.getString("sendSingleUrl"))
            require(endpoint.scheme == "https" && endpoint.host != null && endpoint.userInfo == null &&
                endpoint.query == null && endpoint.fragment == null &&
                endpoint.path.endsWith("/mobilePush/sendSingle")) {
                "Set sendSingleUrl to the HTTPS Engage mobilePush/sendSingle endpoint without a query"
            }
            val baseline = Campaign(config.getLong("baselineCampaignId"), config.getString("baselineTitle"))
            val verification = Campaign(config.getLong("verificationCampaignId"),
                config.getString("verificationTitle"))
            require(baseline.id > 0 && verification.id > 0 && baseline.id != verification.id &&
                baseline.title.isNotBlank() && verification.title.isNotBlank() &&
                baseline.title != verification.title) {
                "Configure two distinct test campaigns with distinct nonempty titles"
            }
            val authorization = config.getString("authorization")
            require(authorization.startsWith("Basic ") && authorization.length > "Basic ".length &&
                '\r' !in authorization && '\n' !in authorization) { "Set an Engage Basic Authorization header" }
            return PushSender(endpoint, authorization, baseline, verification)
        }
    }
}
