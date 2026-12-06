package io.github.ezta23x.impadultra.hook

import io.github.ezta23x.impadultra.HookEntrance
import io.github.ezta23x.impadultra.bridge.IHookBridge
import io.github.ezta23x.impadultra.zygisk.EmbeddedXposedInterface
import io.github.libxposed.api.XposedInterfaceWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method

class WeWorkHookerTest {

    private class SyntheticBooleanClassLoader(
        private val classes: Map<String, List<String>>,
    ) : ClassLoader(null) {
        override fun findClass(name: String): Class<*> {
            val methods = classes[name] ?: throw ClassNotFoundException(name)
            val bytes = booleanClassBytes(name, methods)
            return defineClass(name, bytes, 0, bytes.size)
        }

        private fun booleanClassBytes(binaryName: String, methodNames: List<String>): ByteArray {
            val internalName = binaryName.replace('.', '/')
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { dos ->
                dos.writeInt(0xCAFEBABE.toInt())
                dos.writeShort(0) // minor
                dos.writeShort(52) // major (Java 8)
                dos.writeShort(7 + methodNames.size) // constant_pool_count
                dos.writeByte(7) // #1 Class this
                dos.writeShort(2)
                dos.writeByte(1) // #2 Utf8 internalName
                dos.writeUTF(internalName)
                dos.writeByte(7) // #3 Class super
                dos.writeShort(4)
                dos.writeByte(1) // #4 Utf8 java/lang/Object
                dos.writeUTF("java/lang/Object")
                dos.writeByte(1) // #5 Utf8 ()Z
                dos.writeUTF("()Z")
                dos.writeByte(1) // #6 Utf8 Code
                dos.writeUTF("Code")
                for (methodName in methodNames) {
                    dos.writeByte(1) // #(7 + i) Utf8 methodName
                    dos.writeUTF(methodName)
                }

                dos.writeShort(0x0021) // public super
                dos.writeShort(1) // this_class
                dos.writeShort(3) // super_class
                dos.writeShort(0) // interfaces_count
                dos.writeShort(0) // fields_count
                dos.writeShort(methodNames.size) // methods_count
                for (i in methodNames.indices) {
                    dos.writeShort(0x0001) // public
                    dos.writeShort(7 + i) // name_index
                    dos.writeShort(5) // descriptor_index ()Z
                    dos.writeShort(1) // attributes_count
                    dos.writeShort(6) // attribute_name_index (Code)
                    dos.writeInt(14) // attribute_length
                    dos.writeShort(1) // max_stack
                    dos.writeShort(1) // max_locals
                    dos.writeInt(2) // code_length
                    dos.writeByte(0x03) // iconst_0
                    dos.writeByte(0xAC) // ireturn
                    dos.writeShort(0) // exception_table_length
                    dos.writeShort(0) // attributes_count
                }
                dos.writeShort(0) // class attributes_count
            }
            return out.toByteArray()
        }
    }

    private class SelectiveFailingHookBridge(
        private val failMethodName: String,
    ) : IHookBridge {
        val hookedNames = mutableListOf<String>()

        override fun hookMethod(
            member: Member,
            callback: IHookBridge.IMemberHookCallback,
            priority: Int,
        ): IHookBridge.MemberUnhookHandle {
            if (member.name == failMethodName) {
                throw RuntimeException("simulated ART reject for ${member.name}")
            }
            hookedNames.add("${member.declaringClass.name}.${member.name}")
            return object : IHookBridge.MemberUnhookHandle {
                override fun unhook() = Unit
            }
        }

        override fun deoptimize(executable: Executable): Boolean = false

        override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? = null

        override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) = Unit

        override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
            throw UnsupportedOperationException()
        }
    }

    @Test
    fun hookServiceImpl_isolatesPerMethodFailureAndContinuesHookingRemainingTargets() {
        val bridge = SelectiveFailingHookBridge(failMethodName = "isAndroidPad")
        val embedded = EmbeddedXposedInterface(bridge)
        val module = HookEntrance()
        (module as XposedInterfaceWrapper).attachFramework(embedded)

        val classLoader = SyntheticBooleanClassLoader(
            mapOf(
                "com.tencent.weworklocal.foundation.impl.WeworkServiceImpl" to listOf(
                    "isAndroidPad",
                    "isAndroidPadV2",
                    "isPad",
                ),
                "com.tencent.weworklocal.foundation.logic.Application" to listOf(
                    "isPad",
                ),
            ),
        )

        val hookedCount = WeWorkHooker.hookServiceImpl(module, classLoader, includeIsPad = true)
        assertEquals(3, hookedCount)
        assertEquals(3, bridge.hookedNames.size)
        assertTrue(bridge.hookedNames.contains("com.tencent.weworklocal.foundation.impl.WeworkServiceImpl.isAndroidPadV2"))
        assertTrue(bridge.hookedNames.contains("com.tencent.weworklocal.foundation.impl.WeworkServiceImpl.isPad"))
        assertTrue(bridge.hookedNames.contains("com.tencent.weworklocal.foundation.logic.Application.isPad"))
    }
}
