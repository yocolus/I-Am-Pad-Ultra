package io.github.ezta23x.impadultra.hook

import io.github.ezta23x.impadultra.HookEntrance
import io.github.ezta23x.impadultra.bridge.IHookBridge
import io.github.ezta23x.impadultra.zygisk.EmbeddedXposedInterface
import io.github.libxposed.api.XposedInterfaceWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier

class XhsHookerTest {

    @Suppress("unused")
    private class FakeDeviceInfoContainer {
        var lastCloudDeviceType: String? = null

        fun getDeviceType(): String = "phone"

        fun getDeviceType(fallback: Int): Int = fallback

        fun getSavedDeviceType(): String = "phone"

        fun predictPad(): Boolean = false

        fun predictPad(flag: Int): Int = flag

        fun getDeviceAccurateModel(): String = "24129PN74C"

        fun updateCloudDeviceType(deviceType: String) {
            lastCloudDeviceType = deviceType
        }
    }

    private class RecordingHookBridge : IHookBridge {
        val callbacks = mutableMapOf<Member, IHookBridge.IMemberHookCallback>()

        override fun hookMethod(
            member: Member,
            callback: IHookBridge.IMemberHookCallback,
            priority: Int,
        ): IHookBridge.MemberUnhookHandle {
            callbacks[member] = callback
            return object : IHookBridge.MemberUnhookHandle {
                override fun unhook() {
                    callbacks.remove(member)
                }
            }
        }

        override fun deoptimize(executable: Executable): Boolean = false

        override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? =
            try {
                if (Modifier.isStatic(method.modifiers)) {
                    method.invoke(null, *args)
                } else {
                    method.invoke(thisObject, *args)
                }
            } catch (e: InvocationTargetException) {
                throw e.targetException ?: e
            }

        override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) = Unit

        override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
            throw UnsupportedOperationException()
        }
    }

    private class TestHookParam(
        override val member: Member,
        override val thisObject: Any?,
        override val args: Array<Any?>,
    ) : IHookBridge.IMemberHookParam {
        override var result: Any? = null
        override var throwable: Throwable? = null
        override var extra: Any? = null
    }

    @Test
    fun installHooksForClass_overridesDeviceTypeAndCloudUpdateWithoutSpoofingModel() {
        val bridge = RecordingHookBridge()
        val embedded = EmbeddedXposedInterface(bridge)
        val module = HookEntrance()
        (module as XposedInterfaceWrapper).attachFramework(embedded)

        val clazz = FakeDeviceInfoContainer::class.java
        XhsHooker().installHooksForClass(module, clazz)

        val target = FakeDeviceInfoContainer()

        fun invokeHooked(methodName: String, vararg args: Any?): Any? {
            val method = clazz.declaredMethods.first { it.name == methodName && it.parameterCount == args.size }
            val callback = bridge.callbacks.getValue(method)
            val param = TestHookParam(method, target, arrayOf(*args))
            callback.beforeHookedMember(param)
            assertNull(param.throwable)
            return param.result
        }

        assertEquals("pad", invokeHooked("getDeviceType"))
        assertEquals("pad", invokeHooked("getSavedDeviceType"))
        assertEquals(true, invokeHooked("predictPad"))

        invokeHooked("updateCloudDeviceType", "phone")
        assertEquals("pad", target.lastCloudDeviceType)

        val overloadedDeviceType = clazz.getDeclaredMethod("getDeviceType", Int::class.javaPrimitiveType)
        val overloadedPredictPad = clazz.getDeclaredMethod("predictPad", Int::class.javaPrimitiveType)
        assertFalse(bridge.callbacks.containsKey(overloadedDeviceType))
        assertFalse(bridge.callbacks.containsKey(overloadedPredictPad))

        val modelMethod = clazz.getDeclaredMethod("getDeviceAccurateModel")
        assertFalse(bridge.callbacks.containsKey(modelMethod))
        assertTrue(target.getDeviceAccurateModel() == "24129PN74C")
    }
}
