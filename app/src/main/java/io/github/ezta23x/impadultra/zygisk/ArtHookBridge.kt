@file:Suppress("LocalVariableName")

package io.github.ezta23x.impadultra.zygisk

import android.os.Build
import android.util.Log
import androidx.annotation.Keep
import com.android.dx.DexMaker
import com.android.dx.FieldId
import com.android.dx.MethodId
import com.android.dx.TypeId
import dalvik.system.DexFile
import io.github.ezta23x.impadultra.bridge.IHookBridge
import io.github.ezta23x.impadultra.bridge.IHookBridge.IMemberHookCallback
import io.github.ezta23x.impadultra.bridge.IHookBridge.MemberUnhookHandle
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * IHookBridge implementation for Zygisk mode.
 */
@Keep
class ArtHookBridge : IHookBridge {

    override fun hookMethod(
        member: Member,
        callback: IMemberHookCallback,
        priority: Int,
    ): MemberUnhookHandle {
        require(member is Method || member is Constructor<*>) {
            "hookMethod: unsupported member type ${member::class.java}"
        }
        require(!Modifier.isAbstract(member.modifiers)) {
            "hookMethod: cannot hook abstract member $member"
        }
        require(!Modifier.isNative(member.modifiers)) {
            "hookMethod: cannot hook native member $member"
        }
        require(!Proxy.isProxyClass(member.declaringClass)) {
            "hookMethod: cannot hook proxy member $member"
        }
        require(!Modifier.isInterface(member.declaringClass.modifiers)) {
            "hookMethod: cannot hook interface member $member"
        }

        val existingHandle = synchronized(ArtHookBridgeRuntime.hookLock) {
            val existingId = ArtHookBridgeRuntime.getHookId(member)
                ?: return@synchronized null
            val registration = ArtHookBridgeRuntime.addCallback(existingId, callback, priority)
            ArtUnhookHandle(member, existingId, registration)
        }
        if (existingHandle != null) return existingHandle

        ensureStaticClassInitialized(member)

        val bridge = generateBridgePair(member)
        val (hookId, registration) = synchronized(ArtHookBridgeRuntime.hookLock) {
            val existingId = ArtHookBridgeRuntime.getHookId(member)
            val id = if (existingId != null) {
                existingId
            } else {
                val targetArt = nativeGetArtMethod(member)
                val backupArt = nativeGetArtMethod(bridge.backupMethod)
                val bridgeArt = nativeGetArtMethod(bridge.bridgeMethod)
                check(targetArt != 0L && backupArt != 0L && bridgeArt != 0L) {
                    "art_get_art_method returned 0 for $member"
                }

                val newId = ArtHookBridgeRuntime.register(member, bridge.backupMethod, bridge.dexFile)
                bridge.setHookId(newId)

                val rc = nativeHookMethod(targetArt, backupArt, bridgeArt, newId)
                if (rc != 0) {
                    ArtHookBridgeRuntime.unregister(newId)
                    error("art_hook_method failed (rc=$rc) for $member")
                }

                newId
            }
            id to ArtHookBridgeRuntime.addCallback(id, callback, priority)
        }

        return ArtUnhookHandle(member, hookId, registration)
    }

    override fun deoptimize(executable: Executable): Boolean {
        if (Modifier.isAbstract(executable.modifiers) ||
            Modifier.isNative(executable.modifiers) ||
            Proxy.isProxyClass(executable.declaringClass) ||
            Modifier.isInterface(executable.declaringClass.modifiers)
        ) {
            return false
        }
        // Do NOT force-initialize arbitrary caller classes (<clinit>) during deoptimize:
        // running host static initializers prematurely inside TinkerApplication.onBaseContextAttached
        // can abort the process before native libraries or Application context are ready.
        val targetArt = nativeGetArtMethod(executable)
        return if (targetArt == 0L) false else nativeDeoptimizeMethod(targetArt)
    }

    override fun isHooked(member: Member): Boolean =
        ArtHookBridgeRuntime.getHookId(member) != null

    override fun invokeOriginalMethod(method: Method, thisObject: Any?, args: Array<Any?>): Any? =
        ArtHookBridgeRuntime.invokeOriginal(method, thisObject, args)

    override fun <T> invokeOriginalConstructor(ctor: Constructor<T?>, thisObject: T, args: Array<Any?>) {
        ArtHookBridgeRuntime.invokeOriginal(ctor, thisObject, args)
    }

