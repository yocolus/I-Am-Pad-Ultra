package io.github.ezta23x.impadultra.zygisk

import android.util.Log
import androidx.annotation.Keep
import dalvik.system.DexFile
import io.github.ezta23x.impadultra.bridge.IHookBridge
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime dispatch engine for [ArtHookBridge].
 *
 * Stores the per-hook state (member, callbacks, backup method) and implements
 * the before/after callback dispatch contract that matches IHookBridge semantics.
 * Thread-safe: ConcurrentHashMap + CopyOnWriteArrayList.
 */
@Keep
internal object ArtHookBridgeRuntime {

    private const val TAG = "ArtHookBridgeRuntime"

    internal class PrioritizedCallback(
        val callback: IHookBridge.IMemberHookCallback,
        val priority: Int,
    )

    internal class HookEntry(
        val member: Member,
        val backupMethod: Method,
        @Suppress("unused")
        val dexFile: DexFile?,
    ) {
        val callbacks: CopyOnWriteArrayList<PrioritizedCallback> = CopyOnWriteArrayList()
    }

    internal class MutableHookParam(
        override val member: Member,
        override val thisObject: Any?,
        val mutableArgs: Array<Any?>,
    ) : IHookBridge.IMemberHookParam {
        override val args: Array<Any?> get() = mutableArgs
        private var resultValue: Any? = null
        private var throwableValue: Throwable? = null
        internal var resultSet: Boolean = false
        private val callbackExtras = IdentityHashMap<PrioritizedCallback, Any?>()
        private var activeCallback: PrioritizedCallback? = null

        override var result: Any?
            get() = resultValue
            set(value) {
                resultValue = value
                resultSet = true
                throwableValue = null
                earlyReturn = true
            }

        override var throwable: Throwable?
            get() = throwableValue
            set(value) {
                throwableValue = value
                resultValue = null
                resultSet = false
                earlyReturn = true
            }

        override var extra: Any?
            get() = activeCallback?.let { callbackExtras[it] }
            set(value) {
                activeCallback?.let { callbackExtras[it] = value }
            }

        internal var earlyReturn = false

        internal fun <T> withCallback(callback: PrioritizedCallback, block: () -> T): T {
            val previous = activeCallback
            activeCallback = callback
            return try {
                block()
            } finally {
                activeCallback = previous
            }
        }

        internal fun clearCallbackState() {
            activeCallback = null
            callbackExtras.clear()
        }

        internal data class State(
            val result: Any?,
            val throwable: Throwable?,
            val resultSet: Boolean,
            val earlyReturn: Boolean,
        )

        internal fun snapshot(): State = State(resultValue, throwableValue, resultSet, earlyReturn)

        internal fun restore(state: State) {
            resultValue = state.result
            throwableValue = state.throwable
            resultSet = state.resultSet
            earlyReturn = state.earlyReturn
        }

        internal fun resetAfterBeforeFailure() {
            resultValue = null
            throwableValue = null
            resultSet = false
            earlyReturn = false
        }
    }

    private val hooks: ConcurrentHashMap<Long, HookEntry> = ConcurrentHashMap()
    private val memberToHookId: ConcurrentHashMap<Member, Long> = ConcurrentHashMap()
    private val hookIdSeq: AtomicLong = AtomicLong(0L)
    private val activeDispatches: ThreadLocal<ArrayList<HookEntry>?> = ThreadLocal()

    internal val hookLock = Any()

    fun register(member: Member, backup: Method, dexFile: DexFile? = null): Long {
        val id = hookIdSeq.incrementAndGet()
        hooks[id] = HookEntry(member, backup, dexFile)
        memberToHookId[member] = id
        return id
    }

    fun unregister(hookId: Long) {
        val entry = hooks.remove(hookId) ?: return
        memberToHookId.remove(entry.member)
    }

    fun retire(hookId: Long) {
        val entry = hooks[hookId] ?: return
        memberToHookId.remove(entry.member, hookId)
    }

    fun addCallback(
        hookId: Long,
        callback: IHookBridge.IMemberHookCallback,
        priority: Int,
    ): PrioritizedCallback {
        val entry = requireNotNull(hooks[hookId]) {
            "$TAG: no entry for hookId=$hookId"
        }
        val pc = PrioritizedCallback(callback, priority)
        insertCallback(entry.callbacks, pc)
        return pc
    }

    fun removeCallback(hookId: Long, registration: PrioritizedCallback): Boolean =
        hooks[hookId]?.callbacks?.remove(registration) == true

    fun restoreCallback(hookId: Long, registration: PrioritizedCallback): Boolean {
        val entry = hooks[hookId] ?: return false
        insertCallback(entry.callbacks, registration)
        return true
    }

