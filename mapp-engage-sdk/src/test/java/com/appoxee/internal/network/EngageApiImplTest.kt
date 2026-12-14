package com.appoxee.internal.network

import com.appoxee.internal.model.request.RegisterDevice
import com.appoxee.internal.model.request.events.ClickType
import com.appoxee.internal.model.request.events.EventType
import com.appoxee.internal.model.request.events.TrackingKey
import com.appoxee.internal.model.request.geo.GeoEvent
import com.appoxee.internal.model.response.AppConfigPayload
import com.appoxee.internal.model.response.DefaultResponse
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.internal.model.response.Metadata
import com.appoxee.internal.model.response.RegisterPayload
import com.appoxee.internal.model.response.ResponseData
import com.appoxee.internal.model.response.geo.RegionsResponse
import com.appoxee.internal.network.exceptions.DeviceNotRegisteredException
import com.appoxee.internal.network.response.BaseAdapter
import com.appoxee.internal.network.response.InappAdapter
import com.appoxee.internal.network.response.InboxAdapter
import com.appoxee.internal.network.response.Response
import com.appoxee.internal.network.response.ResponseAdapter
import com.appoxee.internal.provider.DeviceProvider
import com.appoxee.internal.provider.DeviceProviderImpl
import com.appoxee.internal.storage.InMemoryStorageImpl
import com.appoxee.internal.storage.Storage
import com.appoxee.shared.AppoxeeOptions
import com.google.common.truth.Truth
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.spyk
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.UUID

internal class EngageApiImplTest {
    private lateinit var engageApi: EngageApi

    private lateinit var networkClient: NetworkClient

    private lateinit var options: AppoxeeOptions

    private lateinit var deviceProvider: DeviceProvider

    private lateinit var registerDevice: RegisterDevice

    private lateinit var request: Request

    private lateinit var registerPayload: RegisterPayload

    private lateinit var devicePayload: DevicePayload

    private lateinit var metadata: Metadata

    private lateinit var storage: Storage

    @Before
    fun setUp() {
        mockkConstructor(Request.Put::class)
        mockkConstructor(Response.Error::class)

        options = mockk<AppoxeeOptions>()
        every { options.appId } returns "603123"
        every { options.tenantId } returns "2345"
        every { options.server } returns AppoxeeOptions.Server.TEST
        every { options.sdkKey } returns "23490834290328.3432434"
        every { options.connectionTimeout } returns 20_000
        every { options.readTimeout } returns 20_000

        storage = spyk(InMemoryStorageImpl())
        coEvery { storage.getInitOptions() } coAnswers { options }

        request = mockk() {
            every { anyConstructed<Request.Put>().path } answers { "/v3/device" }
        }

        registerPayload = mockk<RegisterPayload>()
        every { registerPayload.dmcUserId } returns "24342309"
        every { registerPayload.alias } returns "user1@mapp.com"
        every { registerPayload.toJSON() } answers { callOriginal() }

        devicePayload = mockk<DevicePayload>()
        every { devicePayload.dmcUserId } returns "24342309"
        every { devicePayload.alias } returns "user1@mapp.com"
        every { devicePayload.toJSON() } answers { callOriginal() }

        metadata = mockk<Metadata>()
        every { metadata.statusCode } returns 200
        every { metadata.error } returns false

        networkClient = mockk(relaxed = true)

        deviceProvider = mockk<DeviceProviderImpl>(relaxed = true) {
            every { getOSName() } answers { "Android" }
            every { getOSNumber() } answers { "14" }
            every { getAppVersion() } answers { "1.2.3" }
            every { getClientVersion() } answers { "1.0.0" }
            every { getLocale() } answers { "en" }
            every { getTimeZone() } answers { "Belgrade/Serbia" }
            every { getHardwareType() } answers { "Samsung s23 Ultra" }
            every { getDensity() } answers { "300dpi" }
            every { getResolution() } answers { "2160x1440" }
            every { getVendorId() } answers { "Samsung" }
            every { getUniqueDeviceId() } answers { UUID.randomUUID().toString() }
            every { generateRegistrationDevice() } answers { callOriginal() }
        }

        registerDevice = mockk<RegisterDevice>(relaxed = true)

        every { deviceProvider.generateRegistrationDevice() } answers { callOriginal() }

        engageApi = spyk(EngageApiImpl(networkClient, storage, deviceProvider))
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `push request uses one configuration for tenant body and credentials`() = runTest {
        storage.saveDevicePayload(DevicePayload(dmcUserId = "user"))
        val nextOptions = AppoxeeOptions(AppoxeeOptions.Server.L3, "other-key", "other-app", "other-tenant")
        coEvery { storage.getInitOptions() } returnsMany listOf(options, nextOptions)
        val captured = slot<Request>()
        coEvery { networkClient.execute(capture(captured), any<ResponseAdapter<ResponseData<Boolean>>>()) } returns
            Response.success(200, ResponseData(payload = true))

        engageApi.pushEvent(1L, 2L, ClickType.LAUNCH_APP, EventType.CLICK)

        val sent = captured.captured
        Truth.assertThat(sent.requestBody!!.asJson().getString("customer_id")).isEqualTo("2345")
        Truth.assertThat(sent.headers["X_KEY"]).isEqualTo(options.sdkKey)
        Truth.assertThat(sent.configuration!!.tenantId).isEqualTo("2345")
        coVerify(exactly = 1) { storage.getInitOptions() }
    }

    @Test
    fun `register devices successful`() = runTest {
        val registerAdapter = mockk<BaseAdapter<RegisterPayload>> {}

        coEvery { networkClient.execute(request, registerAdapter) } coAnswers {
            Response.success(200, ResponseData(metadata = metadata, payload = registerPayload))
        }

        coEvery { engageApi.registerDevice(registerDevice) } coAnswers {
            networkClient.execute(
                request, registerAdapter
            )
        }

        val apiResponse = engageApi.registerDevice(registerDevice)
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.registerDevice(registerDevice) }
        coVerify(atLeast = 1) { networkClient.execute(request, registerAdapter) }
    }

