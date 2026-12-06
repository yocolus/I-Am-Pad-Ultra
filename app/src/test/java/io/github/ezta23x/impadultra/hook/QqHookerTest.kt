package io.github.ezta23x.impadultra.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
