package io.github.ezta23x.impadultra.zygisk

import android.content.pm.ApplicationInfo
import android.util.Log
import io.github.ezta23x.impadultra.bridge.IHookBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
