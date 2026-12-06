package io.github.ezta23x.impadultra.zygisk

import android.util.Log
import io.github.ezta23x.impadultra.bridge.IHookBridge
import io.github.libxposed.api.XposedInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method

class EmbeddedXposedInterfaceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Suppress("unused")
    class Target {
        var voidCalled = false

        fun voidMethod(arg: String?) {
            voidCalled = true
        }

        var lastUpdatedDeviceType: String? = null

        fun updateCloudDeviceType(deviceType: String) {
            lastUpdatedDeviceType = deviceType
        }

        companion object {
            @JvmStatic
            fun staticMethod(x: Int): String = "orig-$x"

            @JvmStatic
            fun staticNullable(s: String?): String = "static-${s ?: "null"}"

            @JvmStatic
            fun failingOriginal(): String {
                throw IllegalArgumentException("host invalid state")
            }
        }
    }

    @Suppress("unused")
    private class PrivateCtorTarget private constructor(val label: String?)

    private class FakeHookBridge : IHookBridge {
        var lastCallback: IHookBridge.IMemberHookCallback? = null
        var originalCalled = false
        var originalCallCount = 0
        var newInstanceOriginCount = 0
        val hookedMembers = HashSet<Member>()

        override fun hookMethod(
            member: Member,
            callback: IHookBridge.IMemberHookCallback,
            priority: Int,
        ): IHookBridge.MemberUnhookHandle {
            hookedMembers.add(member)
            lastCallback = callback
            return object : IHookBridge.MemberUnhookHandle {
                override fun unhook() {
                    hookedMembers.remove(member)
                }
            }
        }

        override fun isHooked(member: Member): Boolean = member in hookedMembers

        override fun deoptimize(executable: Executable): Boolean = false

        override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? {
            originalCalled = true
            originalCallCount++
            return try {
                if (java.lang.reflect.Modifier.isStatic(method.modifiers)) {
                    method.invoke(null, *args)
                } else {
                    method.invoke(thisObject, *args)
                }
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException ?: e
            }
        }

        override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) = Unit
        override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
            newInstanceOriginCount++
            constructor.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            return constructor.newInstance(*args) as T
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
    fun proceedOnVoidMethod_returnsNullWithoutNpe() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("voidMethod", String::class.java)

        xposed.hook(method).intercept { chain ->
            assertNull(chain.getArg(0))
            assertEquals(1, chain.args.size)
            chain.proceed()
        }

        val target = Target()
        val param = TestHookParam(method, target, arrayOf(null))
        bridge.lastCallback!!.beforeHookedMember(param)

        assertNull(param.throwable)
        assertNull(param.result)
        assertTrue(target.voidCalled)
        assertTrue(bridge.originalCalled)
    }

    @Test
    fun staticMethod_hasNullThisObjectAndProtectiveSwallowsHookException() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("staticMethod", Int::class.javaPrimitiveType)

        xposed.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                assertNull(chain.thisObject)
                throw IllegalStateException("boom inside hook")
            }

        val param = TestHookParam(method, null, arrayOf(42))
        bridge.lastCallback!!.beforeHookedMember(param)

        assertNull(param.throwable)
        assertEquals("orig-42", param.result)
        assertTrue(bridge.originalCalled)
    }

    @Test
    fun originalMethodException_propagatesOnceWithoutDoubleInvokeUnderProtective() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("failingOriginal")

        xposed.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain -> chain.proceed() }

        val param = TestHookParam(method, null, emptyArray())
        bridge.lastCallback!!.beforeHookedMember(param)

        assertEquals(1, bridge.originalCallCount)
        assertNull(param.result)
        assertTrue(param.throwable is IllegalArgumentException)
        assertEquals("host invalid state", param.throwable?.message)
    }

    @Test
    fun proceedWithArgs_forwardsReplacedArgumentToOriginalMethod() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("updateCloudDeviceType", String::class.java)

        xposed.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain -> chain.proceed(arrayOf<Any>("pad")) }

        val target = Target()
        val param = TestHookParam(method, target, arrayOf("phone"))
        bridge.lastCallback!!.beforeHookedMember(param)

        assertNull(param.throwable)
        assertEquals("pad", target.lastUpdatedDeviceType)
    }

    @Test
    fun diagLog_defaultsOffAndAtomicallyTrimsWhenEnabled() {
        val dataDir = tempFolder.newFolder("diag_host")
        val logFile = File(dataDir, "code_cache/${EmbeddedXposedInterface.DIAG_LOG_FILE_NAME}")

        val disabled = EmbeddedXposedInterface(FakeHookBridge())
        disabled.recordDiagLine(Log.INFO, "TestTag", "must not create file when disabled")
        assertFalse(logFile.exists())

        val enabled = EmbeddedXposedInterface(FakeHookBridge())
        enabled.attachDiagLogDir(dataDir.absolutePath, "com.tencent.mm")
        enabled.recordDiagLine(Log.DEBUG, "TestTag", "debug suppressed")
        assertFalse(logFile.exists())

        val payload = "X".repeat(380)
        repeat(80) { idx ->
            enabled.recordDiagLine(Log.INFO, "TestTag", "entry-$idx-$payload")
        }
        assertTrue(logFile.isFile)
        assertTrue(logFile.length() <= 16 * 1024L + 512L)
        val content = logFile.readText(Charsets.UTF_8)
        assertTrue(content.contains("entry-79-"))
        assertFalse(content.contains("entry-0-"))
    }

    @Test
    fun multiHookChaining_runsByPriorityForwardingArgsAndInvokingOriginalOnce() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("updateCloudDeviceType", String::class.java)
        val events = mutableListOf<String>()

        xposed.hook(method)
            .setPriority(10)
            .intercept { chain ->
                events.add("low.before(${chain.getArg(0)})")
                val res = chain.proceed(arrayOf<Any>("${chain.getArg(0)}-low"))
                events.add("low.after")
                res
            }

        xposed.hook(method)
            .setPriority(100)
            .intercept { chain ->
                events.add("high.before(${chain.getArg(0)})")
                val res = chain.proceed(arrayOf<Any>("${chain.getArg(0)}-high"))
                events.add("high.after")
                res
            }

        val target = Target()
        val param = TestHookParam(method, target, arrayOf("phone"))
        bridge.lastCallback!!.beforeHookedMember(param)

        assertNull(param.throwable)
        assertEquals(1, bridge.originalCallCount)
        assertEquals("phone-high-low", target.lastUpdatedDeviceType)
        assertEquals(
            listOf("high.before(phone)", "low.before(phone-high)", "low.after", "high.after"),
            events,
        )
    }

    @Test
    fun protectiveHooker_catchingOriginalAndThrowingNew_doesNotDoubleInvokeOriginal() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("failingOriginal")

        xposed.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                try {
                    chain.proceed()
                } catch (orig: Throwable) {
                    throw IllegalStateException("wrapped: ${orig.message}")
                }
            }

        val param = TestHookParam(method, null, emptyArray())
        bridge.lastCallback!!.beforeHookedMember(param)

        assertEquals(1, bridge.originalCallCount)
        assertNull(param.result)
        assertTrue(param.throwable is IllegalArgumentException)
        assertEquals("host invalid state", param.throwable?.message)
    }

    @Test
    fun protectiveHooker_throwingAfterSuccessfulProceed_preservesResultWithoutDoubleInvoke() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("staticMethod", Int::class.javaPrimitiveType)

        xposed.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                chain.proceed()
                throw IllegalStateException("post-proceed hook failure")
            }

        val param = TestHookParam(method, null, arrayOf(9))
        bridge.lastCallback!!.beforeHookedMember(param)

        assertEquals(1, bridge.originalCallCount)
        assertNull(param.throwable)
        assertEquals("orig-9", param.result)
    }

    @Test(expected = UnsupportedOperationException::class)
    fun hookClassInitializer_throwsUnsupportedOperation() {
        val xposed = EmbeddedXposedInterface(FakeHookBridge())
        xposed.hookClassInitializer(Target::class.java)
    }

    @Test
    fun methodInvoker_hookedMethodThrowingIllegalArgumentException_propagatesOnceWithoutFallbackOrRecursion() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val method = Target::class.java.getDeclaredMethod("failingOriginal")

        xposed.hook(method).intercept { chain -> chain.proceed() }

        val invoker = xposed.getInvoker(method)
        val thrown = runCatching { invoker.invoke(null) }.exceptionOrNull()

        assertEquals(1, bridge.originalCallCount)
        assertTrue(thrown is IllegalArgumentException)
        assertEquals("host invalid state", thrown?.message)
    }

    @Test
    fun methodInvoker_unhookedStaticAndInstanceMethods_acceptNullReceiverAndNullArgs() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val staticMethod = Target::class.java.getDeclaredMethod("staticNullable", String::class.java)
        val instanceMethod = Target::class.java.getDeclaredMethod("voidMethod", String::class.java)

        assertEquals("static-null", xposed.getInvoker(staticMethod).invoke(null, null))
        assertEquals("static-hi", xposed.getInvoker(staticMethod).invoke(null, "hi"))

        val target = Target()
        assertNull(xposed.getInvoker(instanceMethod).invoke(target, null))
        assertTrue(target.voidCalled)
        assertEquals(0, bridge.originalCallCount)
    }

    @Test
    fun ctorInvoker_unhookedAndHookedConstructors_instantiateCleanly() {
        val bridge = FakeHookBridge()
        val xposed = EmbeddedXposedInterface(bridge)
        val ctor = PrivateCtorTarget::class.java.getDeclaredConstructor(String::class.java)

        val unhookedInstance = xposed.getInvoker(ctor).newInstance(null)
        assertNull(unhookedInstance.label)
        assertEquals(0, bridge.newInstanceOriginCount)

        xposed.hook(ctor).intercept { chain -> chain.proceed() }
        val hookedInstance = xposed.getInvoker(ctor).newInstance("from-hooked")
        assertEquals("from-hooked", hookedInstance.label)
        assertEquals(1, bridge.newInstanceOriginCount)
    }
}