    @Test
    fun `register device error`() = runTest {
        val registerAdapter = mockk<BaseAdapter<RegisterPayload>>()

        coEvery { networkClient.execute(request, registerAdapter) } coAnswers {
            Response.error(DeviceNotRegisteredException())
        }

        coEvery { engageApi.registerDevice(registerDevice) } coAnswers {
            networkClient.execute(
                request, registerAdapter
            )
        }

        val apiResponse = engageApi.registerDevice(registerDevice)
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.error).isNotNull()
        coVerify(atLeast = 1) { engageApi.registerDevice(registerDevice) }
        coVerify(atLeast = 1) { networkClient.execute(request, registerAdapter) }
    }

    @Test
    fun `logout registration includes the previous alias only when supplied`() = runTest {
        unmockkConstructor(Request.Put::class)
        every { deviceProvider.getUniqueDeviceId() } returns "device-key"
        val api = EngageApiImpl(networkClient, storage, deviceProvider)
        val requests = mutableListOf<Request>()
        coEvery {
            networkClient.execute(capture(requests), any<ResponseAdapter<ResponseData<RegisterPayload>>>())
        } returns Response.success(200, ResponseData(payload = RegisterPayload("anonymous-user", "AUTO_app_hash")))

        val registration = RegisterDevice(osName = "Android")
        api.registerDevice(registration)
        api.registerDevice(registration, alias = "previous-alias")

        Truth.assertThat(requests[0].requestBody!!.asJson().has("alias")).isFalse()
        val logoutBody = requests[1].requestBody!!.asJson()
        Truth.assertThat(logoutBody.getString("key")).isEqualTo("device-key")
        Truth.assertThat(logoutBody.getString("alias")).isEqualTo("previous-alias")
        Truth.assertThat(logoutBody.getJSONObject("actions").getJSONObject("register").has("pushToken"))
            .isFalse()
    }

    @Test
    fun `get device includes cached alias and requested fields`() = runTest {
        unmockkConstructor(Request.Put::class)
        val alias = "user@example.com"
        storage.saveDevicePayload(DevicePayload(alias = alias))
        every { deviceProvider.getUniqueDeviceId() } returns "device-key"
        val api = EngageApiImpl(networkClient, storage, deviceProvider)
        val capturedRequest = slot<Request>()
        coEvery {
            networkClient.execute(capture(capturedRequest), any<ResponseAdapter<ResponseData<DevicePayload>>>())
        } returns Response.success(200, ResponseData(payload = DevicePayload(alias = alias)))

        api.getDevice()

        val body = capturedRequest.captured.requestBody!!.asJson()
        Truth.assertThat(body.getString("key")).isEqualTo("device-key")
        Truth.assertThat(body.getString("alias")).isEqualTo(alias)
        val fields = body.getJSONObject("actions").getJSONArray("get")
        Truth.assertThat((0 until fields.length()).map { fields.getString(it) })
            .containsExactly("alias", "dmcUserId", "pushToken", "pushToken_bk", "UDIDHashed")
    }

    @Test
    fun `get device without cached device omits alias for first registration`() = runTest {
        unmockkConstructor(Request.Put::class)
        val capturedRequest = slot<Request>()
        coEvery {
            networkClient.execute(capture(capturedRequest), any<ResponseAdapter<ResponseData<DevicePayload>>>())
        } returns Response.success(200, ResponseData(payload = DevicePayload()))

        engageApi.getDevice()

        Truth.assertThat(capturedRequest.captured.requestBody!!.asJson().has("alias")).isFalse()
    }

    @Test
    fun `get device successful`() = runTest {
        val adapter = mockk<BaseAdapter<DevicePayload>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.getDevice() } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getDevice()
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.getDevice() }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get device error`() = runTest {
        val adapter = mockk<BaseAdapter<DevicePayload>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.getDevice() } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getDevice()
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.getDevice() }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `activate successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.activate(2000) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.activate(2000)
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.activate(2000) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `activate error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.activate(2000) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.activate(2000)
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.activate(2000) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `set alias successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.setAlias("user2@mapp.com") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.setAlias("user2@mapp.com")
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.setAlias("user2@mapp.com") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `set alias error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.setAlias("user2@mapp.com") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.setAlias("user2@mapp.com")
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.setAlias("user2@mapp.com") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get alias successful`() = runTest {
        val adapter = mockk<BaseAdapter<DevicePayload>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.getAlias() } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getAlias()
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.getAlias() }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get alias error`() = runTest {
        val adapter = mockk<BaseAdapter<DevicePayload>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.getAlias() } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getAlias()
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.getAlias() }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `optIn successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.optIn("1234") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.optIn("1234")
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.optIn("1234") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `optIn error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.optIn("") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.optIn("")
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.optIn("") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `optOut successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.optOut("1234") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.optOut("1234")
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.optOut("1234") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `optOut error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.optOut("") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.optOut("")
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.optOut("") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get App Config successful`() = runTest {
        val adapter = mockk<BaseAdapter<AppConfigPayload>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.getAppConfig() } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getAppConfig()
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.getAppConfig() }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get App Config error`() = runTest {
        val adapter = mockk<BaseAdapter<AppConfigPayload>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.getAppConfig() } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getAppConfig()
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.getAppConfig() }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `fetch inbox messages successful`() = runTest {
        val adapter = mockk<InboxAdapter> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(200, mockk(relaxed = true))
        }

        coEvery { engageApi.fetchInboxMessages("app_open") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.fetchInboxMessages("app_open")
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.fetchInboxMessages("app_open") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `fetch inbox messages error`() = runTest {
        val adapter = mockk<InboxAdapter> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.fetchInboxMessages("") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.fetchInboxMessages("")
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.fetchInboxMessages("") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `fetch inapp successful`() = runTest {
        val adapter = mockk<InappAdapter> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(200, mockk(relaxed = true))
        }

        coEvery { engageApi.fetchInApp("app_open") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.fetchInApp("app_open")
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.fetchInApp("app_open") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `fetch inapp error`() = runTest {
        val adapter = mockk<InappAdapter> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.fetchInApp("") } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.fetchInApp("")
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.fetchInApp("") }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `add tags successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.addTags(emptyList()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.addTags(emptyList())
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.addTags(emptyList()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `add tags error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.addTags(emptyList()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.addTags(emptyList())
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.addTags(emptyList()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `remove tags successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.removeTags(emptyList()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.removeTags(emptyList())
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.removeTags(emptyList()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `remove tags error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.removeTags(emptyList()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.removeTags(emptyList())
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.removeTags(emptyList()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `add custom attributes successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.addCustomAttributes(emptyMap()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.addCustomAttributes(emptyMap())
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.addCustomAttributes(emptyMap()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `add custom attributes error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.addCustomAttributes(emptyMap()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.addCustomAttributes(emptyMap())
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.addCustomAttributes(emptyMap()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get custom attributes successful`() = runTest {
        val adapter = mockk<BaseAdapter<Map<String, Any?>>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.getCustomAttributes(emptyList()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getCustomAttributes(emptyList())
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.getCustomAttributes(emptyList()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get custom attributes error`() = runTest {
        val adapter = mockk<BaseAdapter<Map<String, Any?>>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.getCustomAttributes(emptyList()) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getCustomAttributes(emptyList())
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.getCustomAttributes(emptyList()) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `send inapp event successful`() = runTest {
        val adapter = mockk<BaseAdapter<Boolean>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.inappEvent("1234", 1234, TrackingKey.IA_MSG_DISPLAYED) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.inappEvent("1234", 1234, TrackingKey.IA_MSG_DISPLAYED)
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.inappEvent("1234", 1234, TrackingKey.IA_MSG_DISPLAYED) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `send inapp event error`() = runTest {
        val adapter = mockk<BaseAdapter<Boolean>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.inappEvent("1234", 1234, TrackingKey.IA_MSG_DISPLAYED) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.inappEvent("1234", 1234, TrackingKey.IA_MSG_DISPLAYED)
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.inappEvent("1234", 1234, TrackingKey.IA_MSG_DISPLAYED) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `send push event successful`() = runTest {
        val adapter = mockk<BaseAdapter<Boolean>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery {
            engageApi.pushEvent(
                1234, 1, ClickType.OPEN_DIALER, EventType.CLICK
            )
        } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse =
            engageApi.pushEvent(1234, 1, ClickType.OPEN_DIALER, EventType.CLICK)
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) {
            engageApi.pushEvent(
                1234, 1, ClickType.OPEN_DIALER, EventType.CLICK
            )
        }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `send push event error`() = runTest {
        val adapter = mockk<BaseAdapter<Boolean>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery {
            engageApi.pushEvent(
                1234, 1, ClickType.OPEN_DIALER, EventType.CLICK
            )
        } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse =
            engageApi.pushEvent(1234, 1, ClickType.OPEN_DIALER, EventType.CLICK)
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) {
            engageApi.pushEvent(
                1234, 1, ClickType.OPEN_DIALER, EventType.CLICK
            )
        }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get regions successful`() = runTest {
        val adapter = mockk<ResponseAdapter<ResponseData<RegionsResponse>>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(200, mockk(relaxed = true))
        }

        coEvery { engageApi.getRegions(0.0, 0.0, 1, 20) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getRegions(0.0, 0.0, 1, 20)
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.getRegions(0.0, 0.0, 1, 20) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `get regions error`() = runTest {
        val adapter = mockk<ResponseAdapter<ResponseData<RegionsResponse>>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery { engageApi.getRegions(0.0, 0.0, 1, 20) } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.getRegions(0.0, 0.0, 1, 20)
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.getRegions(0.0, 0.0, 1, 20) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `send regions event successful`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.success(
                200, ResponseData(metadata = metadata, payload = mockk(relaxed = true))
            )
        }

        coEvery { engageApi.regionEvent(GeoEvent.ENTER, 0.0, 0.0, 50, 1) } coAnswers {
            networkClient.execute(request, adapter)
        }

        val apiResponse = engageApi.regionEvent(GeoEvent.ENTER, 0.0, 0.0, 50, 1)
        Truth.assertThat(apiResponse.isSuccess()).isTrue()
        Truth.assertThat(apiResponse.data).isNotNull()
        Truth.assertThat(apiResponse.error).isNull()

        coVerify(atLeast = 1) { engageApi.regionEvent(GeoEvent.ENTER, 0.0, 0.0, 50, 1) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }

    @Test
    fun `send regions event error`() = runTest {
        val adapter = mockk<BaseAdapter<DefaultResponse>> {}

        coEvery { networkClient.execute(request, adapter) } coAnswers {
            Response.error(SocketTimeoutException())
        }

        coEvery {
            engageApi.regionEvent(GeoEvent.ENTER, 0.0, 0.0, 50, 1)
        } coAnswers {
            networkClient.execute(
                request, adapter
            )
        }

        val apiResponse = engageApi.regionEvent(GeoEvent.ENTER, 0.0, 0.0, 50, 1)
        Truth.assertThat(apiResponse.isSuccess()).isFalse()
        Truth.assertThat(apiResponse.data).isNull()
        Truth.assertThat(apiResponse.error).isNotNull()

        coVerify(atLeast = 1) { engageApi.regionEvent(GeoEvent.ENTER, 0.0, 0.0, 50, 1) }
        coVerify(atLeast = 1) { networkClient.execute(request, adapter) }
    }
}