    private fun insertCallback(
        list: CopyOnWriteArrayList<PrioritizedCallback>,
        callback: PrioritizedCallback,
    ) {
        synchronized(list) {
            val idx = list.indexOfFirst { it.priority < callback.priority }
            if (idx == -1) {
                list.add(callback)
            } else {
                list.add(idx, callback)
            }
        }
    }

    fun getEntry(hookId: Long): HookEntry? = hooks[hookId]

    fun getHookId(member: Member): Long? = memberToHookId[member]

    @Keep
    @JvmStatic
    fun dispatch(hookId: Long, thisObj: Any?, args: Array<Any?>): Any? {
        val entry = hooks[hookId]
            ?: throw IllegalStateException("$TAG: no entry for hookId=$hookId")
        val dispatchStack = activeDispatches.get()
            ?: ArrayList<HookEntry>(4).also { activeDispatches.set(it) }
        dispatchStack.add(entry)
        try {
            val param = MutableHookParam(entry.member, thisObj, args)

            val executed = ArrayList<PrioritizedCallback>(entry.callbacks.size)
            while (!param.earlyReturn) {
                val pc = entry.callbacks.firstOrNull { candidate ->
                    executed.none { it === candidate }
                } ?: break
                executed.add(pc)
                try {
                    param.withCallback(pc) { pc.callback.beforeHookedMember(param) }
                } catch (t: Throwable) {
                    Log.e(TAG, "before callback failed for ${entry.member}", t)
                    param.resetAfterBeforeFailure()
                }
            }

            if (!param.earlyReturn) {
                try {
                    val backup = entry.backupMethod
                    backup.isAccessible = true
                    val invocationArgs = param.args
                    val result = when (entry.member) {
                        is Constructor<*> -> {
                            backup.invoke(thisObj, *invocationArgs)
                            null
                        }
                        is Method -> if (java.lang.reflect.Modifier.isStatic(entry.member.modifiers)) {
                            backup.invoke(null, *invocationArgs)
                        } else {
                            backup.invoke(thisObj, *invocationArgs)
                        }
                        else -> error("unsupported member: ${entry.member}")
                    }
                    param.result = result
                } catch (e: InvocationTargetException) {
                    param.throwable = e.targetException ?: e
                } catch (e: Throwable) {
                    param.throwable = e
                }
            }

            for (index in executed.size - 1 downTo 0) {
                val pc = executed[index]
                val beforeAfter = param.snapshot()
                try {
                    param.withCallback(pc) { pc.callback.afterHookedMember(param) }
                } catch (t: Throwable) {
                    Log.e(TAG, "after callback failed for ${entry.member}", t)
                    param.restore(beforeAfter)
                }
            }

            val finalThrowable = param.throwable
            var finalResult = param.result
            param.clearCallbackState()
            finalThrowable?.let { throw it }
            if (finalResult == null && entry.member is Method) {
                val retType = entry.member.returnType
                if (retType.isPrimitive && retType != Void.TYPE) {
                    Log.w(TAG, "Hook returned null for primitive return type ${retType.name} on ${entry.member}; substituting default")
                    finalResult = defaultPrimitiveValue(retType)
                }
            }
            return finalResult
        } finally {
            dispatchStack.removeAt(dispatchStack.size - 1)
            if (dispatchStack.isEmpty()) {
                activeDispatches.remove()
            }
        }
    }

    private fun defaultPrimitiveValue(retType: Class<*>): Any = when (retType) {
        java.lang.Boolean.TYPE -> java.lang.Boolean.FALSE
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        Character.TYPE -> '\u0000'
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> 0
    }

    private fun resolveBackupMethod(member: Member): Method? {
        val id = memberToHookId[member]
        if (id != null) {
            hooks[id]?.backupMethod?.let { return it }
        }
        val stack = activeDispatches.get()
        if (stack != null) {
            for (i in stack.size - 1 downTo 0) {
                val entry = stack[i]
                if (entry.member == member) {
                    return entry.backupMethod
                }
            }
        }
        return null
    }

    fun invokeOriginal(member: Member, thisObj: Any?, args: Array<Any?>): Any? {
        val backup: Method = resolveBackupMethod(member)
            ?: throw IllegalArgumentException(
                "$TAG: member is not hooked: $member",
            )
        backup.isAccessible = true
        return try {
            when (member) {
                is Method -> if (java.lang.reflect.Modifier.isStatic(member.modifiers)) {
                    backup.invoke(null, *args)
                } else {
                    backup.invoke(thisObj, *args)
                }
                is Constructor<*> -> {
                    backup.invoke(thisObj, *args)
                    null
                }
                else -> error("unsupported member: $member")
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
}
