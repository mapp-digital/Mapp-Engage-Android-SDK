package com.appoxee.shared

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.appoxee.Appoxee
import com.appoxee.internal.AppoxeeAdapter
import com.appoxee.internal.AppoxeeImpl
import com.appoxee.internal.TestDispatchersProvider
import com.appoxee.internal.container.AppoxeeContainer
import com.appoxee.internal.container.LifecycleCallbacksRegistration
import com.appoxee.internal.migration.MigrationHelperImpl
import com.appoxee.internal.model.response.AppConfigPayload
import com.appoxee.internal.model.response.DevicePayload
import com.appoxee.internal.model.response.ResponseData
import com.appoxee.internal.network.EngageApi
import com.appoxee.internal.network.response.Response
import com.appoxee.internal.provider.DeviceProvider
import com.appoxee.internal.storage.InMemoryStorageImpl
import com.appoxee.internal.storage.Storage
import com.appoxee.internal.ui.push.base.PendingPushWorker
import com.appoxee.internal.ui.push.base.PushDelivery
import com.appoxee.internal.ui.push.base.PushTarget
import com.google.android.gms.tasks.Tasks
import com.google.common.truth.Truth.assertThat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.RemoteMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class MappMessagingServiceIntegrationTest {
    @Test
    fun firstPushAfterUpgradeWaitsForLegacyRegistrationMigration() = runTest {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = TestDispatchersProvider(dispatcher, dispatcher, dispatcher)
        val fixtureDir = application.cacheDir.resolve("sdk-2223-${UUID.randomUUID()}")
        check(fixtureDir.mkdir())
        val legacyPrefs = application.getSharedPreferences(fixtureDir.name, Context.MODE_PRIVATE)
        val legacyContext = mockk<Context> {
            every { filesDir } returns fixtureDir
            every { getSharedPreferences("appoxee", Context.MODE_PRIVATE) } returns legacyPrefs
        }
        val migration = MigrationHelperImpl(legacyContext)
        val legacyFile = fixtureDir.resolve(migration.getFileName())
        val device = DevicePayload(
            udidHashed = "existing-device",
            dmcUserId = "existing-contact",
            alias = "existing-alias",
            pushToken = "existing-token"
        )
        val migrationStarted = CompletableDeferred<Unit>()
        val confirmedDevice = CompletableDeferred<DevicePayload>()
        val deviceAtPushProcessing = CompletableDeferred<DevicePayload?>()
        val stored = InMemoryStorageImpl()
        val storage = object : Storage by stored {
            override suspend fun getAppConfig(): AppConfigPayload? {
                // The real push manager loads categories from storage before parsing the payload.
                deviceAtPushProcessing.complete(stored.getDevicePayload())
                return stored.getAppConfig()
            }
        }
        val api = mockk<EngageApi>()
        coEvery { api.getDevice() } coAnswers {
            migrationStarted.complete(Unit)
            Response.success(200, ResponseData(payload = confirmedDevice.await()))
        }
        coEvery { api.getAppConfig() } returns Response.success(200, null)
        val container = mockk<AppoxeeContainer>(relaxed = true) {
            every { this@mockk.storage } returns storage
            every { migrationHelper } returns migration
            every { appoxeeAdapter } returns AppoxeeAdapter(api, storage)
            every { deviceProvider } returns mockk<DeviceProvider>(relaxed = true)
            every { initializationMutex } returns Mutex()
            every { pushBroadcastMutex } returns Mutex()
            every { localPushBroadcast } returns null
            every { lifecycleCallbacksRegistration } returns LifecycleCallbacksRegistration()
        }
        val createdSdk = CompletableDeferred<AppoxeeImpl>()
        var sdk: AppoxeeImpl? = null
        Appoxee.resetForTests()
        mockkStatic(FirebaseMessaging::class)
        try {
            val messaging = mockk<FirebaseMessaging>()
            every { FirebaseMessaging.getInstance() } returns messaging
            every { messaging.token } returns Tasks.forResult("existing-token")
            assertThat(legacyPrefs.edit()
                .putString("sdk_key", "legacy-test-key")
                .putString("cep_app_id", "33333")
                .putString("cep_tenant_id", "44444")
                .putString("server", AppoxeeOptions.Server.STAGING.value)
                .putInt("notification_mode", 1) // v6 SILENT_ONLY
                .commit()).isTrue()
            legacyFile.writeText(
                "com.appoxee.internal.model.Device\n" +
                    """{"alias":"existing-alias","pushEnabled":true,"pushToken":"existing-token","tags":["legacy-tag"]}"""
            )
            assertThat(storage.getInitOptions()).isNull()
            Appoxee.instanceFactory = { app, options, _ ->
                assertThat(options).isNull()
                AppoxeeImpl(app, options, dispatchers, appoxeeContainer = container).also {
                    sdk = it
                    createdSdk.complete(it)
                }
            }

            val bound = CountDownLatch(1)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    bound.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) = Unit
            }
            val intent = Intent(application, MappMessagingService::class.java)
                .setAction("com.google.firebase.MESSAGING_EVENT")
            check(application.bindService(intent, connection, Context.BIND_AUTO_CREATE))
            try {
                check(bound.await(10, TimeUnit.SECONDS)) { "SDK messaging service did not bind" }
                val message = RemoteMessage(Bundle().apply {
                    putString("p", "2223")
                    putString("google.delivered_priority", "high")
                })
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                instrumentation.runOnMainSync {
                    val unrelated = RemoteMessage.Builder("sdk-2223-test").addData("other", "push").build()
                    checkNotNull(MappMessagingService.instance).onMessageReceived(unrelated)
                }
                instrumentation.waitForIdleSync()
                assertThat(sdk).isNull()

                instrumentation.runOnMainSync {
                    checkNotNull(MappMessagingService.instance).onMessageReceived(message)
                }
                val initializedSdk = withContext(Dispatchers.Default) {
                    withTimeout(10_000) { createdSdk.await() }
                }
                instrumentation.waitForIdleSync()
                runCurrent()
                assertThat(migrationStarted.isCompleted).isTrue()
                assertThat(initializedSdk.isReady()).isFalse()
                assertThat(initializedSdk.pushQueue).containsExactly(message)
                assertThat(deviceAtPushProcessing.isCompleted).isFalse()
                assertThat(legacyFile.exists()).isTrue()

                confirmedDevice.complete(device)
                runCurrent()
                val migratedDevice = withContext(Dispatchers.Default) {
                    withTimeout(10_000) { deviceAtPushProcessing.await() }
                }
                assertThat(initializedSdk.isReady()).isTrue()
                assertThat(initializedSdk.pushQueue).isEmpty()
                assertThat(migratedDevice).isEqualTo(device)
                assertThat(storage.getTags()).containsExactly("legacy-tag")
                assertThat(storage.getInitOptions()?.notificationMode).isEqualTo(NotificationMode.SILENT_ONLY)
                assertThat(legacyFile.exists()).isFalse()
                coVerify(exactly = 0) { api.registerDevice(any()) }
            } finally {
                application.unbindService(connection)
            }
        } finally {
            sdk?.internalScope?.cancel()
            runCurrent()
            Appoxee.resetForTests()
            unmockkStatic(FirebaseMessaging::class)
            legacyPrefs.edit().clear().commit()
            fixtureDir.deleteRecursively()
        }
    }

    @Test
    fun normalPriorityPushIsRetriedUntilMigrationIsReady() = runTest {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val message = RemoteMessage(Bundle().apply {
            putString("p", "2223")
            putString("user_id", "12345")
            putString("google.message_id", "sdk-2223-normal")
            putString("google.delivered_priority", "normal")
        })
        val target = PushTarget("channel", "contact", null)
        val params = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns PendingPushWorker.inputFor(message, target)
        }
        mockkObject(Appoxee.Companion)
        try {
            var attempts = 0
            coEvery { Appoxee.processPendingPush(application, any(), target, any()) } coAnswers {
                val queued = secondArg<RemoteMessage>()
                assertThat(queued.data).isEqualTo(message.data)
                assertThat(queued.messageId).isEqualTo(message.messageId)
                assertThat(queued.priority).isEqualTo(RemoteMessage.PRIORITY_NORMAL)
                when (++attempts) {
                    1 -> PushDelivery.RETRY
                    2 -> PushDelivery.HANDLED
                    else -> PushDelivery.FAILED
                }
            }
            assertThat(PendingPushWorker(application, params).doWork()).isEqualTo(Result.retry())
            assertThat(PendingPushWorker(application, params).doWork()).isEqualTo(Result.success())
            assertThat(PendingPushWorker(application, params).doWork()).isEqualTo(Result.failure())
        } finally {
            unmockkObject(Appoxee.Companion)
        }
    }
}
