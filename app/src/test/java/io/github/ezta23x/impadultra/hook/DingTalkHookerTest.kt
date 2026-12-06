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
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier

class DingTalkHookerTest {

    private interface FakeBottomButtonClickListener {
        fun onScanLoginClicked(isPad: Boolean, isPrivacyChecked: Boolean)
        fun onAddConfClicked()
    }

    @Suppress("unused")
    private class FakeOverlayManager(private val shouldThrow: Boolean = false) {
        val hideCalls = mutableListOf<Pair<Boolean, Boolean>>()

        fun hideOverlay(animated: Boolean, checkPrivacy: Boolean) {
            hideCalls += animated to checkPrivacy
            if (shouldThrow) {
                throw IllegalStateException("overlay hide failed")
            }
        }
    }

    private class FakeDelegateListener : FakeBottomButtonClickListener {
        val scanCalls = mutableListOf<Pair<Boolean, Boolean>>()
        var confCallCount = 0

        override fun onScanLoginClicked(isPad: Boolean, isPrivacyChecked: Boolean) {
            scanCalls += isPad to isPrivacyChecked
        }

        override fun onAddConfClicked() {
            confCallCount++
        }
    }

    @Suppress("unused")
    private class FakeThirdPartyListener(
        private val manager: FakeOverlayManager,
        private val delegate: FakeBottomButtonClickListener?,
    ) : FakeBottomButtonClickListener {
        var noopScanCount = 0
        var noopConfCount = 0

        override fun onScanLoginClicked(isPad: Boolean, isPrivacyChecked: Boolean) {
            noopScanCount++
        }

        override fun onAddConfClicked() {
            noopConfCount++
        }
    }

    @Suppress("unused")
    private class FakeScanLauncher {
        val launchedArgs = mutableListOf<Pair<Boolean, Boolean>>()

        fun launchScan(isPad: Boolean, isPrivacyChecked: Boolean) {
            launchedArgs += isPad to isPrivacyChecked
        }
    }