    override fun <T> newInstanceOrigin(constructor: Constructor<T?>, vararg args: Any?): T {
        if (ArtHookBridgeRuntime.getHookId(constructor) == null) {
            constructor.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            return try {
                constructor.newInstance(*args) as T
            } catch (e: InvocationTargetException) {
                throw e.targetException ?: e
            }
        }

        @Suppress("UNCHECKED_CAST")
        val instance = nativeAllocateInstance(constructor.declaringClass) as T
        val originArgs = arrayOf(*args)
        ArtHookBridgeRuntime.invokeOriginal(constructor, instance, originArgs)
        return instance
    }

    private data class BridgePair(
        val bridgeMethod: Method,
        val backupMethod: Method,
        val dexFile: DexFile,
        val setHookId: (Long) -> Unit,
    )

    @Suppress("PrivatePropertyName")
    private val OBJ = TypeId.OBJECT as TypeId<Any>
    @Suppress("PrivatePropertyName")
    private val OBJ_ARR = TypeId.get<Array<Any?>>("[Ljava/lang/Object;")
    @Suppress("PrivatePropertyName")
    private val PLONG = TypeId.LONG
    @Suppress("PrivatePropertyName")
    private val INT_TID = TypeId.INT

    private fun generateBridgePair(target: Executable): BridgePair {
        val targetParams: Array<Class<*>> = target.parameterTypes
        val targetReturn: Class<*> = when (target) {
            is Method         -> target.returnType
            is Constructor<*> -> void
            else              -> void
        }

        val suffix = java.lang.Long.toHexString(bridgeCounter.incrementAndGet())
        val fqn = "io.github.ezta23x.impadultra.zygisk.WkBr$suffix"
        val descriptor = "L${fqn.replace('.', '/')};"

        val dm = DexMaker()

        @Suppress("UNCHECKED_CAST")
        fun <T> tid(c: Class<T>): TypeId<T> = when (c) {
            int    -> TypeId.INT     as TypeId<T>
            long   -> TypeId.LONG    as TypeId<T>
            bool   -> TypeId.BOOLEAN as TypeId<T>
            byte   -> TypeId.BYTE    as TypeId<T>
            char   -> TypeId.CHAR    as TypeId<T>
            short  -> TypeId.SHORT   as TypeId<T>
            float  -> TypeId.FLOAT   as TypeId<T>
            double -> TypeId.DOUBLE  as TypeId<T>
            void   -> TypeId.VOID    as TypeId<T>
            else   -> TypeId.get(c)
        }

        val classId = TypeId.get<Any>(descriptor)
        dm.declare(classId, fqn, Modifier.PUBLIC, OBJ)

        val hookIdFld = classId.getField(PLONG, "hookId") as FieldId<Any, Long>
        dm.declare(hookIdFld, Modifier.PUBLIC or Modifier.STATIC, 0L)

        val rtFqn = ArtHookBridgeRuntime::class.java.name.replace('.', '/')
        val rtType = TypeId.get<Any>("L$rtFqn;")
        val dispatchMid = rtType.getMethod(OBJ, "dispatch", PLONG, OBJ, OBJ_ARR) as MethodId<Any, Any>

        val isStatic = target is Method && target.isStatic

        val dexParamClasses = Array(targetParams.size) { i ->
            if (targetParams[i].isPrimitive) targetParams[i] else Any::class.java
        }
        val dexReturnClass = when {
            targetReturn == Void.TYPE || targetReturn.isPrimitive -> targetReturn
            else -> Any::class.java
        }

        val allParamTids: Array<TypeId<*>> = Array(targetParams.size) { i ->
            tid(dexParamClasses[i])
        }
        val retTid = tid(dexReturnClass)

        data class BoxInfo(
            val wrapperTid: TypeId<*>,
            val valueOfMid: MethodId<*, *>,
            val unboxMid: MethodId<*, *>,
        )

        fun boxInfo(prim: Class<*>): BoxInfo? {
            if (!prim.isPrimitive || prim == void) return null
            @Suppress("UNCHECKED_CAST")
            val wrapperClass: Class<Any> = when (prim) {
                int     -> BInt
                long    -> BLong
                bool    -> BBool
                byte    -> BByte
                char    -> BChar
                short   -> BShort
                float   -> BFloat
                double  -> BDouble
                else    -> return null
            } as Class<Any>
            val unboxName = when (prim) {
                int     -> "intValue"
                long    -> "longValue"
                bool    -> "booleanValue"
                byte    -> "byteValue"
                char    -> "charValue"
                short   -> "shortValue"
                float   -> "floatValue"
                double  -> "doubleValue"
                else -> return null
            }
            val wTid = tid(wrapperClass)
            val primTid = tid(prim)
            @Suppress("UNCHECKED_CAST")
            return BoxInfo(
                wrapperTid = wTid,
                valueOfMid = wTid.getMethod(wTid, "valueOf", primTid),
                unboxMid   = wTid.getMethod(primTid, unboxName),
            )
        }

        @Suppress("UNCHECKED_CAST")
        fun declareBridgeOrBackup(name: String, isBackup: Boolean) {
            val mid = classId.getMethod(retTid, name, *allParamTids) as MethodId<Any, Any>
            val modifiers = Modifier.PUBLIC or if (isStatic) Modifier.STATIC else 0
            val code = dm.declare(mid, modifiers)

            if (isBackup) {
                val usoeTid = TypeId.get<UnsupportedOperationException>(
                    "Ljava/lang/UnsupportedOperationException;",
                )
                val strTid = TypeId.STRING
                val exLocal = code.newLocal(usoeTid)
                val msgLocal = code.newLocal(strTid)
                code.loadConstant(msgLocal, "backup not initialized")
                @Suppress("UNCHECKED_CAST")
                val usoeCtorMid = usoeTid.getConstructor(strTid) as MethodId<UnsupportedOperationException, Void>
                code.newInstance(exLocal, usoeCtorMid, msgLocal)
                code.throwValue(exLocal)
                return
            }

            val receiver = if (isStatic) null else code.getThis(classId)
            @Suppress("UNCHECKED_CAST")
            val parameterLocals = Array(targetParams.size) { i ->
                code.getParameter(i, allParamTids[i] as TypeId<Any>)
            }
            val parameterBoxInfos = Array(targetParams.size) { i ->
                boxInfo(targetParams[i])
            }
            val hookIdLocal = code.newLocal(PLONG)
            val selfLocal = code.newLocal(OBJ)
            val sizeLocal = code.newLocal(INT_TID)
            val argsLocal = code.newLocal(OBJ_ARR)
            val indexLocals = Array(targetParams.size) {
                code.newLocal(INT_TID)
            }
            @Suppress("UNCHECKED_CAST")
            val argumentLocals = Array(targetParams.size) { i ->
                val argumentType = parameterBoxInfos[i]?.wrapperTid ?: OBJ
                code.newLocal(argumentType as TypeId<Any>)
            }
            val rawResultLocal = code.newLocal(OBJ)
            val returnBoxInfo = boxInfo(targetReturn)
            @Suppress("UNCHECKED_CAST")
            val returnWrapperLocal = returnBoxInfo?.let {
                code.newLocal(it.wrapperTid as TypeId<Any>)
            }
            @Suppress("UNCHECKED_CAST")
            val primitiveResultLocal = returnBoxInfo?.let {
                code.newLocal(tid(targetReturn) as TypeId<Any>)
            }

            code.sget(hookIdFld, hookIdLocal)

            if (receiver == null) {
                @Suppress("UNCHECKED_CAST")
                code.loadConstant(selfLocal as com.android.dx.Local<Nothing?>, null)
            } else {
                code.cast(selfLocal, receiver)
            }

            code.loadConstant(sizeLocal, targetParams.size)
            code.newArray(argsLocal, sizeLocal)

            for (i in targetParams.indices) {
                val paramLocal = parameterLocals[i]
                val idxLocal = indexLocals[i]
                val argumentLocal = argumentLocals[i]
                code.loadConstant(idxLocal, i)

                val bi = parameterBoxInfos[i]
                if (bi != null) {
                    @Suppress("UNCHECKED_CAST")
                    code.invokeStatic(
                        bi.valueOfMid as MethodId<Any, Any>,
                        argumentLocal,
                        paramLocal,
                    )
                } else {
                    code.cast(argumentLocal, paramLocal)
                }
                code.aput(argsLocal, idxLocal, argumentLocal)
            }

            code.invokeStatic(dispatchMid, rawResultLocal, hookIdLocal, selfLocal, argsLocal)

            when {
                targetReturn == void -> code.returnVoid()

                targetReturn.isPrimitive -> {
                    val bi = checkNotNull(returnBoxInfo)
                    val wLocal = checkNotNull(returnWrapperLocal)
                    val primLocal = checkNotNull(primitiveResultLocal)
                    code.cast(wLocal, rawResultLocal)
                    @Suppress("UNCHECKED_CAST")
                    code.invokeVirtual(
                        bi.unboxMid as MethodId<Any, Any>,
                        primLocal,
                        wLocal,
                    )
                    code.returnValue(primLocal)
                }

                else -> code.returnValue(rawResultLocal)
            }
        }

        declareBridgeOrBackup("bridge", isBackup = false)
        declareBridgeOrBackup("backup", isBackup = true)

        val dexBytes = dm.generate()
        val parentLoader = ArtHookBridge::class.java.classLoader
            ?: ClassLoader.getSystemClassLoader()
        val dexCtor3 = DexFile::class.java.declaredConstructors
            .firstOrNull { ctor ->
                ctor.parameterCount == 3 &&
                    ctor.parameterTypes[0] == Array<ByteBuffer>::class.java
            }
        val dexFile = if (dexCtor3 != null) {
            dexCtor3.isAccessible = true
            dexCtor3.newInstance(
                arrayOf(ByteBuffer.wrap(dexBytes)),
                parentLoader,
                null,
            ) as DexFile
        } else {
            val dexCtor1 = DexFile::class.java.declaredConstructors
                .firstOrNull { ctor ->
                    ctor.parameterCount == 1 &&
                        ctor.parameterTypes[0] == Array<ByteBuffer>::class.java
                }
                ?: error("DexFile(ByteBuffer[], ...) constructor not found")
            dexCtor1.isAccessible = true
            dexCtor1.newInstance(arrayOf(ByteBuffer.wrap(dexBytes)) as Any) as DexFile
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            check(nativeTrustDexFile(dexFile)) { "failed to trust generated hook dex" }
        }
        @Suppress("DEPRECATION")
        val genClass = dexFile.loadClass(fqn, parentLoader)

        val reflectParams: Array<Class<*>> = dexParamClasses
        val bridgeMethod = genClass.getDeclaredMethod("bridge", *reflectParams)
        val backupMethod = genClass.getDeclaredMethod("backup", *reflectParams)
        bridgeMethod.isAccessible = true
        backupMethod.isAccessible = true

        val hookIdStaticFld: Field = genClass.getDeclaredField("hookId").also { it.isAccessible = true }

        return BridgePair(
            bridgeMethod = bridgeMethod,
            backupMethod = backupMethod,
            dexFile = dexFile,
            setHookId = { id -> hookIdStaticFld.setLong(null, id) },
        )
    }

