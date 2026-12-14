package com.onesignal.mocks

import com.onesignal.IOneSignal
import com.onesignal.common.services.IServiceProvider
import io.mockk.coEvery
import io.mockk.mockk

/**
 * Stand-in for the process-wide SDK. Reflective: OneSignalRuntime is internal to :core.
 * OneSignal.getService is inline, so an object mock does not intercept initWithContext.
 */
object OneSignalRuntimeHook {
    private val runtimeClass by lazy { Class.forName("com.onesignal.internal.OneSignalRuntime") }
    private val instance by lazy { runtimeClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null) }
    private val sdkField by lazy { runtimeClass.getDeclaredField("sdk").apply { isAccessible = true } }

    /** What the stand-in returns from `initWithContext`, for specs that drive init success. */
    var initResult: () -> Boolean = { false }

    /** A relaxed stand-in that also answers [IServiceProvider], so `getService` resolves from it. */
    fun install(): IOneSignal {
        initResult = { false }
        val fake = mockk<IOneSignal>(relaxed = true, moreInterfaces = arrayOf(IServiceProvider::class))
        coEvery { fake.initWithContext(any()) } answers { initResult() }
        publish(fake)
        return fake
    }

    fun publish(impl: IOneSignal?) = sdkField.set(instance, impl)

    fun clear() {
        initResult = { false }
        publish(null)
    }
}