    @Suppress("unused")
    private class FakeGlobalScanUrlProvider {
        companion object {
            @JvmStatic
            fun getCnUrl(isPad: Boolean): String =
                "https://login.dingtalk.com/oauth2/pad_call_back.htm?pad=$isPad"

            @JvmStatic
            fun getAlreadyGlobalUrl(): String =
                "https://login.dingtalk.io/oauth2/pad_call_back.htm"

            @JvmStatic
            fun getNullUrl(): Any? = null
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

    private fun newModule(): Pair<HookEntrance, RecordingHookBridge> {
        val bridge = RecordingHookBridge()
        val module = HookEntrance()
        (module as XposedInterfaceWrapper).attachFramework(EmbeddedXposedInterface(bridge))
        return module to bridge
    }

    private fun dispatchHook(
        bridge: RecordingHookBridge,
        method: Method,
        receiver: Any?,
        vararg args: Any?,
    ): TestHookParam {
        val callback = bridge.callbacks.getValue(method)
        val param = TestHookParam(method, receiver, arrayOf(*args))
        callback.beforeHookedMember(param)
        return param
    }

    @Test
    fun hookScanLoginLauncher_forcesPadArgTrueWhilePreservingPrivacyFlag() {
        val (module, bridge) = newModule()
        val launcher = FakeScanLauncher()
        val method = FakeScanLauncher::class.java.getDeclaredMethod(
            "launchScan",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )

        DingTalkHooker.hookScanLoginLauncher(module, method)

        val p1 = dispatchHook(bridge, method, launcher, false, false)
        val p2 = dispatchHook(bridge, method, launcher, false, true)

        assertNull(p1.throwable)
        assertNull(p2.throwable)
        assertEquals(listOf(true to false, true to true), launcher.launchedArgs)
    }

    @Test
    fun hookThirdPartyListener_hidesOverlayAndForwardsScanAndConfClicks() {
        val (module, bridge) = newModule()
        val scanMethod = FakeThirdPartyListener::class.java.getDeclaredMethod(
            "onScanLoginClicked",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val confMethod = FakeThirdPartyListener::class.java.getDeclaredMethod("onAddConfClicked")
        val hideMethod = FakeOverlayManager::class.java.getDeclaredMethod(
            "hideOverlay",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )

        DingTalkHooker.hookThirdPartyListener(module, scanMethod, hideMethod)
        DingTalkHooker.hookThirdPartyListener(module, confMethod, hideMethod)

        val manager = FakeOverlayManager()
        val delegate = FakeDelegateListener()
        val listener = FakeThirdPartyListener(manager, delegate)

        val scanParam = dispatchHook(bridge, scanMethod, listener, true, true)
        val confParam = dispatchHook(bridge, confMethod, listener)

        assertNull(scanParam.throwable)
        assertNull(confParam.throwable)
        assertEquals(listOf(false to false, false to false), manager.hideCalls)
        assertEquals(listOf(true to true), delegate.scanCalls)
        assertEquals(1, delegate.confCallCount)
        assertEquals(0, listener.noopScanCount)
        assertEquals(0, listener.noopConfCount)
    }

    @Test
    fun hookThirdPartyListener_forwardsClicksWhenHideMethodMissingOrThrows() {
        val (module, bridge) = newModule()
        val scanMethod = FakeThirdPartyListener::class.java.getDeclaredMethod(
            "onScanLoginClicked",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val confMethod = FakeThirdPartyListener::class.java.getDeclaredMethod("onAddConfClicked")
        val throwingHideMethod = FakeOverlayManager::class.java.getDeclaredMethod(
            "hideOverlay",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )

        DingTalkHooker.hookThirdPartyListener(module, scanMethod, null)
        DingTalkHooker.hookThirdPartyListener(module, confMethod, throwingHideMethod)

        val manager = FakeOverlayManager(shouldThrow = true)
        val delegate = FakeDelegateListener()
        val listener = FakeThirdPartyListener(manager, delegate)

        val scanParam = dispatchHook(bridge, scanMethod, listener, true, false)
        val confParam = dispatchHook(bridge, confMethod, listener)

        assertNull(scanParam.throwable)
        assertNull(confParam.throwable)
        assertEquals(listOf(false to false), manager.hideCalls)
        assertEquals(listOf(true to false), delegate.scanCalls)
        assertEquals(1, delegate.confCallCount)
        assertFalse(listener.noopScanCount > 0)
        assertTrue(delegate.confCallCount == 1)
    }

    @Test
    fun hookThirdPartyListener_fallsBackSafelyWhenDelegateIsNull() {
        val (module, bridge) = newModule()
        val scanMethod = FakeThirdPartyListener::class.java.getDeclaredMethod(
            "onScanLoginClicked",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val hideMethod = FakeOverlayManager::class.java.getDeclaredMethod(
            "hideOverlay",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )

        DingTalkHooker.hookThirdPartyListener(module, scanMethod, hideMethod)

        val manager = FakeOverlayManager()
        val listener = FakeThirdPartyListener(manager, null)

        val param = dispatchHook(bridge, scanMethod, listener, true, true)

        assertNull(param.throwable)
        assertEquals(listOf(false to false), manager.hideCalls)
        assertEquals(1, listener.noopScanCount)
    }

    @Test
    fun globalPackageAndScanUrlRewrite_handleBothModernAndLegacyUrls() {
        assertTrue(DingTalkHooker.isGlobalPackage("com.alibaba.dingtalk.global"))
        assertTrue(DingTalkHooker.isGlobalPackage("com.alibaba.dingtalk.global.clone"))
        assertFalse(DingTalkHooker.isGlobalPackage("com.alibaba.android.rimet"))

        assertEquals(
            "https://login.dingtalk.io/oauth2/pad_call_back.htm?a=1",
            DingTalkHooker.rewriteGlobalScanLoginUrl("https://login.dingtalk.com/oauth2/pad_call_back.htm?a=1"),
        )
        assertEquals(
            "https://example.com/path",
            DingTalkHooker.rewriteGlobalScanLoginUrl("https://example.com/path"),
        )

        val (module, bridge) = newModule()
        val cnMethod = FakeGlobalScanUrlProvider::class.java.getDeclaredMethod(
            "getCnUrl",
            Boolean::class.javaPrimitiveType,
        )
        val globalMethod = FakeGlobalScanUrlProvider::class.java.getDeclaredMethod("getAlreadyGlobalUrl")
        val nullMethod = FakeGlobalScanUrlProvider::class.java.getDeclaredMethod("getNullUrl")

        DingTalkHooker.hookGlobalScanLoginUrl(module, cnMethod)
        DingTalkHooker.hookGlobalScanLoginUrl(module, globalMethod)
        DingTalkHooker.hookGlobalScanLoginUrl(module, nullMethod)

        val cnParam = dispatchHook(bridge, cnMethod, null, true)
        val globalParam = dispatchHook(bridge, globalMethod, null)
        val nullParam = dispatchHook(bridge, nullMethod, null)

        assertNull(cnParam.throwable)
        assertEquals("https://login.dingtalk.io/oauth2/pad_call_back.htm?pad=true", cnParam.result)
        assertNull(globalParam.throwable)
        assertEquals("https://login.dingtalk.io/oauth2/pad_call_back.htm", globalParam.result)
        assertNull(nullParam.throwable)
        assertNull(nullParam.result)
    }

    private class SyntheticClassLoader(private val presentClasses: Set<String>) : ClassLoader(null) {
        override fun findClass(name: String): Class<*> {
            if (name !in presentClasses) {
                throw ClassNotFoundException(name)
            }
            val bytes = minimalClassBytes(name)
            return defineClass(name, bytes, 0, bytes.size)
        }

        private fun minimalClassBytes(binaryName: String): ByteArray {
            val internalName = binaryName.replace('.', '/')
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { dos ->
                dos.writeInt(0xCAFEBABE.toInt())
                dos.writeShort(0) // minor
                dos.writeShort(52) // major (Java 8)
                dos.writeShort(5) // constant_pool_count (1..4)
                dos.writeByte(7) // #1 Class this
                dos.writeShort(2)
                dos.writeByte(1) // #2 Utf8 internalName
                dos.writeUTF(internalName)
                dos.writeByte(7) // #3 Class super
                dos.writeShort(4)
                dos.writeByte(1) // #4 Utf8 java/lang/Object
                dos.writeUTF("java/lang/Object")
                dos.writeShort(0x0021) // public super
                dos.writeShort(1) // this_class
                dos.writeShort(3) // super_class
                dos.writeShort(0) // interfaces_count
                dos.writeShort(0) // fields_count
                dos.writeShort(0) // methods_count
                dos.writeShort(0) // attributes_count
            }
            return out.toByteArray()
        }
    }

    @Test
    fun isGlobalEdition_distinguishesRenamedDomesticCloneFromGlobalClone() {
        val cnLoader = SyntheticClassLoader(setOf("com.alibaba.android.rimet.LauncherApplication"))
        val globalLoader = SyntheticClassLoader(
            setOf(
                "com.alibaba.android.rimet.LauncherApplication",
                "com.alibaba.dingtalk.global.BuildConfig",
            ),
        )

        assertTrue(DingTalkHooker.isGlobalEdition("com.alibaba.dingtalk.global", cnLoader))
        assertFalse(DingTalkHooker.isGlobalEdition("com.alibaba.android.rimet", globalLoader))
        assertFalse(DingTalkHooker.isGlobalEdition("com.clone.dd", cnLoader))
        assertTrue(DingTalkHooker.isGlobalEdition("com.clone.ddglobal", globalLoader))
    }
}
