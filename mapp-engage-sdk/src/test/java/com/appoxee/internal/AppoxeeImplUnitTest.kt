package com.appoxee.internal

import TestDispatchersProvider
import android.app.Application
import android.content.Context
import com.appoxee.internal.container.LifecycleCallbacksRegistration
import com.appoxee.internal.container.AppoxeeContainer
import com.appoxee.internal.container.PushContainer
import com.appoxee.internal.integration.IntelligenceEventSender
import com.appoxee.internal.migration.MigrationHelper
import com.appoxee.internal.migration.data.OldRegistration
import com.appoxee.internal.model.common.CustomAttributesCache
import com.appoxee.internal.model.request.RegisterDevice
import com.appoxee.internal.model.response.AppConfigPayload
import com.appoxee.internal.model.response.DefaultResponse
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.internal.model.response.Metadata
import com.appoxee.internal.model.response.ResponseData
import com.appoxee.internal.model.response.RegisterPayload
import com.appoxee.internal.model.response.inbox.InboxMessagesResponse
import com.appoxee.internal.network.EngageApi
import com.appoxee.internal.network.NetworkClient
import com.appoxee.internal.network.response.Response
import com.appoxee.internal.provider.DeviceProvider
import com.appoxee.internal.provider.ObserversProvider
import com.appoxee.internal.storage.LogoutState
import com.appoxee.internal.storage.Storage
import com.appoxee.internal.ui.push.base.PushManager
import com.appoxee.internal.ui.push.base.PushManagerImpl
import com.appoxee.internal.util.Logger
import com.appoxee.shared.AppoxeeObserver
import com.appoxee.shared.AppoxeeOptions
import com.appoxee.shared.LocalPushBroadcast
import com.appoxee.shared.MappResult
import com.google.android.gms.tasks.Tasks
import com.google.common.truth.Truth
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.RemoteMessage
import io.mockk.Ordering
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkClass
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class AppoxeeImplUnitTest {

    private lateinit var sut: AppoxeeImpl

    private lateinit var mockContext: Context
    private lateinit var mockApplication: Application

    private lateinit var mockOptions: AppoxeeOptions

    private lateinit var mockAppoxeeContainer: AppoxeeContainer
    private var registeredPushBroadcast: Class<*>? = null
    private val pushBroadcastMutex = Mutex()

    private lateinit var mockMigrationHelper: MigrationHelper

    private lateinit var mockStorage: Storage

    private lateinit var mockEngageApi: EngageApi

    private lateinit var mockDeviceProvider: DeviceProvider

    private lateinit var mockRegisterDevice: RegisterDevice

    private lateinit var mockAppoxeeAdapter: AppoxeeAdapter

    private lateinit var mockIntelligenceEventSender: IntelligenceEventSender

    private lateinit var mockNetworkClient: NetworkClient

    private lateinit var mockDevicePayload: DevicePayload

    private lateinit var mockOldRegistration: OldRegistration

    private lateinit var observersProvider: ObserversProvider

    private lateinit var testScope: TestScope
    private lateinit var testDispatcher: TestDispatcher

    private lateinit var testDispatchersProvider: TestDispatchersProvider

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        testDispatcher = StandardTestDispatcher()
        testScope = TestScope(testDispatcher)
        testDispatchersProvider = TestDispatchersProvider(testDispatcher)
        Dispatchers.setMain(testDispatchersProvider.mainDispatcher)
        mockkObject(Logger.Companion)
        every { Logger.d(any(), any()) } just runs
        every { Logger.w(any(), any(), any()) } just runs
        every { Logger.e(any(), any<String>(), any()) } just runs

        mockContext = mockk<Context>(relaxed = true)
        mockApplication = mockk<Application>(relaxed = true)
        every { mockApplication.applicationContext } returns mockContext
        mockNetworkClient = mockk(relaxUnitFun = true, relaxed = true)
        mockOptions = spyk(
            AppoxeeOptions(
                server = AppoxeeOptions.Server.TEST,
                sdkKey = "1111.22222",
                appId = "33333",
                tenantId = "44444"
            )
        )

        mockDevicePayload = DevicePayload(
            dmcUserId = "user1234",
            udidHashed = "348203948",
            pushTokenBk = "",
            pushToken = "token.1234",
            alias = "user@mapp.com"
        )

        mockOldRegistration = OldRegistration(
            alias = "user@mapp.com",
            isRegistered = true,
            pushEnabled = true,
            pushToken = "token.1234",
            timestamp = 1,
            tags = setOf("tag1", "tag2"),
            customAttributes = mapOf("color" to "blue", "age" to 30)
        )

        mockRegisterDevice = RegisterDevice(
            osName = "Android",
            appVersion = "1.0.0",
            clientVersion = "7.0.0",
            locale = "en",
            timeZone = "n/a",
            hardwareType = "samsung s24",
            density = "380dpi",
            vendorID = "Samsung",
            osNumber = "34",
            resolution = "1920x1080"
        )

        mockDeviceProvider = mockk(relaxed = true)
        mockStorage = mockk<Storage>(relaxed = true)
        coEvery { mockStorage.getLogoutState() } returns null
        coEvery { mockStorage.getDeviceFetchTimestamp() } returns System.currentTimeMillis()
        mockEngageApi = mockk(relaxed = true)
        mockMigrationHelper = mockk(relaxed = true)
        mockIntelligenceEventSender = mockk(relaxed = true)
        observersProvider = mockk(relaxed = true)
        mockAppoxeeAdapter = spyk(AppoxeeAdapter(mockEngageApi, mockStorage))

        coEvery { mockStorage.getDevicePayload() } coAnswers { mockDevicePayload }


        coEvery { mockAppoxeeAdapter.register(any()) } coAnswers {
            mockk(
                relaxed = true,
                relaxUnitFun = true
            )
        }
        coEvery { mockAppoxeeAdapter.getDevice() } coAnswers {
            mockk(
                relaxed = true,
                relaxUnitFun = true
            )
        }

        //mockAppoxeeContainer=spyk(AppoxeeContainer.getInstance(mockk(),testDispatchersProvider))
        mockAppoxeeContainer = mockk<AppoxeeContainer>(relaxed = true, relaxUnitFun = true)
        every { mockAppoxeeContainer.appoxeeAdapter } returns mockAppoxeeAdapter
        every { mockAppoxeeContainer.storage } returns mockStorage
        every { mockAppoxeeContainer.deviceProvider } returns mockDeviceProvider
        every { mockAppoxeeContainer.engageApi } returns mockEngageApi
        every { mockAppoxeeContainer.networkClient } returns mockNetworkClient
        every { mockAppoxeeContainer.intelligenceEventSender } returns mockIntelligenceEventSender
        every { mockAppoxeeContainer.lifecycleCallbacksRegistration } returns LifecycleCallbacksRegistration()
        every { mockAppoxeeContainer.initializationMutex } returns Mutex()
        every { mockAppoxeeContainer.pushBroadcastMutex } returns pushBroadcastMutex
        every { mockAppoxeeContainer.localPushBroadcast } answers { registeredPushBroadcast }
        every { mockAppoxeeContainer.localPushBroadcast = any() } answers {
            registeredPushBroadcast = firstArg()
        }

        sut = spyk(
            AppoxeeImpl(
                mockApplication,
                mockOptions,
                testDispatchersProvider,
                observersProvider,
                mockAppoxeeContainer
            ),
            recordPrivateCalls = true
        )

        every { sut.internalScope } returns testScope
        every { sut.application } returns mockApplication
        every { sut.appoxeeContainer } returns mockAppoxeeContainer
        every { sut.appoxeeAdapter } returns mockAppoxeeAdapter
        every { sut.deviceProvider } returns mockDeviceProvider
        every { sut.migrationHelper } returns mockMigrationHelper
        every { sut.observersProvider } returns observersProvider
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        unmockkAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `fresh installation confirms the identity from the register response`() = runTest {
        val id = checkNotNull(mockDevicePayload.dmcUserId)
        val registered = DevicePayload(dmcUserId = id, udidHashed = "server-device-id")
        coEvery { mockStorage.getDevicePayload() } returns null
        coEvery { mockMigrationHelper.getRegistrationOptions() } returns null
        coEvery { mockStorage.getRegistrationDevice() } returns null
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockAppoxeeAdapter.register(mockRegisterDevice) } returns RegisterPayload(id, "AUTO_test")
        coEvery { mockAppoxeeAdapter.confirmRegistration(id, false) } returns registered
        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

        Truth.assertThat(sut.validateRegistration()).isEqualTo(registered)

        coVerifyOrder {
            mockAppoxeeAdapter.register(mockRegisterDevice)
            sut.updateOptStatus(null, null, refreshDevice = false)
            mockAppoxeeAdapter.confirmRegistration(id, false)
            mockStorage.saveRegistrationDevice(mockRegisterDevice)
            mockStorage.saveDevicePayload(registered)
        }
        coVerify(exactly = 0) { mockAppoxeeAdapter.getDevice() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `changed registration refreshes device once after updating push status`() = testScope.runTest {
        // Finish constructor initialization before isolating each registration path.
        advanceUntilIdle()
        mockkStatic(FirebaseMessaging::class)
        val messaging = mockk<FirebaseMessaging>()
        every { FirebaseMessaging.getInstance() } returns messaging
        every { messaging.token } returns Tasks.forResult("new-token")
        coEvery { mockStorage.getRegistrationDevice() } returns null
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockMigrationHelper.getRegistrationOptions() } returns null
        coEvery { mockMigrationHelper.fetchRegistrationData() } returns null
        coEvery { mockAppoxeeAdapter.getDevice() } returns mockDevicePayload
        coEvery { mockEngageApi.optIn(any()) } returns Response.success(
            200, ResponseData(payload = DefaultResponse("user1234", emptyList()))
        )
        coEvery { mockEngageApi.optOut(any()) } returns Response.success(
            200, ResponseData(payload = DefaultResponse("user1234", emptyList()))
        )

        for (device in listOf(mockDevicePayload, DevicePayload(udidHashed = "device-id"))) {
            clearMocks(mockAppoxeeAdapter, mockEngageApi, answers = false)
            coEvery { mockStorage.getDevicePayload() } returns device

            sut.validateRegistration()

            coVerify(exactly = 1) { mockAppoxeeAdapter.getDevice() }
            coVerifyOrder {
                mockAppoxeeAdapter.register(mockRegisterDevice)
                sut.updateOptStatus(device, null, refreshDevice = false)
                mockAppoxeeAdapter.getDevice()
            }
            if (device?.pushToken?.isNotEmpty() == true) {
                coVerify(exactly = 1) { mockEngageApi.optIn("new-token") }
            } else {
                coVerify(exactly = 1) { mockEngageApi.optOut("new-token") }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `fresh registration retries readback without replacing the accepted identity`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockAppoxeeAdapter, mockStorage, answers = false)
        val id = "registered-user"
        val confirmed = DevicePayload(dmcUserId = id, udidHashed = "backend-device-id", alias = "AUTO_app_hash")
        var cachedDevice: DevicePayload? = null
        coEvery { mockStorage.getDevicePayload() } answers { cachedDevice }
        coEvery { mockStorage.saveDevicePayload(any()) } answers {
            cachedDevice = firstArg<DevicePayload?>()
        }
        coEvery { mockStorage.getRegistrationDevice() } returns null
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockMigrationHelper.getRegistrationOptions() } returns null
        coEvery { mockAppoxeeAdapter.register(any()) } coAnswers { callOriginal() }
        coEvery { mockEngageApi.registerDevice(any()) } returns Response.success(
            200, ResponseData(payload = RegisterPayload(id, "AUTO_app_hash"))
        )
        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs
        coEvery { mockAppoxeeAdapter.confirmRegistration(id, false) } returnsMany listOf(null, confirmed)

        Truth.assertThat(sut.validateRegistration()).isNull()
        Truth.assertThat(cachedDevice?.udidHashed).isNull()
        Truth.assertThat(sut.validateRegistration()).isEqualTo(confirmed)

        coVerify(exactly = 1) { mockAppoxeeAdapter.register(mockRegisterDevice) }
        coVerify(exactly = 0) { mockAppoxeeAdapter.getDevice() }
        coVerify(exactly = 0) { mockStorage.saveDevicePayload(null) }
    }

    @Test
    fun `sdk initialization sends cached dmc user id without registering again`() = runTest {
        coEvery { mockStorage.getDevicePayload() } returns mockDevicePayload
        coEvery { mockStorage.getRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs
        coEvery { sut.updateReadyStatus(any(), any()) } just runs
        coEvery { sut.fetchAppConfig() } just runs

        advanceUntilIdle()

        coVerify(exactly = 0) { mockAppoxeeAdapter.register(any()) }
        verify(exactly = 1) {
            mockIntelligenceEventSender.sendDmcUserId(mockDevicePayload.dmcUserId!!)
        }
    }

    @Test
    fun `intelligence event failure does not fail sdk initialization`() = runTest {
        coEvery { mockStorage.getDevicePayload() } returns mockDevicePayload
        coEvery { mockStorage.getRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
        every {
            mockIntelligenceEventSender.sendDmcUserId(any())
        } throws IllegalStateException("failure")

        advanceUntilIdle()

        verify(exactly = 1) {
            observersProvider.notify(true, match { it is MappResult.Success<*> })
        }
        verify(exactly = 1) {
            mockIntelligenceEventSender.sendDmcUserId(mockDevicePayload.dmcUserId!!)
        }
    }

    @Test
    fun `sdk initialization does not send empty dmc user id`() = runTest {
        // Complete the initialization queued by the constructor with the default fixture data,
        // then isolate the explicit empty-ID initialization exercised by this test.
        advanceUntilIdle()
        clearMocks(mockIntelligenceEventSender, answers = false)

        val devicePayload = DevicePayload(
            dmcUserId = "",
            udidHashed = "device-id",
        )
        coEvery { mockStorage.getDevicePayload() } returns devicePayload
        coEvery { mockStorage.getRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice

        sut.initializeSdk()

        verify(exactly = 0) { mockIntelligenceEventSender.sendDmcUserId(any()) }
    }

    @Test
    fun `resume same channel migration when the v7 device has already been cached`() = testScope.runTest {
        coEvery { mockStorage.getDevicePayload() } returns mockDevicePayload
        coEvery { mockStorage.getRegistrationDevice() } coAnswers { null }
        coEvery { mockMigrationHelper.getRegistrationOptions() } coAnswers { mockOptions }
        coEvery { mockMigrationHelper.fetchRegistrationData() } coAnswers { mockOldRegistration }
        coEvery { mockAppoxeeAdapter.getDevice() } coAnswers { mockDevicePayload }
        coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { mockRegisterDevice }
        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

        // execute validation
        sut.validateRegistration()

        // verify that only registration data fetched from server and updated opt state
        coVerifyOrder {
            mockMigrationHelper.getRegistrationOptions()
            mockMigrationHelper.fetchRegistrationData()
            mockAppoxeeAdapter.getDevice()
            sut.updateOptStatus(mockDevicePayload, mockOldRegistration)
            // deleteOldRegistration must be called only after a successful getDevice()
            // (i.e. udidHashed is not null) — verifying the fix is exercised on the happy path
            mockMigrationHelper.deleteOldRegistration()
        }

        // verify that no registration call is triggered
        coVerify(exactly = 0) {
            mockAppoxeeAdapter.register(any())
        }

        // verify deleteOldRegistration is called exactly once (from migration guard, not fallback)
        coVerify(exactly = 1) {
            mockMigrationHelper.deleteOldRegistration()
        }

        // verify tags and custom attributes are seeded into v7 storage before v6 data is deleted
        coVerify(exactly = 1) {
            mockStorage.addTags(listOf("tag1", "tag2"))
        }
        coVerify(exactly = 1) {
            mockStorage.setCustomAttributesCache(mapOf("color" to "blue", "age" to 30))
        }
    }

    @Test
    fun `same channel lookup failure preserves v6 registration for a retry`() =
        testScope.runTest {
            coEvery { mockStorage.getDevicePayload() } coAnswers { null }
            coEvery { mockStorage.getRegistrationDevice() } coAnswers { null }
            coEvery { mockMigrationHelper.getRegistrationOptions() } coAnswers { mockOptions }
            coEvery { mockMigrationHelper.fetchRegistrationData() } coAnswers { mockOldRegistration }
            // getDevice() returns a payload with null udidHashed (simulates network/server failure)
            coEvery { mockAppoxeeAdapter.getDevice() } coAnswers { DevicePayload(udidHashed = null) }
            coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { mockRegisterDevice }
            coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

            assertNull(sut.validateRegistration())
            coVerify(exactly = 0) { mockAppoxeeAdapter.register(any()) }
            coVerify(exactly = 0) { mockMigrationHelper.deleteOldRegistration() }

            // tags and attributes must NOT be written when device confirmation failed
            coVerify(exactly = 0) { mockStorage.addTags(any()) }
            coVerify(exactly = 0) { mockStorage.setCustomAttributesCache(any()) }
        }

    @Test
    fun `migrate from v6 to v7 - empty tags and attributes - storage not written`() =
        testScope.runTest {
            val emptyOldRegistration = OldRegistration(
                alias = "user@mapp.com",
                isRegistered = true,
                pushEnabled = true,
                pushToken = "token.1234",
                timestamp = 1,
                tags = emptySet(),
                customAttributes = emptyMap()
            )
            coEvery { mockStorage.getDevicePayload() } coAnswers { null }
            coEvery { mockStorage.getRegistrationDevice() } coAnswers { null }
            coEvery { mockMigrationHelper.getRegistrationOptions() } coAnswers { mockOptions }
            coEvery { mockMigrationHelper.fetchRegistrationData() } coAnswers { emptyOldRegistration }
            coEvery { mockAppoxeeAdapter.getDevice() } coAnswers { mockDevicePayload }
            coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { mockRegisterDevice }
            coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

            sut.validateRegistration()

            // migration guard ran (device confirmed) but no redundant writes
            coVerify(exactly = 1) { mockMigrationHelper.deleteOldRegistration() }
            coVerify(exactly = 0) { mockStorage.addTags(any()) }
            coVerify(exactly = 0) { mockStorage.setCustomAttributesCache(any()) }
        }

    @Test
    fun `migrate from v6 to v7 with the changed channel`() = testScope.runTest {
        val oldOptions = spyk(
            AppoxeeOptions(
                server = AppoxeeOptions.Server.TEST_55,
                sdkKey = "1234.5678",
                appId = "999999",
                tenantId = "888888"
            )
        )
        val id = checkNotNull(mockDevicePayload.dmcUserId)
        coEvery { mockStorage.getDevicePayload() } returns null
        coEvery { mockAppoxeeAdapter.register(mockRegisterDevice) } returns RegisterPayload(id, mockDevicePayload.alias)
        coEvery { mockAppoxeeAdapter.confirmRegistration(id, true) } returns mockDevicePayload
        coEvery { mockStorage.getRegistrationDevice() } coAnswers { null }
        coEvery { mockMigrationHelper.getRegistrationOptions() } coAnswers { oldOptions }
        coEvery { mockMigrationHelper.fetchRegistrationData() } coAnswers { mockOldRegistration }
        coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { mockRegisterDevice }
        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

        // execute validation
        sut.validateRegistration()

        // Confirm the new registration is saved before deleting v6 registration.
        coVerifyOrder {
            mockMigrationHelper.getRegistrationOptions()
            mockMigrationHelper.fetchRegistrationData()
            mockAppoxeeAdapter.register(mockRegisterDevice)
            sut.updateOptStatus(null, mockOldRegistration, refreshDevice = false)
            mockAppoxeeAdapter.confirmRegistration(id, true)
            mockStorage.saveDevicePayload(mockDevicePayload)
            mockMigrationHelper.deleteOldRegistration()
        }
        coVerify(exactly = 0) { mockAppoxeeAdapter.getDevice() }
    }

    @Test
    fun `validate registration when already on v7 and channel not changed`() = runTest {
        val savedRegistrationDevice = RegisterDevice(
            osName = "Android",
            appVersion = "1.0.0",
            clientVersion = "7.0.0",
            locale = "en",
            timeZone = "n/a",
            hardwareType = "samsung s24",
            density = "380dpi",
            vendorID = "Samsung",
            osNumber = "34",
            resolution = "1920x1080"
        )

        coEvery { mockStorage.getDevicePayload() } coAnswers { mockDevicePayload }
        coEvery { mockStorage.getRegistrationDevice() } coAnswers { mockRegisterDevice }
        coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { savedRegistrationDevice }
        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

        // execute validation
        sut.validateRegistration()

        // verify that no registration, get device or updating OPT state was called
        coVerify(exactly = 0) {
            mockAppoxeeAdapter.register(mockRegisterDevice)
            mockAppoxeeAdapter.getDevice()
            sut.updateOptStatus(mockDevicePayload, mockOldRegistration)
        }
    }

    @Test
    fun `validate registration when already on v7 and channel changed`() = runTest {
        val appoxeeOptions = AppoxeeOptions(AppoxeeOptions.Server.L3, "abcd.efgh", "001122", "0987")

        coEvery { sut.updateOptStatus(any(), any(), any()) } just runs
        coEvery { sut.storage } coAnswers { mockStorage }
        coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { mockRegisterDevice }

        // this is in case when new options with changed value are passed;
        // the cached value will be deleted and method will return null
        coEvery { mockStorage.getDevicePayload() } coAnswers { null }
        // execute validation
        sut.initializeSdk()

        coVerify {
            mockAppoxeeAdapter.register(any())
        }
    }

    @Test
    fun `update device should be called when some device param changed`() =
        runTest {
            val savedRegistrationDevice = RegisterDevice(
                osName = "Android",
                appVersion = "1.0.0",
                clientVersion = "7.0.2", //changed value from 7.0.0
                locale = "en",
                timeZone = "n/a",
                hardwareType = "samsung s24",
                density = "380dpi",
                vendorID = "Samsung",
                osNumber = "34",
                resolution = "1920x1080"
            )

            coEvery { mockStorage.getDevicePayload() } coAnswers { mockDevicePayload }
            coEvery { mockStorage.getRegistrationDevice() } coAnswers { mockRegisterDevice }
            coEvery { mockDeviceProvider.generateRegistrationDevice() } coAnswers { savedRegistrationDevice }
            coEvery { sut.updateOptStatus(any(), any(), any()) } just runs

            // execute validation
            sut.validateRegistration()

            // verify that no registration, get device or updating OPT state was called
            coVerify(exactly = 1) {
                mockAppoxeeAdapter.updateDevice(
                    alias = mockDevicePayload.alias ?: "",
                    params = any()
                )
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `logout with push enabled restores anonymous alias and keeps that identity on repeat`() =
        testScope.runTest {
            advanceUntilIdle()
            clearMocks(mockEngageApi, answers = false)
            val anonymousAlias = "AUTO_app_hash"
            val pushToken = "logout-token"
            var cachedDevice: DevicePayload? = DevicePayload(
                dmcUserId = "initial-anonymous-user",
                alias = anonymousAlias,
                udidHashed = "device-id",
                pushToken = pushToken
            )
            val loggedOutDevice = DevicePayload(
                dmcUserId = "logged-out-user",
                alias = anonymousAlias,
                udidHashed = "device-id",
                pushToken = pushToken
            )
            val metadata = Metadata(error = false, statusCode = 200)
            coEvery { mockStorage.getDevicePayload() } answers { cachedDevice }
            coEvery { mockStorage.saveDevicePayload(any()) } answers {
                cachedDevice = firstArg<DevicePayload?>()
            }
            var logoutState: LogoutState? = null
            coEvery { mockStorage.getLogoutState() } answers { logoutState }
            coEvery { mockStorage.saveLogoutState(any(), any()) } answers {
                logoutState = firstArg<LogoutState?>()
                cachedDevice = secondArg<DevicePayload?>()
            }
            coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
            coEvery { mockAppoxeeAdapter.getDevice() } coAnswers { callOriginal() }
            coEvery { mockEngageApi.setAlias("first-alias") } returns Response.success(
                200, ResponseData(metadata, DefaultResponse("first-user", emptyList()))
            )
            coEvery { mockEngageApi.setAlias("second-alias") } returns Response.success(
                200, ResponseData(metadata, DefaultResponse("second-user", emptyList()))
            )
            coEvery { mockEngageApi.registerDevice(mockRegisterDevice, "second-alias") } returns Response.success(
                200, ResponseData(metadata, RegisterPayload("logged-out-user", anonymousAlias))
            )
            coEvery { mockEngageApi.optIn(pushToken) } returns Response.success(
                200, ResponseData(metadata, DefaultResponse("logged-out-user", emptyList()))
            )
            coEvery { mockEngageApi.getDevice() } returns Response.success(
                200, ResponseData(metadata, loggedOutDevice)
            )
            mockkStatic(FirebaseMessaging::class)
            val messaging = mockk<FirebaseMessaging>()
            every { FirebaseMessaging.getInstance() } returns messaging
            every { messaging.token } returns Tasks.forResult(pushToken)

            Truth.assertThat(sut.setAlias("first-alias", false).asSuspend().getData())
                .isEqualTo("first-user")
            Truth.assertThat(sut.setAlias("second-alias", false).asSuspend().getData())
                .isEqualTo("second-user")

            Truth.assertThat(sut.logout(true).asSuspend().getData()).isTrue()
            Truth.assertThat(cachedDevice?.alias).isEqualTo(anonymousAlias)
            Truth.assertThat(cachedDevice?.dmcUserId).isEqualTo("logged-out-user")
            Truth.assertThat(sut.isPushEnabled().asSuspend().getData()).isTrue()

            val firstLogoutUserId = cachedDevice?.dmcUserId
            Truth.assertThat(sut.logout(true).asSuspend().getData()).isTrue()
            Truth.assertThat(cachedDevice?.alias).isEqualTo(anonymousAlias)
            Truth.assertThat(cachedDevice?.dmcUserId).isEqualTo(firstLogoutUserId)
            Truth.assertThat(sut.isPushEnabled().asSuspend().getData()).isTrue()

            coVerify(exactly = 1) { mockEngageApi.registerDevice(mockRegisterDevice, "second-alias") }
            coVerify(exactly = 2) { mockEngageApi.optIn(pushToken) }
            coVerify(exactly = 0) { mockEngageApi.optOut(any()) }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `logout returns false when backend rejects registration reset`() = testScope.runTest {
        advanceUntilIdle()
        mockLogoutFirebaseToken()
        clearMocks(mockEngageApi, answers = false)
        coEvery { mockEngageApi.registerDevice(any(), mockDevicePayload.alias) } returns
            Response.error(IllegalStateException("Reset rejected"))

        val result = sut.logout(false).asSuspend()

        Truth.assertThat(result.getData()).isFalse()
        coVerify(exactly = 0) { mockEngageApi.optOut(any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `logout returns false when backend reports an application error`() = testScope.runTest {
        advanceUntilIdle()
        mockLogoutFirebaseToken()
        coEvery { mockEngageApi.registerDevice(any(), mockDevicePayload.alias) } returns Response.success(
            200, ResponseData(
                metadata = Metadata(error = true, statusCode = 400),
                payload = RegisterPayload("anonymous-user", "AUTO_app_hash")
            )
        )

        Truth.assertThat(sut.logout(false).asSuspend().getData()).isFalse()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `logout with push disabled requires both accepted opt out and disabled device readback`() = testScope.runTest {
        advanceUntilIdle()
        val token = mockLogoutFirebaseToken()
        val alias = "AUTO_app_hash"
        val anonymousId = "anonymous-user"
        val metadata = Metadata(error = false, statusCode = 200)
        coEvery { mockEngageApi.registerDevice(any(), mockDevicePayload.alias) } returns Response.success(
            200, ResponseData(metadata, RegisterPayload(anonymousId, alias))
        )
        coEvery { mockEngageApi.optOut(token) } returns Response.error(IllegalStateException("Opt-out rejected"))

        Truth.assertThat(sut.logout(false).asSuspend().getData()).isFalse()

        coEvery { mockEngageApi.optOut(token) } returns Response.success(
            200, ResponseData(metadata, DefaultResponse(anonymousId, emptyList()))
        )
        coEvery { mockEngageApi.getDevice() } returnsMany listOf(
            Response.success(200, ResponseData(metadata, DevicePayload(dmcUserId = anonymousId, alias = alias, pushToken = token))),
            Response.success(200, ResponseData(metadata, DevicePayload(dmcUserId = anonymousId, alias = alias, pushTokenBk = token)))
        )
        Truth.assertThat(sut.logout(false).asSuspend().getData()).isFalse()
        Truth.assertThat(sut.logout(false).asSuspend().getData()).isTrue()
    }

    private fun mockLogoutFirebaseToken(): String {
        val token = "logout-token"
        val firebaseMessaging = mockk<FirebaseMessaging>()
        mockkStatic(FirebaseMessaging::class)
        every { FirebaseMessaging.getInstance() } returns firebaseMessaging
        every { firebaseMessaging.token } returns Tasks.forResult(token)
        return token
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `recovered logout completes initialization and same options can reuse it`() = testScope.runTest {
        advanceUntilIdle()
        sut.mIsReady.set(false)
        val attempt = sut.initialization
        attempt.complete(ready = false)
        val pending = LogoutState("identified", "old-user", requiresRegistration = true, pushEnabled = true, logoutComplete = false)
        val anonymous = DevicePayload(alias = "AUTO_app_hash", dmcUserId = "anonymous-user")
        var cachedDevice: DevicePayload? = null
        coEvery { mockStorage.getLogoutState() } returns pending
        coEvery { mockStorage.getDevicePayload() } answers { cachedDevice }
        coEvery { mockAppoxeeAdapter.logout(any(), true, any()) } coAnswers {
            cachedDevice = anonymous
            true
        }

        Truth.assertThat(sut.logout(true).asSuspend().getData()).isTrue()
        Truth.assertThat(sut.isReady()).isTrue()
        Truth.assertThat(attempt.status).isEqualTo(SdkInitialization.Status.READY)
        sut.reengage(mockOptions)
        Truth.assertThat(sut.initialization).isSameInstanceAs(attempt)
        Truth.assertThat(sut.isReady()).isTrue()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `startup keeps a pending logout after failed recovery`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockStorage, mockAppoxeeAdapter, answers = false)
        val pending = LogoutState("identified", "old-user", requiresRegistration = true, pushEnabled = true, logoutComplete = false)
        val anonymous = DevicePayload(alias = "AUTO_app_hash", dmcUserId = "new-user", udidHashed = "device-id")
        var device: DevicePayload? = null
        coEvery { mockStorage.getLogoutState() } returns pending
        coEvery { mockStorage.getDevicePayload() } answers { device }
        coEvery { mockDeviceProvider.generateRegistrationDevice() } returns mockRegisterDevice
        coEvery { mockAppoxeeAdapter.logout(mockRegisterDevice, true, any()) } returns false

        Truth.assertThat(sut.validateRegistration()).isNull()
        device = anonymous
        Truth.assertThat(sut.validateRegistration()).isNull()

        coEvery { mockAppoxeeAdapter.logout(mockRegisterDevice, true, any()) } returns true
        Truth.assertThat(sut.validateRegistration()).isEqualTo(anonymous)
        coVerify(exactly = 0) { mockStorage.saveLogoutState(null, null) }
        coVerify(exactly = 0) { mockAppoxeeAdapter.register(any()) }
    }

    @Test
    fun `enable push uses provided non-empty client firebase token`() = runTest {
        coEvery { mockAppoxeeAdapter.optIn(any()) } returns true

        val result = sut.enablePush(true, "client-firebase-token").asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isTrue()
        coVerify(exactly = 1) { mockAppoxeeAdapter.optIn("client-firebase-token") }
    }

    @Test
    fun `enable push fetches firebase token when client firebase token is null`() = runTest {
        val firebaseMessaging = mockk<FirebaseMessaging>()
        mockkStatic(FirebaseMessaging::class)
        every { FirebaseMessaging.getInstance() } returns firebaseMessaging
        every { firebaseMessaging.token } returns Tasks.forResult("firebase-fallback-token")
        coEvery { mockAppoxeeAdapter.optIn(any()) } returns true

        val result = sut.enablePush(true, null).asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isTrue()
        verify(exactly = 1) { FirebaseMessaging.getInstance() }
        coVerify(exactly = 1) { mockAppoxeeAdapter.optIn("firebase-fallback-token") }
    }

    @Test
    fun `enable push fetches firebase token when client firebase token is empty`() = runTest {
        val firebaseMessaging = mockk<FirebaseMessaging>()
        mockkStatic(FirebaseMessaging::class)
        every { FirebaseMessaging.getInstance() } returns firebaseMessaging
        every { firebaseMessaging.token } returns Tasks.forResult("firebase-fallback-token")
        coEvery { mockAppoxeeAdapter.optIn(any()) } returns true

        val result = sut.enablePush(true, "").asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isTrue()
        verify(exactly = 1) { FirebaseMessaging.getInstance() }
        coVerify(exactly = 1) { mockAppoxeeAdapter.optIn("firebase-fallback-token") }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `remove custom attributes propagates backend error without changing cache`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockStorage, mockEngageApi, answers = false)
        val cached = mapOf<String, Any?>("color" to "blue", "age" to 30)
        val error = IllegalStateException("Backend update failed")
        coEvery { mockStorage.getCustomAttributesCache() } returns CustomAttributesCache(cached)
        coEvery { mockEngageApi.addCustomAttributes(any()) } returns Response.error(error)

        val result = sut.removeCustomAttributes(setOf("color")).asSuspend()

        Truth.assertThat(result.isSuccess()).isFalse()
        val returnedError = checkNotNull(result.getError())
        Truth.assertThat(returnedError).isInstanceOf(IllegalStateException::class.java)
        Truth.assertThat(returnedError.message).isEqualTo(error.message)
        // Deferred.await() may recover a copy whose cause chain retains the original error.
        Truth.assertThat(generateSequence(returnedError) { it.cause }.last()).isSameInstanceAs(error)
        coVerify(exactly = 1) { mockEngageApi.addCustomAttributes(mapOf("color" to "")) }
        coVerify(exactly = 0) { mockStorage.setCustomAttributesCache(any()) }
        coVerify(exactly = 0) { mockStorage.removeCustomAttributes(any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `remove custom attributes reports failed status without error cause`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockStorage, mockEngageApi, answers = false)
        coEvery { mockStorage.getCustomAttributesCache() } returns
            CustomAttributesCache(mapOf("color" to "blue"))
        coEvery { mockEngageApi.addCustomAttributes(any()) } returns
            Response.Success<ResponseData<DefaultResponse>>(statusCode = 500, data = null)

        val result = sut.removeCustomAttributes(setOf("color")).asSuspend()

        Truth.assertThat(result.isSuccess()).isFalse()
        Truth.assertThat(result.getError()?.message).isEqualTo("Unknown error")
        coVerify(exactly = 1) { mockEngageApi.addCustomAttributes(mapOf("color" to "")) }
        coVerify(exactly = 0) { mockStorage.setCustomAttributesCache(any()) }
        coVerify(exactly = 0) { mockStorage.removeCustomAttributes(any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `remove custom attributes sends keys absent from local cache`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockStorage, mockEngageApi, answers = false)
        coEvery { mockStorage.getCustomAttributesCache() } returns CustomAttributesCache(emptyMap())
        coEvery { mockEngageApi.addCustomAttributes(any()) } returns Response.success(
            200, ResponseData(payload = DefaultResponse("user1234", emptyList()))
        )

        val result = sut.removeCustomAttributes(setOf("color", "age")).asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isTrue()
        coVerify(exactly = 1) {
            mockEngageApi.addCustomAttributes(mapOf("color" to "", "age" to ""))
        }
        coVerify(exactly = 1) { mockStorage.removeCustomAttributes(setOf("color", "age")) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `remove custom attributes clears only requested cached keys after backend success`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockStorage, mockEngageApi, answers = false)
        coEvery { mockStorage.getCustomAttributesCache() } returns
            CustomAttributesCache(mapOf("color" to "blue", "age" to 30))
        coEvery { mockEngageApi.addCustomAttributes(any()) } returns Response.success(
            200, ResponseData(payload = DefaultResponse("user1234", emptyList()))
        )

        val result = sut.removeCustomAttributes(setOf("color")).asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isTrue()
        coVerify(exactly = 1) { mockEngageApi.addCustomAttributes(mapOf("color" to "")) }
        coVerify(exactly = 1) {
            mockStorage.setCustomAttributesCache(mapOf("color" to "", "age" to 30))
        }
        coVerify(exactly = 1) { mockStorage.removeCustomAttributes(any()) }
        coVerifyOrder {
            mockEngageApi.addCustomAttributes(mapOf("color" to ""))
            mockStorage.setCustomAttributesCache(mapOf("color" to "", "age" to 30))
            mockStorage.removeCustomAttributes(setOf("color"))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `remove custom attributes with empty set succeeds without backend or cache changes`() = testScope.runTest {
        advanceUntilIdle()
        clearMocks(mockStorage, mockEngageApi, answers = false)

        val result = sut.removeCustomAttributes(emptySet()).asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isTrue()
        coVerify(exactly = 0) { mockEngageApi.addCustomAttributes(any()) }
        coVerify(exactly = 0) { mockStorage.setCustomAttributesCache(any()) }
        coVerify(exactly = 0) { mockStorage.removeCustomAttributes(any()) }
    }

    @Test
    fun `set alias with empty string throws exception`() = runTest {
        every { sut.appoxeeAdapter } answers { mockAppoxeeAdapter }

        val result = sut.setAlias("").asSuspend()

        Truth.assertThat(result.getError()).isInstanceOf(Exception::class.java)
    }

    @Test
    fun `set alias with valid string returns success`() = runTest {
        coEvery { mockStorage.getDevicePayload() } coAnswers { mockDevicePayload }
        coEvery { mockAppoxeeAdapter.refreshDevicePayload() } coAnswers { mockDevicePayload }

        val mockResponse = Response.success(200, ResponseData<DefaultResponse>(mockk(), mockk()))
        coEvery { mockEngageApi.setAlias("user@mapp.com") } coAnswers { mockResponse }

        val result = sut.setAlias("user@mapp.com").asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
    }

    @Test
    fun `get alias returns success`() = runTest {
        val mockResponse = Response.success(200, ResponseData(mockk(), payload = mockDevicePayload))
        coEvery { mockEngageApi.getAlias() } coAnswers { mockResponse }

        val result = sut.getAlias().asSuspend()

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()).isEqualTo(mockDevicePayload.alias)

    }

    @Test
    fun `get alias returns error when API throws exception`() = runTest {
        coEvery { mockAppoxeeAdapter.getAlias() } coAnswers { throw Exception("Error") }

        val result = kotlin.runCatching { sut.getAlias().asSuspend() }.getOrNull()

        Truth.assertThat(result?.getData()).isNull()
        Truth.assertThat(result?.isSuccess()).isFalse()
        //Truth.assertThat(result.getError()).isInstanceOf(Exception::class.java)
    }

    @Test
    fun `fetch inbox messages returns success`() = runTest {
        val mockResponse = Response.success(
            200, InboxMessagesResponse("1", listOf(mockk(relaxed = true), mockk(relaxed = true)))
        )
        coEvery { mockEngageApi.fetchInboxMessages(any()) } coAnswers { mockResponse }

        val result = sut.fetchInboxMessages().asSuspend()

        coVerify { mockEngageApi.fetchInboxMessages("app_inbox") }

        Truth.assertThat(result.isSuccess()).isTrue()
        Truth.assertThat(result.getData()?.messages).hasSize(2)
        Truth.assertThat(result.getData()?.eventId).isEqualTo("1")
    }

    @Test
    fun `fetch inbox messages returns error when engageApi throws exception`() = runTest {
        coEvery { mockEngageApi.fetchInboxMessages(any()) } coAnswers { throw Exception("Error") }

        val result = kotlin.runCatching { sut.fetchInboxMessages().asSuspend() }.getOrNull()

        coVerify { mockEngageApi.fetchInboxMessages("app_inbox") }

        Truth.assertThat(result?.isSuccess()).isFalse()
        Truth.assertThat(result?.getError()).isNotNull()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `subscribe should add observer to the list`() = runTest {
        // Mock dependencies
        val observer = mockk<AppoxeeObserver>(relaxed = true)

        every { sut.internalScope } returns this
        every { sut.isReady() } answers { true }
        every { observersProvider.addObserver(any()) } just runs
        coEvery { mockStorage.getDevicePayload() } coAnswers { mockDevicePayload }
        // Call the method
        sut.subscribe(observer)
        advanceUntilIdle() // wait for coroutine to complete
        // Verify observer was added
        verify {
            observersProvider.addObserver(observer)
        }
        coVerify {
            observersProvider.notifyIfUnnotified(observer, true, any())
        }
    }

    @Test
    fun `unsubscribe should remove observer from the list`() = runTest {
        // Mock dependencies
        val observer = mockk<AppoxeeObserver>(relaxed = true)

        // Call the method
        sut.unsubscribe(observer)
        // Verify observer was removed
        verify(exactly = 1) {
            observersProvider.removeObserver(observer)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `update ready status successfully and notify observers`() = runTest {
        val mockResult = MappResult.Success(data = mockDevicePayload)
        val mockPushContainer = mockk<PushContainer>(relaxed = true)

        every { observersProvider.notify(any(), any()) } just runs
        every { sut.pushContainer } returns mockPushContainer
        every { sut.application } returns mockApplication

        sut.updateReadyStatus(true, mockResult)
        advanceUntilIdle() // wait for any coroutines to complete

        verify(exactly = 1) {
            observersProvider.notify(true, mockResult)
        }
        Truth.assertThat(sut.isReady()).isTrue()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `when isReady is true it delegates to pushManager`() = testScope.runTest {
        // arrange
        val application = mockk<Application>(relaxed = true)
        val pushManager = mockk<PushManager>(relaxed = true)
        val pushContainer = mockk<PushContainer> {
            every { this@mockk.pushManager } returns pushManager
        }

        every { sut.pushContainer } returns pushContainer
        every { sut.application } returns application
        every { sut.isReady() } returns true

        val remoteMessage = mockkClass(RemoteMessage::class, relaxed = true, relaxUnitFun = true)

        // act
        sut.handlePushMessage(remoteMessage)
        advanceUntilIdle() // let launched coroutine finish

        // assert – pushManager called once with context + message
        coVerify(exactly = 1) {
            pushManager.handlePushMessage(
                application.applicationContext,
                remoteMessage
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `when isReady is false it adds message to queue and does not call pushManager`() = runTest {
        // arrange
        val application = mockk<Application>(relaxed = true)
        val pushManager = mockk<PushManager>(relaxed = true)
        val pushContainer = mockk<PushContainer> {
            every { this@mockk.pushManager } returns pushManager
        }

        val mockkQueue = spyk<ConcurrentLinkedQueue<RemoteMessage>>(recordPrivateCalls = true)
        every { sut.pushQueue } returns mockkQueue
        every { sut.pushContainer } returns pushContainer
        every { sut.application } returns application
        every { sut.isReady() } returns false
        every { mockkQueue.add(any()) } answers { true }

        val remoteMessage = mockkClass(RemoteMessage::class, relaxed = true, relaxUnitFun = true)

        // act
        sut.handlePushMessage(remoteMessage)
        advanceUntilIdle()

        // assert – pushManager must NOT be called
        coVerify(exactly = 0) {
            pushManager.handlePushMessage(any(), any())
        }

        verify {
            mockkQueue.add(any())
        }
    }

    @Test
    fun `ifPushMessageFromMapp returns true for messages having 'p' parameter`() =
        runTest {
            // Mock dependencies
            val mockRemoteMessage = mockk<RemoteMessage>(relaxed = true) {
                every { this@mockk.data["p"] } returns "1234"
            }

            val mockIsPushReady = mockk<AtomicBoolean>(relaxed = true) {
                every { get() } returns true
            }


            val mockPushManager = mockk<PushManagerImpl>(relaxed = true) {
                every { this@mockk.isPushMessageFromMapp(any()) } answers { callOriginal() }
            }
            val pushContainer = mockk<PushContainer>(relaxed = true) {
                every { this@mockk.pushManager } returns mockPushManager
            }

            coEvery { sut.getProperty("mIsReady") } returns mockIsPushReady

            every { sut.pushContainer } returns pushContainer

            // Call the method
            val result = sut.isPushMessageFromMapp(remoteMessage = mockRemoteMessage)
            // Verify observer was added
            coVerify(exactly = 1) {
                mockPushManager.isPushMessageFromMapp(mockRemoteMessage)
            }

            Truth.assertThat(result).isTrue()
        }

    @Test
    fun `ifPushMessageFromMapp returns false for messages not having 'p' parameter`() =
        runTest {
            // Mock dependencies
            val mockRemoteMessage = mockk<RemoteMessage>(relaxed = true) {
                every { this@mockk.data["p"] } returns null
            }

            val mockIsPushReady = mockk<AtomicBoolean>(relaxed = true) {
                every { get() } returns true
            }


            val mockPushManager = mockk<PushManagerImpl>(relaxed = true) {
                every { this@mockk.isPushMessageFromMapp(any()) } answers { callOriginal() }
            }
            val pushContainer = mockk<PushContainer>(relaxed = true) {
                every { this@mockk.pushManager } returns mockPushManager
            }

            coEvery { sut.getProperty("mIsReady") } returns mockIsPushReady

            every { sut.pushContainer } returns pushContainer

            // Call the method
            val result = sut.isPushMessageFromMapp(remoteMessage = mockRemoteMessage)
            // Verify observer was added
            coVerify(exactly = 1) {
                mockPushManager.isPushMessageFromMapp(mockRemoteMessage)
            }

            Truth.assertThat(result).isFalse()
        }

    @Test
    fun `startup device refresh skips a fresh cache`() = runTest {
        advanceUntilIdle()
        clearMocks(mockAppoxeeAdapter, answers = false)
        coEvery { mockStorage.getDeviceFetchTimestamp() } returns System.currentTimeMillis()

        val device = sut.fetchDeviceIfExpired(mockDevicePayload)

        Truth.assertThat(device).isSameInstanceAs(mockDevicePayload)
        coVerify(exactly = 0) { mockAppoxeeAdapter.getDevice() }
    }

    @Test
    fun `startup device refresh fetches after one hour`() = runTest {
        advanceUntilIdle()
        clearMocks(mockAppoxeeAdapter, answers = false)
        coEvery { mockStorage.getDeviceFetchTimestamp() } returns
            (System.currentTimeMillis() - 60 * 60 * 1_000L)
        val refreshed = DevicePayload(dmcUserId = "refreshed", udidHashed = "device")
        coEvery { mockAppoxeeAdapter.getDevice() } returns refreshed

        val device = sut.fetchDeviceIfExpired(mockDevicePayload)

        Truth.assertThat(device).isSameInstanceAs(refreshed)
        coVerify(exactly = 1) { mockAppoxeeAdapter.getDevice() }
    }

    @Test
    fun `startup device refresh without timestamp retains cache on failure`() = runTest {
        advanceUntilIdle()
        clearMocks(mockAppoxeeAdapter, answers = false)
        coEvery { mockStorage.getDeviceFetchTimestamp() } returns 0L
        coEvery { mockAppoxeeAdapter.getDevice() } returns null

        val device = sut.fetchDeviceIfExpired(mockDevicePayload)

        Truth.assertThat(device).isSameInstanceAs(mockDevicePayload)
        coVerify(exactly = 1) { mockAppoxeeAdapter.getDevice() }
    }

    @Test
    fun `fetchConfig runs and get configuration successfully`() = runTest {
        val mockConfiguration = mockk<AppConfigPayload>(relaxed = true)

        val mockResponse = Response.success(200, ResponseData(null, mockConfiguration))

        coEvery { mockEngageApi.getAppConfig() } coAnswers { mockResponse }

        sut.fetchAppConfig()

        coVerifyOrder {
            mockEngageApi.getAppConfig()
            mockStorage.saveAppConfig(mockConfiguration)
            mockStorage.updateCacheTimestamp()
            Logger.d(any(), any())
        }
    }

    @Test
    fun `fetchConfig runs and get error when engageApi throws exception`() = runTest {
        val mockResponse = Response.error<ResponseData<AppConfigPayload>>(Throwable("Error"))

        coEvery { mockEngageApi.getAppConfig() } coAnswers { mockResponse }

        kotlin.runCatching { sut.fetchAppConfig() }

        coVerifyOrder {
            mockEngageApi.getAppConfig()
            Logger.e(any(), "java.lang.Throwable: Error", null)
        }

        coVerify(ordering = Ordering.UNORDERED, exactly = 0) {
            mockStorage.saveAppConfig(any())
            mockStorage.updateCacheTimestamp()
        }
    }

    private abstract class ValidPushBroadcast : LocalPushBroadcast()
    private abstract class OtherPushBroadcast : LocalPushBroadcast()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `setPushBroadcast class which is subtype of LocalPushBroadcast is successful`() = runTest {
        coEvery { mockStorage.setBroadcastClass(any()) } just runs
        every { sut.internalScope } returns this
        val result = kotlin.runCatching { sut.setPushBroadcast(ValidPushBroadcast::class.java) }
            .exceptionOrNull()

        advanceUntilIdle()

        Truth.assertThat(result).isNotInstanceOf(Exception::class.java)
        Truth.assertThat(registeredPushBroadcast).isEqualTo(ValidPushBroadcast::class.java)
        coVerify { mockStorage.setBroadcastClass(ValidPushBroadcast::class.java) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `receiver is available immediately while its storage write is suspended`() = testScope.runTest {
        advanceUntilIdle()
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        coEvery { mockStorage.setBroadcastClass(any()) } coAnswers {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }

        sut.setPushBroadcast(ValidPushBroadcast::class.java)

        // No coroutine has run since the call: registration must already be effective.
        Truth.assertThat(registeredPushBroadcast).isEqualTo(ValidPushBroadcast::class.java)
        coVerify(exactly = 0) { mockStorage.setBroadcastClass(any()) }
        runCurrent()
        Truth.assertThat(writeStarted.isCompleted).isTrue()
        Truth.assertThat(releaseWrite.isCompleted).isFalse()
        Truth.assertThat(registeredPushBroadcast).isEqualTo(ValidPushBroadcast::class.java)

        releaseWrite.complete(Unit)
        advanceUntilIdle()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `newer receiver remains effective and is persisted after an older suspended write`() = testScope.runTest {
        advanceUntilIdle()
        val releaseFirstWrite = CompletableDeferred<Unit>()
        var persistedClass: Class<*>? = null
        coEvery { mockStorage.setBroadcastClass(any()) } coAnswers {
            val clazz = firstArg<Class<*>>()
            if (clazz == ValidPushBroadcast::class.java) releaseFirstWrite.await()
            persistedClass = clazz
        }

        sut.setPushBroadcast(ValidPushBroadcast::class.java)
        runCurrent()
        sut.setPushBroadcast(OtherPushBroadcast::class.java)
        runCurrent()

        Truth.assertThat(registeredPushBroadcast).isEqualTo(OtherPushBroadcast::class.java)
        Truth.assertThat(persistedClass).isNull()
        coVerify(exactly = 0) { mockStorage.setBroadcastClass(OtherPushBroadcast::class.java) }

        releaseFirstWrite.complete(Unit)
        advanceUntilIdle()

        Truth.assertThat(persistedClass).isEqualTo(OtherPushBroadcast::class.java)
        coVerifyOrder {
            mockStorage.setBroadcastClass(ValidPushBroadcast::class.java)
            mockStorage.setBroadcastClass(OtherPushBroadcast::class.java)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `queued registration jobs persist the latest receiver rather than their captured class`() = testScope.runTest {
        advanceUntilIdle()

        sut.setPushBroadcast(ValidPushBroadcast::class.java)
        sut.setPushBroadcast(OtherPushBroadcast::class.java)
        advanceUntilIdle()

        coVerify(exactly = 0) { mockStorage.setBroadcastClass(ValidPushBroadcast::class.java) }
        coVerify(atLeast = 1) { mockStorage.setBroadcastClass(OtherPushBroadcast::class.java) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `initialization preserves an already persisted active receiver when clearing registration`() = testScope.runTest {
        advanceUntilIdle()
        var persistedClass: Class<*>? = null
        coEvery { mockStorage.setBroadcastClass(any()) } coAnswers { persistedClass = firstArg() }
        sut.setPushBroadcast(ValidPushBroadcast::class.java)
        advanceUntilIdle()
        Truth.assertThat(persistedClass).isEqualTo(ValidPushBroadcast::class.java)

        coEvery { mockStorage.getInitOptions() } returns null
        coEvery { mockStorage.clearRegistration() } coAnswers { persistedClass = null }
        coEvery { sut.validateRegistration() } returns null
        coEvery { sut.fetchAppConfig() } just runs

        sut.initializeSdk()

        Truth.assertThat(persistedClass).isEqualTo(ValidPushBroadcast::class.java)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `initialization restores a receiver registered while registration storage is being cleared`() = testScope.runTest {
        advanceUntilIdle()
        val clearStarted = CompletableDeferred<Unit>()
        val releaseClear = CompletableDeferred<Unit>()
        var persistedClass: Class<*>? = null
        coEvery { mockStorage.getInitOptions() } returns null
        coEvery { mockStorage.clearRegistration() } coAnswers {
            persistedClass = null
            clearStarted.complete(Unit)
            releaseClear.await()
        }
        coEvery { mockStorage.setBroadcastClass(any()) } coAnswers {
            persistedClass = firstArg()
        }
        coEvery { sut.validateRegistration() } returns null
        coEvery { sut.fetchAppConfig() } just runs

        val initialization = launch { sut.initializeSdk() }
        runCurrent()
        Truth.assertThat(clearStarted.isCompleted).isTrue()

        sut.setPushBroadcast(ValidPushBroadcast::class.java)
        runCurrent()
        Truth.assertThat(registeredPushBroadcast).isEqualTo(ValidPushBroadcast::class.java)
        Truth.assertThat(persistedClass).isNull()

        releaseClear.complete(Unit)
        advanceUntilIdle()
        initialization.join()

        Truth.assertThat(persistedClass).isEqualTo(ValidPushBroadcast::class.java)
        coVerifyOrder {
            mockStorage.clearRegistration()
            mockStorage.setBroadcastClass(ValidPushBroadcast::class.java)
            mockStorage.saveInitOptions(mockOptions)
        }
    }
}
