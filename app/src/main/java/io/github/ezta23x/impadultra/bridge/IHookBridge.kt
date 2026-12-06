package io.github.ezta23x.impadultra.bridge

import androidx.annotation.Keep
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method

@Keep
interface IHookBridge {

    interface IMemberHookCallback {
        fun beforeHookedMember(param: IMemberHookParam)

        fun afterHookedMember(param: IMemberHookParam)
    }

    interface IMemberHookParam {
        val member: Member

        val thisObject: Any?

        val args: Array<Any?>

        var result: Any?

        var throwable: Throwable?

        var extra: Any?
    }

    interface MemberUnhookHandle {
        fun unhook()
    }

    fun hookMethod(member: Member, callback: IMemberHookCallback, priority: Int): MemberUnhookHandle

    fun isHooked(member: Member): Boolean = true

    fun deoptimize(executable: Executable): Boolean

    fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any?

    fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>)

    fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T
}
