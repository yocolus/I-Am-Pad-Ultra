package io.github.ezta23x.impadultra.zygisk

import android.content.pm.ApplicationInfo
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

class ArtHookBridgeFixTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private object InitProbeFlags {
        var staticTargetInit = false
        var instanceTargetInit = false
    }

    @Suppress("unused")
    private class StaticTarget {
        companion object {
            init {
                InitProbeFlags.staticTargetInit = true
            }

            @JvmStatic
            fun staticTarget(): String = "ok"
        }
    }

    @Suppress("unused")
    private class InstanceTarget {
        companion object {
            init {
                InitProbeFlags.instanceTargetInit = true
            }
        }

        fun instanceMethod(): String = "ok"
    }

    @Suppress("unused")
    private class FailingStaticTarget {
        companion object {
            init {
                error("clinit boom")
            }

            @JvmStatic
            fun failingStatic(): String = "never"
        }
    }

    @Suppress("unused")
    private class DispatchTarget {
        var originalCalls = 0

        fun targetMethod(x: Int): String {
            originalCalls++
            return "orig-$x"
        }

        fun primitiveBoolean(): Boolean = true

        fun primitiveInt(): Int = 42
    }

    @Test
    fun ensureStaticClassInitialized_initializesStaticTargetClassOnce() {
        val loader = ArtHookBridgeFixTest::class.java.classLoader
        val cls = Class.forName("${ArtHookBridgeFixTest::class.java.name}\$StaticTarget", false, loader)
        val method = cls.getDeclaredMethod("staticTarget")

        assertFalse(InitProbeFlags.staticTargetInit)
        assertTrue(ArtHookBridge.ensureStaticClassInitialized(method))
        assertTrue(InitProbeFlags.staticTargetInit)
    }

    @Test
    fun ensureStaticClassInitialized_skipsInstanceMethodWithoutClinit() {
        val loader = ArtHookBridgeFixTest::class.java.classLoader
        val cls = Class.forName("${ArtHookBridgeFixTest::class.java.name}\$InstanceTarget", false, loader)
        val method = cls.getDeclaredMethod("instanceMethod")

        assertFalse(InitProbeFlags.instanceTargetInit)
        assertTrue(ArtHookBridge.ensureStaticClassInitialized(method))
        assertFalse(InitProbeFlags.instanceTargetInit)
    }

    @Test
    fun ensureStaticClassInitialized_returnsFalseWithoutCrashingWhenClinitThrows() {
        val loader = ArtHookBridgeFixTest::class.java.classLoader
        val cls = Class.forName("${ArtHookBridgeFixTest::class.java.name}\$FailingStaticTarget", false, loader)
        val method = cls.getDeclaredMethod("failingStatic")

        assertFalse(ArtHookBridge.ensureStaticClassInitialized(method))
    }

    @Test
    fun dispatch_executesCallbackAddedDynamicallyDuringBeforeHookedMember() {
        val target = DispatchTarget()
        val method = DispatchTarget::class.java.getDeclaredMethod("targetMethod", Int::class.javaPrimitiveType)
        val hookId = ArtHookBridgeRuntime.register(method, method, null)
        val events = mutableListOf<String>()

        try {
            val dynamicCallback = object : IHookBridge.IMemberHookCallback {
                override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                    events.add("B.before")
                }

                override fun afterHookedMember(param: IHookBridge.IMemberHookParam) {
                    events.add("B.after")
                }
            }

            val bootstrapCallback = object : IHookBridge.IMemberHookCallback {
                override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                    events.add("A.before")
                    ArtHookBridgeRuntime.addCallback(hookId, dynamicCallback, priority = 0)
                }

                override fun afterHookedMember(param: IHookBridge.IMemberHookParam) {
                    events.add("A.after")
                }
            }

            ArtHookBridgeRuntime.addCallback(hookId, bootstrapCallback, priority = 10000)

            val result = ArtHookBridgeRuntime.dispatch(hookId, target, arrayOf(7))
            assertEquals("orig-7", result)
            assertEquals(1, target.originalCalls)
            assertEquals(listOf("A.before", "B.before", "B.after", "A.after"), events)
        } finally {
            ArtHookBridgeRuntime.unregister(hookId)
        }
    }

    @Test
    fun dispatch_substitutesSafeDefaultWhenHookReturnsNullForPrimitiveMethod() {
        val target = DispatchTarget()
        val boolMethod = DispatchTarget::class.java.getDeclaredMethod("primitiveBoolean")
        val intMethod = DispatchTarget::class.java.getDeclaredMethod("primitiveInt")
        val boolHookId = ArtHookBridgeRuntime.register(boolMethod, boolMethod, null)
        val intHookId = ArtHookBridgeRuntime.register(intMethod, intMethod, null)
        val nullCallback = object : IHookBridge.IMemberHookCallback {
            override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                param.result = null
            }

            override fun afterHookedMember(param: IHookBridge.IMemberHookParam) = Unit
        }

        try {
            ArtHookBridgeRuntime.addCallback(boolHookId, nullCallback, priority = 0)
            ArtHookBridgeRuntime.addCallback(intHookId, nullCallback, priority = 0)

            assertEquals(false, ArtHookBridgeRuntime.dispatch(boolHookId, target, emptyArray()))
            assertEquals(0, ArtHookBridgeRuntime.dispatch(intHookId, target, emptyArray()))
        } finally {
            ArtHookBridgeRuntime.unregister(boolHookId)
            ArtHookBridgeRuntime.unregister(intHookId)
        }
    }

    @Test
    fun activateOnce_removesPackageWhenStartReturnsFalse_allowingRetryToSucceed() {
        val noopBridge = object : IHookBridge {
            override fun hookMethod(
                member: Member,
                callback: IHookBridge.IMemberHookCallback,
                priority: Int,
            ): IHookBridge.MemberUnhookHandle = object : IHookBridge.MemberUnhookHandle {
                override fun unhook() = Unit
            }
            override fun deoptimize(executable: Executable): Boolean = false
            override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? = null
            override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) = Unit
            override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
                throw UnsupportedOperationException()
            }
        }
        val embedded = EmbeddedXposedInterface(noopBridge)
        val appInfo = ApplicationInfo().apply { packageName = "com.example.retry" }
        val loader = ArtHookBridgeFixTest::class.java.classLoader!!
        var attempts = 0

        ZygiskEntry.resetForTesting()
        try {
            ZygiskEntry.activateOnce(embedded, appInfo, loader, "com.example.retry", "com.example.retry", false) { _, _, _, _, _ ->
                attempts++
                false
            }
            assertEquals(1, attempts)

            ZygiskEntry.activateOnce(embedded, appInfo, loader, "com.example.retry", "com.example.retry", false) { _, _, _, _, _ ->
                attempts++
                true
            }
            assertEquals(2, attempts)

            // Once activation succeeds, further invocations for the same package are deduplicated.
            ZygiskEntry.activateOnce(embedded, appInfo, loader, "com.example.retry", "com.example.retry", false) { _, _, _, _, _ ->
                attempts++
                true
            }
            assertEquals(2, attempts)
        } finally {
            ZygiskEntry.resetForTesting()
        }
    }

    @Test
    fun recordDiagLine_fallsBackToUnlockedAppendWhenLockFileUnavailable() {
        val noopBridge = object : IHookBridge {
            override fun hookMethod(
                member: Member,
                callback: IHookBridge.IMemberHookCallback,
                priority: Int,
            ): IHookBridge.MemberUnhookHandle = object : IHookBridge.MemberUnhookHandle {
                override fun unhook() = Unit
            }
            override fun deoptimize(executable: Executable): Boolean = false
            override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? = null
            override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) = Unit
            override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
                throw UnsupportedOperationException()
            }
        }
        val dataDir = tempFolder.newFolder("diag_data")
        val codeCache = File(dataDir, "code_cache").apply { mkdirs() }
        // Creating a directory at .oat_profile_log.lock forces RandomAccessFile(..., "rw") to fail.
        File(codeCache, EmbeddedXposedInterface.DIAG_LOG_LOCK_FILE_NAME).mkdirs()

        val embedded = EmbeddedXposedInterface(noopBridge)
        embedded.attachDiagLogDir(dataDir.absolutePath, "com.example.diag")
        embedded.recordDiagLine(Log.INFO, "DiagTest", "fallback log line")

        val diagFile = File(codeCache, EmbeddedXposedInterface.DIAG_LOG_FILE_NAME)
        assertTrue("diag log file should still be written when lock fails", diagFile.isFile)
        val content = diagFile.readText()
        assertTrue("diag log content missing expected message: $content", content.contains("DiagTest: fallback log line"))
    }

    private fun createRuntimeDelegatingBridge(): IHookBridge = object : IHookBridge {
        override fun hookMethod(
            member: Member,
            callback: IHookBridge.IMemberHookCallback,
            priority: Int,
        ): IHookBridge.MemberUnhookHandle {
            val hookId = requireNotNull(ArtHookBridgeRuntime.getHookId(member)) {
                "Member must already be registered in ArtHookBridgeRuntime: $member"
            }
            val reg = ArtHookBridgeRuntime.addCallback(hookId, callback, priority)
            return object : IHookBridge.MemberUnhookHandle {
                override fun unhook() {
                    ArtHookBridgeRuntime.removeCallback(hookId, reg)
                    if (ArtHookBridgeRuntime.getEntry(hookId)?.callbacks?.isEmpty() == true) {
                        ArtHookBridgeRuntime.retire(hookId)
                    }
                }
            }
        }

        override fun isHooked(member: Member): Boolean =
            ArtHookBridgeRuntime.getHookId(member) != null

        override fun deoptimize(executable: Executable): Boolean = false

        override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? =
            ArtHookBridgeRuntime.invokeOriginal(method, thisObject, args)

        override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) {
            ArtHookBridgeRuntime.invokeOriginal(ctor, thisObject, args)
        }

        override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
            throw UnsupportedOperationException()
        }
    }

    @Test
    fun dispatch_allowsInvokeOriginalAfterSelfRetireBeforeProceed() {
        val target = DispatchTarget()
        val method = DispatchTarget::class.java.getDeclaredMethod("targetMethod", Int::class.javaPrimitiveType)
        val hookId = ArtHookBridgeRuntime.register(method, method, null)

        try {
            val embedded = EmbeddedXposedInterface(createRuntimeDelegatingBridge())
            lateinit var handle: XposedInterface.HookHandle
            handle = embedded.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    handle.unhook()
                    chain.proceed()
                }

            val result = ArtHookBridgeRuntime.dispatch(hookId, target, arrayOf(99))
            assertEquals("orig-99", result)
            assertEquals(1, target.originalCalls)
            assertNull(ArtHookBridgeRuntime.getHookId(method))

            var threwAfterExit = false
            try {
                ArtHookBridgeRuntime.invokeOriginal(method, target, arrayOf(1))
            } catch (_: IllegalArgumentException) {
                threwAfterExit = true
            }
            assertTrue("invokeOriginal after dispatch exits should throw", threwAfterExit)
        } finally {
            ArtHookBridgeRuntime.unregister(hookId)
        }
    }

    @Test
    fun dispatch_nestedRetireUnwindsActiveDispatchesCleanly() {
        val target = DispatchTarget()
        val outerMethod = DispatchTarget::class.java.getDeclaredMethod("targetMethod", Int::class.javaPrimitiveType)
        val innerMethod = DispatchTarget::class.java.getDeclaredMethod("primitiveInt")
        val outerHookId = ArtHookBridgeRuntime.register(outerMethod, outerMethod, null)
        val innerHookId = ArtHookBridgeRuntime.register(innerMethod, innerMethod, null)

        try {
            val embedded = EmbeddedXposedInterface(createRuntimeDelegatingBridge())
            lateinit var innerHandle: XposedInterface.HookHandle
            innerHandle = embedded.hook(innerMethod).intercept { chain ->
                innerHandle.unhook()
                chain.proceed()
            }

            var innerResult: Any? = null
            lateinit var outerHandle: XposedInterface.HookHandle
            outerHandle = embedded.hook(outerMethod).intercept { chain ->
                outerHandle.unhook()
                innerResult = ArtHookBridgeRuntime.dispatch(innerHookId, target, emptyArray())
                chain.proceed()
            }

            val outerResult = ArtHookBridgeRuntime.dispatch(outerHookId, target, arrayOf(55))
            assertEquals("orig-55", outerResult)
            assertEquals(42, innerResult)
            assertEquals(1, target.originalCalls)
            assertNull(ArtHookBridgeRuntime.getHookId(outerMethod))
            assertNull(ArtHookBridgeRuntime.getHookId(innerMethod))

            for (retired in listOf(outerMethod to arrayOf<Any?>(1), innerMethod to emptyArray<Any?>())) {
                var threw = false
                try {
                    ArtHookBridgeRuntime.invokeOriginal(retired.first, target, retired.second)
                } catch (_: IllegalArgumentException) {
                    threw = true
                }
                assertTrue("activeDispatches leaked for ${retired.first.name}", threw)
            }
        } finally {
            ArtHookBridgeRuntime.unregister(outerHookId)
            ArtHookBridgeRuntime.unregister(innerHookId)
        }
    }
}
