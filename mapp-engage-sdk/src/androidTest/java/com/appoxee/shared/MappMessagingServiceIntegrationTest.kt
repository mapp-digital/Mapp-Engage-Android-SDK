package com.appoxee.shared

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.appoxee.internal.container.AppoxeeContainer
import com.appoxee.internal.network.exceptions.DeviceNotRegisteredException
import com.appoxee.internal.ui.push.base.PushManagerImpl
import com.google.common.truth.Truth.assertThat
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MappMessagingServiceIntegrationTest {
    @Test
    fun pushBeforeInitializationOptionsArePersistedReportsUncaughtException() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = AppoxeeContainer.getInstance(context).storage
        val savedOptions = storage.getInitOptions()
        try {
            if (savedOptions != null) storage.saveInitOptions(null)
            assertThat(storage.getInitOptions()).isNull()

            val bound = CountDownLatch(1)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    bound.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) = Unit
            }
            val intent = Intent(context, MappMessagingService::class.java)
                .setAction("com.google.firebase.MESSAGING_EVENT")
            check(context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                "Could not bind the SDK messaging service"
            }
            try {
                check(bound.await(10, TimeUnit.SECONDS)) { "SDK messaging service did not bind" }
                val service = checkNotNull(MappMessagingService.instance)
                val message = RemoteMessage.Builder("sdk-2223-test")
                    .addData("p", "2223")
                    .build()

                val uncaught = LinkedBlockingQueue<Throwable>()
                val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
                // Record the expected fatal exception at the process boundary without killing the test runner.
                Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                    if (error is DeviceNotRegisteredException && error.stackTrace.any {
                            it.className == PushManagerImpl::class.java.name && it.methodName == "getOptions"
                        }
                    ) {
                        uncaught.add(error)
                    } else {
                        previousHandler?.uncaughtException(thread, error)
                    }
                }
                try {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        service.onMessageReceived(message)
                    }
                    assertThat(uncaught.poll(10, TimeUnit.SECONDS))
                        .isInstanceOf(DeviceNotRegisteredException::class.java)
                } finally {
                    Thread.setDefaultUncaughtExceptionHandler(previousHandler)
                }
            } finally {
                context.unbindService(connection)
            }
        } finally {
            if (savedOptions != null) storage.saveInitOptions(savedOptions)
        }
    }
}
