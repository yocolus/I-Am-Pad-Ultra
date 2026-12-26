package io.github.ezta23x.impadultra.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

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