    companion object {
        private const val TAG = "ArtHookBridge"
        private val bridgeCounter = AtomicLong(0L)

        internal fun ensureStaticClassInitialized(member: Member): Boolean {
            if (!Modifier.isStatic(member.modifiers)) {
                return true
            }
            return runCatching {
                val declaringClass = member.declaringClass
                Class.forName(declaringClass.name, true, declaringClass.classLoader)
                true
            }.getOrElse { t ->
                runCatching {
                    Log.w(TAG, "ensureStaticClassInitialized failed for $member: ${t.message}")
                }
                false
            }
        }

        @JvmStatic private external fun nativeGetArtMethod(executable: Executable): Long
        @JvmStatic private external fun nativeHookMethod(
            targetArt: Long, backupArt: Long, bridgeArt: Long, hookId: Long,
        ): Int
        @JvmStatic private external fun nativeUnhookMethod(targetArt: Long, backupArt: Long): Int
        @JvmStatic private external fun nativeTrustDexFile(dexFile: DexFile): Boolean
        @JvmStatic private external fun nativeAllocateInstance(clazz: Class<*>): Any
        @JvmStatic private external fun nativeDeoptimizeMethod(targetArt: Long): Boolean
    }

    private inner class ArtUnhookHandle(
        private val member: Member,
        private val hookId: Long,
        private val registration: ArtHookBridgeRuntime.PrioritizedCallback,
    ) : MemberUnhookHandle {

        @Volatile private var active = true

        override fun unhook() {
            synchronized(ArtHookBridgeRuntime.hookLock) {
                if (!active) return
                if (!ArtHookBridgeRuntime.removeCallback(hookId, registration)) {
                    active = false
                    return
                }
                val entry = ArtHookBridgeRuntime.getEntry(hookId)
                if (entry == null || entry.callbacks.isNotEmpty()) {
                    active = false
                    return
                }

                val targetArt = nativeGetArtMethod(member as Executable)
                val backupArt = nativeGetArtMethod(entry.backupMethod)
                if (targetArt == 0L || backupArt == 0L ||
                    nativeUnhookMethod(targetArt, backupArt) != 0
                ) {
                    if (!ArtHookBridgeRuntime.restoreCallback(hookId, registration)) {
                        active = false
                        Log.e(TAG, "failed to unhook $member; callback restoration also failed")
                    } else {
                        Log.e(TAG, "failed to unhook $member; callback restored for retry")
                    }
                    return
                }
                ArtHookBridgeRuntime.retire(hookId)
                active = false
            }
        }
    }
}
