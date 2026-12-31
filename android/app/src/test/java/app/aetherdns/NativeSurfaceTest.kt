package app.aetherdns

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativeSurfaceTest {
    @Test
    fun nativeBridgeExposesExactlySevenNativeFunctions() {
        val bridge = Class.forName("app.aetherdns.native.NativeBridge", false, javaClass.classLoader)
        val nativeMethods = bridge.declaredMethods
            .filter { Modifier.isNative(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf(
                "nativeCreate",
                "nativeStart",
                "nativeStop",
                "nativeDestroy",
                "nativeGetStats",
                "nativeGetLastError",
                "nativeOnNetworkChanged",
            ),
            nativeMethods,
        )
    }

    @Test
    fun nativeCallbacksExposesExactlyThreeMethods() {
        val callbacks = Class.forName("app.aetherdns.native.NativeCallbacks", false, javaClass.classLoader)
        assertTrue(callbacks.isInterface)
        val methods = callbacks.declaredMethods.map { it.name }.toSet()
        assertEquals(setOf("protectSocket", "onState", "onLog"), methods)
    }
}
