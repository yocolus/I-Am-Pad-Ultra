package io.github.ezta23x.impadultra.hook

import android.os.Handler
import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class QqHookerTest {

    @Test
    fun resolveStringPropertyOverride_handlesAllSupportedDeviceProps() {
        assertEquals(
            "tablet",
            QqHooker.resolveStringPropertyOverride("ro.build.characteristics"),
        )
        assertEquals(
            "tablet",
            QqHooker.resolveStringPropertyOverride("ro.vivo.device.type"),
        )
        assertEquals(
            "PAD",
            QqHooker.resolveStringPropertyOverride("ro.config.zui.devicetype"),
        )
        assertNull(QqHooker.resolveStringPropertyOverride("ro.product.model"))
        assertNull(QqHooker.resolveStringPropertyOverride("persist.sys.muiltdisplay_type"))
        assertNull(QqHooker.resolveStringPropertyOverride(null))
    }

    @Test
    fun resolveIntPropertyOverride_targetsOnlyMuiltdisplayType() {
        assertEquals(
            0,
            QqHooker.resolveIntPropertyOverride("persist.sys.muiltdisplay_type"),
        )
        assertNull(QqHooker.resolveIntPropertyOverride("ro.build.characteristics"))
        assertNull(QqHooker.resolveIntPropertyOverride("ro.build.version.sdk"))
        assertNull(QqHooker.resolveIntPropertyOverride(null))
    }

    @Test
    fun resolveOplusFeatureOverride_enablesTabletAndDisablesFold() {
        assertTrue(QqHooker.resolveOplusFeatureOverride("oplus.hardware.type.tablet") == true)
        assertFalse(QqHooker.resolveOplusFeatureOverride("oplus.hardware.type.fold") == true)
        assertNull(QqHooker.resolveOplusFeatureOverride("oplus.hardware.nfc"))
        assertNull(QqHooker.resolveOplusFeatureOverride(null))
    }

    @Test
    fun isTargetPackage_matchesQqTimAndClonePackages() {
        assertTrue(QqHooker.isTargetPackage("com.tencent.mobileqq"))
        assertTrue(QqHooker.isTargetPackage("com.tencent.tim"))
        assertTrue(QqHooker.isTargetPackage("com.tencent.mobileqq2"))
        assertTrue(QqHooker.isTargetPackage("com.tencent.tim2"))
        assertTrue(QqHooker.isTargetPackage("clone.com.tencent.mobileqq"))
        assertFalse(QqHooker.isTargetPackage("com.tencent.mm"))
        assertFalse(QqHooker.isTargetPackage("com.tencent.timer"))
        assertFalse(QqHooker.isTargetPackage("com.tencent.mobileqqs"))
        assertFalse(QqHooker.isTargetPackage("com.tencent.wework"))
        assertFalse(QqHooker.isTargetPackage("com.example.tim"))
        assertFalse(QqHooker.isTargetPackage(null))
    }

    @Test
    fun needsJavaHookFallback_matchesBrandAndCowRules() {
        assertFalse(QqHooker.needsJavaHookFallback("Xiaomi", "Xiaomi", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("HUAWEI", "HUAWEI", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("HONOR", "HONOR", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("samsung", "samsung", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("google", "Google", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("Lenovo", "motorola", true, true, false))
        assertTrue(QqHooker.needsJavaHookFallback("Lenovo", "motorola", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("vivo", "vivo", true, false, true))
        assertTrue(QqHooker.needsJavaHookFallback("vivo", "vivo", true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback("OPPO", "OPPO", true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback("OnePlus", "OnePlus", true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback("realme", "realme", true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback("iQOO", "vivo", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("iQOO", "vivo", true, false, true))
        assertTrue(QqHooker.needsJavaHookFallback("BBK", "EEBBK", true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback("motorola", "Lenovo", true, false, false))
        assertFalse(QqHooker.needsJavaHookFallback("motorola", "Lenovo", true, true, false))
        assertTrue(QqHooker.needsJavaHookFallback("EEBBK", "BBK", true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback("Xiaomi", "Xiaomi", false, false, false))
    }

    @Test
    fun needsSystemPropertiesHook_skipsSysPropsOnOplusWhenCowSucceeded() {
        assertFalse(QqHooker.needsSystemPropertiesHook("OPPO", "OPPO", true, false, false))
        assertFalse(QqHooker.needsSystemPropertiesHook("OnePlus", "OnePlus", true, false, false))
        assertFalse(QqHooker.needsSystemPropertiesHook("realme", "realme", true, false, false))
        assertFalse(QqHooker.needsSystemPropertiesHook("EEBBK", "BBK", true, false, false))
        assertTrue(QqHooker.needsSystemPropertiesHook("OPPO", "OPPO", false, false, false))
        assertTrue(QqHooker.needsSystemPropertiesHook("vivo", "vivo", true, false, false))
        assertFalse(QqHooker.needsSystemPropertiesHook("vivo", "vivo", true, false, true))
        assertTrue(QqHooker.needsSystemPropertiesHook("Lenovo", "motorola", true, false, false))
        assertFalse(QqHooker.needsSystemPropertiesHook("Lenovo", "motorola", true, true, false))

        assertTrue(QqHooker.needsJavaHookFallback("Xiaomi", "Xiaomi", true, false, false, foldFailed = true))
        assertTrue(QqHooker.needsSystemPropertiesHook("OPPO", "OPPO", true, false, false, foldFailed = true))
        assertFalse(QqHooker.needsJavaHookFallback(null, null, true, false, false))
        assertTrue(QqHooker.needsJavaHookFallback(null, null, false, false, false))
        assertFalse(QqHooker.needsSystemPropertiesHook(null, null, true, false, false))
    }

    @Test
    fun propValueMatchers_andVivoRuntimeCheck_behaveAsExpected() {
        assertTrue(QqHooker.isTabletCharacteristics("tablet"))
        assertTrue(QqHooker.isTabletCharacteristics("nosdcard,tablet"))
        assertFalse(QqHooker.isTabletCharacteristics("nosdcard"))
        assertFalse(QqHooker.isTabletCharacteristics(null))

        assertTrue(QqHooker.isZuiPadValue("pad"))
        assertTrue(QqHooker.isZuiPadValue("PAD_WITH_SIM"))
        assertFalse(QqHooker.isZuiPadValue("phone"))

        assertTrue(QqHooker.isVivoTabletValue("TABLET"))
        assertFalse(QqHooker.isVivoTabletValue("phone"))

        assertFalse(QqHooker.isVivoRuntimeTabletOk("vivo", true, "phone"))
        assertTrue(QqHooker.isVivoRuntimeTabletOk("vivo", true, "tablet"))
        assertTrue(QqHooker.isVivoRuntimeTabletOk("vivo", true, "TABLET"))
        assertTrue(QqHooker.isVivoRuntimeTabletOk("vivo", true, null))
        assertFalse(QqHooker.isVivoRuntimeTabletOk("vivo", false, "tablet"))
        assertTrue(QqHooker.isVivoRuntimeTabletOk("Xiaomi", true, "phone"))
        assertFalse(QqHooker.isVivoRuntimeTabletOk("Xiaomi", false, null))
    }

    @Test
    fun resolveTabletEnumConstant_matchesOnlyTabletConstant() {
        assertSame(
            FakeDeviceType.TABLET,
            QqHooker.resolveTabletEnumConstant(FakeDeviceType::class.java),
        )
        assertNull(QqHooker.resolveTabletEnumConstant(FakeFoldSwitch::class.java))
        assertNull(QqHooker.resolveTabletEnumConstant(String::class.java))
    }

    @Test
    fun primePadUtilClass_primesValidPadUtilShapeAndIgnoresOtherStaticFields() {
        ValidPadUtil.deviceType = FakeDeviceType.PHONE
        ValidPadUtil.initFlag.set(false)
        ValidPadUtil.foldSwitch = FakeFoldSwitch.NOT_INIT
        ValidPadUtil.redirector = null

        assertTrue(QqHooker.primePadUtilClass(ValidPadUtil::class.java))
        assertSame(FakeDeviceType.TABLET, ValidPadUtil.deviceType)
        assertTrue(ValidPadUtil.initFlag.get())
        assertSame(FakeFoldSwitch.NOT_INIT, ValidPadUtil.foldSwitch)
        assertNull(ValidPadUtil.redirector)
    }

    @Test
    fun primePadUtilClass_skipsClinitWhenSchemaDoesNotMatch() {
        val loader = QqHookerTest::class.java.classLoader!!
        val pkg = QqHookerTest::class.java.name

        skippedClinitRan.set(false)
        val missingFlagCls = Class.forName("$pkg\$MissingInitFlagPadUtil", false, loader)
        assertFalse(QqHooker.primePadUtilClass(missingFlagCls))
        assertFalse(skippedClinitRan.get())

        val duplicateFlagCls = Class.forName("$pkg\$DuplicateInitFlagPadUtil", false, loader)
        assertFalse(QqHooker.primePadUtilClass(duplicateFlagCls))
        assertFalse(skippedClinitRan.get())

        val finalDeviceTypeCls = Class.forName("$pkg\$FinalDeviceTypePadUtil", false, loader)
        assertFalse(QqHooker.primePadUtilClass(finalDeviceTypeCls))
        assertFalse(skippedClinitRan.get())
    }

    @Test
    fun primePadUtilClass_returnsFalseOnNullInitFlagAndClinitError() {
        val loader = QqHookerTest::class.java.classLoader!!
        val pkg = QqHookerTest::class.java.name

        val nullFlagCls = Class.forName("$pkg\$NullInitFlagPadUtil", false, loader)
        assertFalse(QqHooker.primePadUtilClass(nullFlagCls))

        val throwingCls = Class.forName("$pkg\$ThrowingClinitPadUtil", false, loader)
        assertFalse(QqHooker.primePadUtilClass(throwingCls))
    }

    @Test
    fun primePadUtil_returnsNullWhenClassLoaderNullOrClassMissing() {
        assertNull(QqHooker.primePadUtil(null))
        assertNull(QqHooker.primePadUtil(QqHookerTest::class.java.classLoader))
    }

    @Test
    fun resolvePostPatchClassLoaders_readsSuperclassCurrentLoaderAndDeduplicates() {
        val loaderA = object : ClassLoader(null) {}
        val loaderB = object : ClassLoader(null) {}

        val proxy = FakeRFixProxyApp(loaderA)
        val loaders = QqHooker.resolvePostPatchClassLoaders(
            tinkerApp = proxy,
            context = null,
            fallbackLoader = loaderB,
        )
        assertEquals(2, loaders.size)
        assertSame(loaderA, loaders[0])
        assertSame(loaderB, loaders[1])

        val deduped = QqHooker.resolvePostPatchClassLoaders(
            tinkerApp = proxy,
            context = null,
            fallbackLoader = loaderA,
        )
        assertEquals(1, deduped.size)
        assertSame(loaderA, deduped[0])

        val empty = QqHooker.resolvePostPatchClassLoaders(null, null, null)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun primePadUtilClass_primesIsolatedChildFirstClassLoadersIndependently() {
        val hostLoader = QqHookerTest::class.java.classLoader!!
        val padUtilName = ValidPadUtil::class.java.name
        val enumName = FakeDeviceType::class.java.name
        val foldName = FakeFoldSwitch::class.java.name

        fun newIsolatedLoader(): ClassLoader {
            val targets = setOf(padUtilName, enumName, foldName)
            return object : ClassLoader(hostLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name in targets) {
                        findLoadedClass(name)?.let { return it }
                        val res = name.replace('.', '/') + ".class"
                        val bytes = hostLoader.getResourceAsStream(res)!!.use { it.readBytes() }
                        val defined = defineClass(name, bytes, 0, bytes.size)
                        if (resolve) resolveClass(defined)
                        return defined
                    }
                    return super.loadClass(name, resolve)
                }
            }
        }

        val initialLoader = newIsolatedLoader()
        val patchedLoader = newIsolatedLoader()

        val initialCls = Class.forName(padUtilName, false, initialLoader)
        val patchedCls = Class.forName(padUtilName, false, patchedLoader)

        assertTrue(QqHooker.primePadUtilClass(initialCls))
        val initialTypeField = initialCls.getDeclaredField("deviceType").apply { isAccessible = true }
        val patchedTypeField = patchedCls.getDeclaredField("deviceType").apply { isAccessible = true }
        val patchedInitField = patchedCls.getDeclaredField("initFlag").apply { isAccessible = true }

        // Priming initial PathClassLoader does not affect a newly created TinkerClassLoader.
        assertEquals("TABLET", (initialTypeField.get(null) as Enum<*>).name)
        assertEquals("PHONE", (patchedTypeField.get(null) as Enum<*>).name)
        assertFalse((patchedInitField.get(null) as AtomicBoolean).get())

        // Re-priming the post-patch ClassLoader flips its PadUtil to TABLET with its own enum constant.
        assertTrue(QqHooker.primePadUtilClass(patchedCls))
        assertEquals("TABLET", (patchedTypeField.get(null) as Enum<*>).name)
        assertTrue((patchedInitField.get(null) as AtomicBoolean).get())
    }

    @Test
    fun isLikelyPostPatchClassLoader_acceptsDelegateChildAndRejectsUnrelatedLoaders() {
        val sysLoader = ClassLoader.getSystemClassLoader()
        val initialLoader = object : ClassLoader(sysLoader) {}
        val delegatePatchLoader = object : ClassLoader(initialLoader) {}
        val nestedPatchLoader = object : ClassLoader(delegatePatchLoader) {}
        val unrelatedLoader = object : ClassLoader(sysLoader) {}
        val bootLikeLoader = object : ClassLoader(null) {}

        assertFalse(QqHooker.isLikelyPostPatchClassLoader(null, initialLoader))
        assertFalse(QqHooker.isLikelyPostPatchClassLoader(initialLoader, initialLoader))
        assertFalse(QqHooker.isLikelyPostPatchClassLoader(sysLoader, initialLoader))
        assertFalse(QqHooker.isLikelyPostPatchClassLoader(bootLikeLoader, initialLoader))
        assertFalse(QqHooker.isLikelyPostPatchClassLoader(unrelatedLoader, initialLoader))
        assertFalse(
            QqHooker.isLikelyPostPatchClassLoader(
                candidate = delegatePatchLoader,
                initialClassLoader = initialLoader,
                moduleClassLoader = delegatePatchLoader,
            ),
        )

        assertTrue(QqHooker.isLikelyPostPatchClassLoader(delegatePatchLoader, initialLoader))
        assertTrue(QqHooker.isLikelyPostPatchClassLoader(nestedPatchLoader, initialLoader))
    }

    @Test
    @Suppress("DEPRECATION")
    fun wrapTinkerLogInlineFence_forwardsMessagesAndRestoresExactOriginal() {
        val forwardedCount = AtomicInteger(0)
        val interceptedCount = AtomicInteger(0)
        val original = object : Handler() {
            override fun handleMessage(msg: Message) {
                forwardedCount.incrementAndGet()
            }
        }
        FakeShareTinkerLog.tinkerLogInlineFenceRef[0] = original

        val binding = QqHooker.wrapTinkerLogInlineFence(FakeShareTinkerLog::class.java) { orig ->
            object : Handler() {
                override fun handleMessage(msg: Message) {
                    interceptedCount.incrementAndGet()
                    orig.handleMessage(msg)
                }
            }
        }
        assertNotNull(binding)
        assertNotSame(original, FakeShareTinkerLog.tinkerLogInlineFenceRef[0])

        FakeShareTinkerLog.tinkerLogInlineFenceRef[0]!!.handleMessage(Message())
        assertEquals(1, interceptedCount.get())
        assertEquals(1, forwardedCount.get())

        binding!!.restore()
        assertSame(original, FakeShareTinkerLog.tinkerLogInlineFenceRef[0])

        // If host replaces the fence itself before restore(), restore() must not clobber it.
        val binding2 = QqHooker.wrapTinkerLogInlineFence(FakeShareTinkerLog::class.java) { orig ->
            object : Handler() {
                override fun handleMessage(msg: Message) = orig.handleMessage(msg)
            }
        }!!
        val hostReplacement = object : Handler() {}
        FakeShareTinkerLog.tinkerLogInlineFenceRef[0] = hostReplacement
        binding2.restore()
        assertSame(hostReplacement, FakeShareTinkerLog.tinkerLogInlineFenceRef[0])
    }

    @Test
    @Suppress("DEPRECATION")
    fun wrapRFixLogInlineFence_forwardsMessagesAndRestoresExactOriginal() {
        val forwardedCount = AtomicInteger(0)
        val interceptedCount = AtomicInteger(0)
        val original = object : Handler() {
            override fun handleMessage(msg: Message) {
                forwardedCount.incrementAndGet()
            }
        }
        FakeRFixLog.sLogInlineFence = original

        val binding = QqHooker.wrapRFixLogInlineFence(FakeRFixLog::class.java) { orig ->
            object : Handler() {
                override fun handleMessage(msg: Message) {
                    interceptedCount.incrementAndGet()
                    orig.handleMessage(msg)
                }
            }
        }
        assertNotNull(binding)
        assertNotSame(original, FakeRFixLog.sLogInlineFence)

        FakeRFixLog.sLogInlineFence!!.handleMessage(Message())
        assertEquals(1, interceptedCount.get())
        assertEquals(1, forwardedCount.get())

        binding!!.restore()
        assertSame(original, FakeRFixLog.sLogInlineFence)

        // Final fence field must be refused cleanly rather than mutated.
        assertNull(QqHooker.wrapRFixLogInlineFence(FinalRFixLog::class.java) { it })
    }

    private class FakeShareTinkerLog {
        companion object {
            @JvmField
            val tinkerLogInlineFenceRef: Array<Handler?> = arrayOfNulls(1)
        }
    }

    private class FakeRFixLog {
        companion object {
            @JvmField
            val sLogImplLock: Any = Any()

            @JvmField
            var sLogInlineFence: Handler? = null
        }
    }

    @Suppress("DEPRECATION")
    private class FinalRFixLog {
        companion object {
            @JvmField
            val sLogInlineFence: Handler = object : Handler() {}
        }
    }

    private open class FakeTinkerBase(
        @Suppress("unused")
        private val mCurrentClassLoader: ClassLoader?,
    )

    private class FakeRFixProxyApp(loader: ClassLoader?) : FakeTinkerBase(loader)

    enum class FakeDeviceType { PHONE, TABLET, FOLD }
    enum class FakeFoldSwitch { NOT_INIT, OPEN, CLOSE }

    private class ValidPadUtil {
        companion object {
            @JvmField
            val initFlag = AtomicBoolean(false)

            @JvmField
            var deviceType: FakeDeviceType = FakeDeviceType.PHONE

            @JvmField
            var foldSwitch: FakeFoldSwitch = FakeFoldSwitch.NOT_INIT

            @JvmField
            var redirector: Any? = null
        }
    }

    private class MissingInitFlagPadUtil {
        companion object {
            @JvmField
            var deviceType: FakeDeviceType = FakeDeviceType.PHONE

            init {
                skippedClinitRan.set(true)
            }
        }
    }

    private class DuplicateInitFlagPadUtil {
        companion object {
            @JvmField
            val initFlagA = AtomicBoolean(false)

            @JvmField
            val initFlagB = AtomicBoolean(false)

            @JvmField
            var deviceType: FakeDeviceType = FakeDeviceType.PHONE

            init {
                skippedClinitRan.set(true)
            }
        }
    }

    private class FinalDeviceTypePadUtil {
        companion object {
            @JvmField
            val initFlag = AtomicBoolean(false)

            @JvmField
            val deviceType: FakeDeviceType = FakeDeviceType.PHONE

            init {
                skippedClinitRan.set(true)
            }
        }
    }

    private class NullInitFlagPadUtil {
        companion object {
            @JvmField
            val initFlag: AtomicBoolean? = null

            @JvmField
            var deviceType: FakeDeviceType = FakeDeviceType.PHONE
        }
    }

    private class ThrowingClinitPadUtil {
        companion object {
            @JvmField
            val initFlag = AtomicBoolean(false)

            @JvmField
            var deviceType: FakeDeviceType = FakeDeviceType.PHONE

            init {
                throw IllegalStateException("boom")
            }
        }
    }

    companion object {
        @JvmField
        val skippedClinitRan = AtomicBoolean(false)
    }
}
