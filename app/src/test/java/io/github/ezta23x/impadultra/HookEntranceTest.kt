package io.github.ezta23x.impadultra

import io.github.ezta23x.impadultra.hook.CustomWeWorkHooker
import io.github.ezta23x.impadultra.hook.DingTalkHooker
import io.github.ezta23x.impadultra.hook.PddHooker
import io.github.ezta23x.impadultra.hook.QqHooker
import io.github.ezta23x.impadultra.hook.WeChatHooker
import io.github.ezta23x.impadultra.hook.WeWorkHooker
import io.github.ezta23x.impadultra.hook.XhsHooker
import io.github.libxposed.api.XposedModuleInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Proxy

class HookEntranceTest {

    private class SyntheticClassLoader(vararg classNames: String) : ClassLoader(null) {
        private val names = classNames.toSet()

        override fun findClass(name: String): Class<*> {
            if (name !in names) {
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

    private fun fakePackageParam(
        pkg: String,
        classLoader: ClassLoader? = null,
    ): XposedModuleInterface.PackageReadyParam =
        Proxy.newProxyInstance(
            XposedModuleInterface.PackageReadyParam::class.java.classLoader,
            arrayOf(XposedModuleInterface.PackageReadyParam::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPackageName" -> pkg
                "getClassLoader", "getDefaultClassLoader" -> classLoader
                "isFirstPackage" -> true
                else -> null
            }
        } as XposedModuleInterface.PackageReadyParam

    @Test
    fun weWorkHooker_isRegisteredBeforeCustomWeWorkHooker() {
        val entrance = HookEntrance()
        val weWorkIdx = entrance.hookers.indexOfFirst { it is WeWorkHooker }
        val customIdx = entrance.hookers.indexOfFirst { it is CustomWeWorkHooker }
        assertTrue("WeWorkHooker must exist", weWorkIdx >= 0)
        assertTrue("CustomWeWorkHooker must exist", customIdx >= 0)
        assertTrue("WeWorkHooker must precede CustomWeWorkHooker", weWorkIdx < customIdx)
    }

    @Test
    fun hookers_consolidatesQqAndTimIntoSingleQqHooker() {
        val entrance = HookEntrance()
        assertEquals(7, entrance.hookers.size)
        assertEquals(1, entrance.hookers.count { it is QqHooker })
    }

    @Test
    fun packageMatchers_acceptOfficialAndClonePackages_rejectUnrelated() {
        val weChat = WeChatHooker()
        assertTrue(weChat.matchesPackage("com.tencent.mm"))
        assertTrue(weChat.matchesPackage("com.tencent.mm.clone"))
        assertTrue(weChat.matchesPackage("com.tencent.mm2"))
        assertTrue(weChat.matchesPackage("clone.com.tencent.mm"))
        assertFalse(weChat.matchesPackage("com.tencent.mms"))
        assertFalse(weChat.matchesPackage("com.tencent.mmkv"))
        assertFalse(weChat.matchesPackage("mycom.tencent.mm"))
        assertFalse(weChat.matchesPackage("com.example.chat"))

        val weWork = WeWorkHooker()
        assertTrue(weWork.matchesPackage("com.tencent.wework"))
        assertTrue(weWork.matchesPackage("com.tencent.wework.work"))
        assertTrue(weWork.matchesPackage("com.tencent.wework2"))
        assertFalse(weWork.matchesPackage("com.tencent.weworks"))
        assertFalse(weWork.matchesPackage("com.tencent.weworklocal"))
        assertFalse(weWork.matchesPackage("com.airchina.wecompro"))

        val xhs = XhsHooker()
        assertTrue(xhs.matchesPackage("com.xingin.xhs"))
        assertTrue(xhs.matchesPackage("com.xingin.xhs.clone"))
        assertTrue(xhs.matchesPackage("com.xingin.xhs2"))
        assertFalse(xhs.matchesPackage("com.example.notes"))

        val dingTalk = DingTalkHooker()
        assertTrue(dingTalk.matchesPackage("com.alibaba.android.rimet"))
        assertTrue(dingTalk.matchesPackage("com.alibaba.android.rimet2"))
        assertTrue(dingTalk.matchesPackage("com.alibaba.dingtalk.global"))
        assertTrue(dingTalk.matchesPackage("com.alibaba.dingtalk.global2"))
        assertFalse(dingTalk.matchesPackage("com.example.rimet"))

        val pdd = PddHooker()
        assertTrue(pdd.matchesPackage("com.xunmeng.pinduoduo"))
        assertTrue(pdd.matchesPackage("com.xunmeng.pinduoduo2"))
        assertFalse(pdd.matchesPackage("com.example.shop"))

        val customWeWork = CustomWeWorkHooker()
        assertTrue(customWeWork.matchesPackage("com.airchina.wecompro"))
        assertTrue(customWeWork.matchesPackage("com.airchina.wecompro.clone"))
        assertTrue(customWeWork.matchesPackage("com.tencent.weworklocal"))
        assertTrue(customWeWork.matchesPackage("com.tencent.weworklocal.clone"))
        assertFalse(customWeWork.matchesPackage("com.tencent.wework"))
    }

    @Test
    fun findHooker_usesTwoPassMatchingAndPreservesWeWorkPrecedence() {
        val entrance = HookEntrance()

        // Official WeWork with WwUtil class must stay on WeWorkHooker via Pass 1.
        val weWorkParam = fakePackageParam(
            "com.tencent.wework",
            SyntheticClassLoader("com.tencent.wework.common.utils.WwUtil"),
        )
        assertTrue(entrance.findHooker(weWorkParam) is WeWorkHooker)

        val oemParam = fakePackageParam(
            "com.airchina.wecompro",
            SyntheticClassLoader("com.tencent.wework.common.utils.WwUtil"),
        )
        assertTrue(entrance.findHooker(oemParam) is CustomWeWorkHooker)

        val weWorkLocalParam = fakePackageParam(
            "com.tencent.weworklocal",
            SyntheticClassLoader("com.tencent.wework.common.utils.WwUtil"),
        )
        assertTrue(entrance.findHooker(weWorkLocalParam) is CustomWeWorkHooker)

        // Completely renamed third-party clones resolve via Pass 2 feature classes.
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.clone.qq", SyntheticClassLoader("com.tencent.common.config.PadUtil")),
            ) is QqHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.clone.wx", SyntheticClassLoader("com.tencent.mm.app.Application")),
            ) is WeChatHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.clone.xhs", SyntheticClassLoader("com.xingin.adaptation.device.DeviceInfoContainer")),
            ) is XhsHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.clone.dd", SyntheticClassLoader("com.alibaba.android.rimet.LauncherApplication")),
            ) is DingTalkHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.custom.ding", SyntheticClassLoader("com.alibaba.android.rimet.biz.LaunchHomeActivity")),
            ) is DingTalkHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.clone.pdd", SyntheticClassLoader("com.xunmeng.pinduoduo.ui.activity.HomeActivity")),
            ) is PddHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.clone.wecom", SyntheticClassLoader("com.tencent.wework.common.utils.WwUtil")),
            ) is CustomWeWorkHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.sinopec.wecom", SyntheticClassLoader("com.tencent.wework.launch.WwApplication")),
            ) is CustomWeWorkHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.sinopec.wecom2", SyntheticClassLoader("com.tencent.weworklocal.foundation.impl.WeworkServiceImpl")),
            ) is CustomWeWorkHooker,
        )
        assertTrue(
            entrance.findHooker(
                fakePackageParam("com.sinopec.wecom3", SyntheticClassLoader("com.tencent.weworklocal.foundation.logic.Application")),
            ) is CustomWeWorkHooker,
        )
        assertNull(
            entrance.findHooker(
                fakePackageParam("com.example.unrelated", SyntheticClassLoader("com.example.MainActivity")),
            ),
        )
    }
}
