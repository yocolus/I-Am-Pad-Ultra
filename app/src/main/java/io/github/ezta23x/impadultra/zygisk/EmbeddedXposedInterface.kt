package io.github.ezta23x.impadultra.zygisk

import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.Keep
import io.github.ezta23x.impadultra.bridge.IHookBridge
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * libxposed 101 [XposedInterface] implementation backed by the Zygisk [IHookBridge].
 * Fixed nullable returns for static/void invocations and honors [XposedInterface.ExceptionMode.PROTECTIVE].
 */
@Keep
class EmbeddedXposedInterface(
    private val bridge: IHookBridge,
) : XposedInterface {

    companion object {
        internal const val DIAG_LOG_FILE_NAME = ".oat_profile_log"
        internal const val DIAG_LOG_LOCK_FILE_NAME = ".oat_profile_log.lock"
        private const val MAX_DIAG_LOG_BYTES = 16 * 1024L
        private const val KEEP_DIAG_LOG_BYTES = 8 * 1024
        private val diagLock = Any()
        private val diagDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    private var diagLogFile: File? = null

    @Volatile
    private var diagProcessName: String = ""

    private val memberHooks = ConcurrentHashMap<Executable, EmbeddedMemberHooks>()

    internal fun attachDiagLogDir(dataDir: String?, processName: String?) {
        diagProcessName = processName.orEmpty()
        val root = dataDir?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            val codeCache = File(root, "code_cache")
            if (!codeCache.exists()) {
                codeCache.mkdirs()
            }
            if (codeCache.isDirectory) {
                diagLogFile = File(codeCache, DIAG_LOG_FILE_NAME)
            }
        }
    }

    internal fun recordDiagLine(priority: Int, tag: String?, message: String) {
        if (priority < Log.INFO) return
        val file = diagLogFile ?: return
        runCatching {
            val level = when (priority) {
                Log.INFO -> 'I'
                Log.WARN -> 'W'
                Log.ERROR -> 'E'
                Log.ASSERT -> 'A'
                else -> 'I'
            }
            val cleanMsg = message.replace('\r', ' ').replace('\n', ' ').take(400)
            val proc = diagProcessName.ifBlank { "?" }
            val resolvedTag = tag ?: getFrameworkName()
            synchronized(diagLock) {
                val ts = diagDateFormat.format(Date())
                val line = "$ts $level ${android.os.Process.myPid()}/$proc $resolvedTag: $cleanMsg\n"
                val parentDir = file.parentFile
                if (parentDir != null && !parentDir.exists()) {
                    parentDir.mkdirs()
                }
                val writeBody = {
                    if (file.isFile && file.length() > MAX_DIAG_LOG_BYTES) {
                        val bytes = file.readBytes()
                        val start = (bytes.size - KEEP_DIAG_LOG_BYTES).coerceAtLeast(0)
                        var cut = start
                        while (cut < bytes.size && bytes[cut] != '\n'.code.toByte()) {
                            cut++
                        }
                        val trimmed = if (cut + 1 < bytes.size) {
                            bytes.copyOfRange(cut + 1, bytes.size)
                        } else {
                            ByteArray(0)
                        }
                        @Suppress("DEPRECATION")
                        val tid = Thread.currentThread().id
                        val tmp = File(parentDir, "${file.name}.${android.os.Process.myPid()}.$tid.tmp")
                        try {
                            FileOutputStream(tmp, false).use { out ->
                                out.write(trimmed)
                                out.write(line.toByteArray(Charsets.UTF_8))
                            }
                            if (!tmp.renameTo(file)) {
                                FileOutputStream(file, false).use { out ->
                                    out.write(trimmed)
                                    out.write(line.toByteArray(Charsets.UTF_8))
                                }
                            }
                        } finally {
                            if (tmp.exists()) {
                                tmp.delete()
                            }
                        }
                    } else {
                        FileOutputStream(file, true).use { out ->
                            out.write(line.toByteArray(Charsets.UTF_8))
                        }
                    }
                }
                val lockFile = parentDir?.let { File(it, DIAG_LOG_LOCK_FILE_NAME) }
                val raf = lockFile?.let { runCatching { RandomAccessFile(it, "rw") }.getOrNull() }
                val fileLock = raf?.let { runCatching { it.channel.lock() }.getOrNull() }
                try {
                    writeBody()
                } finally {
                    runCatching { fileLock?.release() }
                    runCatching { raf?.close() }
                }
            }
        }
    }

    override fun getApiVersion(): Int = XposedInterface.API_101

    override fun getFrameworkName(): String = "Zygisk"

    override fun getFrameworkVersion(): String = "v1"

    override fun getFrameworkVersionCode(): Long = 1

    override fun getFrameworkProperties(): Long = 0

    override fun hook(executable: Executable): XposedInterface.HookBuilder =
        EmbeddedHookBuilder(this, bridge, executable)

    override fun hookClassInitializer(clazz: Class<*>): XposedInterface.HookBuilder {
        throw UnsupportedOperationException("embedded: hookClassInitializer (<clinit>) is not supported")
    }

    override fun deoptimize(executable: Executable): Boolean = bridge.deoptimize(executable)

    override fun getInvoker(method: Method): XposedInterface.Invoker<*, Method> =
        EmbeddedMethodInvoker(bridge, method)

    @Suppress("UNCHECKED_CAST")
    override fun <T> getInvoker(constructor: Constructor<T>): XposedInterface.CtorInvoker<T> =
        EmbeddedCtorInvoker(bridge, constructor) as XposedInterface.CtorInvoker<T>

    override fun log(p0: Int, p1: String?, p2: String) {
        runCatching { Log.println(p0, p1 ?: getFrameworkName(), p2) }
        recordDiagLine(p0, p1, p2)
    }

    override fun log(p0: Int, p1: String?, p2: String, p3: Throwable?) {
        val text = p2 + (if (p3 == null) "" else "\n" + p3.stackTraceToString())
        runCatching { Log.println(p0, p1 ?: getFrameworkName(), text) }
        val shortErr = if (p3 == null) p2 else "$p2 (${p3.javaClass.simpleName}: ${p3.message})"
        recordDiagLine(p0, p1, shortErr)
    }

    override fun getModuleApplicationInfo(): ApplicationInfo =
        error("embedded: no module application info")

    override fun getRemotePreferences(p0: String): SharedPreferences {
        throw UnsupportedOperationException("embedded: no remote preferences")
    }

    override fun listRemoteFiles(): Array<String> = emptyArray()

    override fun openRemoteFile(p0: String): ParcelFileDescriptor {
        throw java.io.FileNotFoundException("embedded: no remote file $p0")
    }

    private class RegisteredHooker(
        val hooker: XposedInterface.Hooker,
        val priority: Int,
        val protective: Boolean,
    )

    private inner class EmbeddedMemberHooks(
        val executable: Executable,
    ) {
        private val entries = CopyOnWriteArrayList<RegisteredHooker>()

        @Volatile
        private var bridgeHandle: IHookBridge.MemberUnhookHandle? = null

        fun register(entry: RegisteredHooker): XposedInterface.HookHandle {
            synchronized(this) {
                val idx = entries.indexOfFirst { it.priority < entry.priority }
                if (idx < 0) {
                    entries.add(entry)
                } else {
                    entries.add(idx, entry)
                }
                if (bridgeHandle == null) {
                    try {
                        bridgeHandle = bridge.hookMethod(
                            executable,
                            object : IHookBridge.IMemberHookCallback {
                                override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                                    val snapshot = entries.toTypedArray()
                                    if (snapshot.isEmpty()) return
                                    try {
                                        param.result = dispatchAt(snapshot, 0, param.thisObject, param.args)
                                    } catch (t: Throwable) {
                                        param.throwable = t
                                    }
                                }

                                override fun afterHookedMember(param: IHookBridge.IMemberHookParam) = Unit
                            },
                            priority = 0,
                        )
                    } catch (t: Throwable) {
                        entries.remove(entry)
                        throw t
                    }
                }
            }
            return object : XposedInterface.HookHandle {
                override fun getExecutable(): Executable = executable
                override fun unhook() {
                    unregister(entry)
                }
            }
        }

        private fun unregister(entry: RegisteredHooker) {
            var toUnhook: IHookBridge.MemberUnhookHandle? = null
            synchronized(this) {
                entries.remove(entry)
                if (entries.isEmpty()) {
                    toUnhook = bridgeHandle
                    bridgeHandle = null
                    memberHooks.remove(executable, this)
                }
            }
            toUnhook?.unhook()
        }

        @Suppress("UNCHECKED_CAST")
        private fun dispatchAt(
            snapshot: Array<RegisteredHooker>,
            index: Int,
            thisObj: Any?,
            args: Array<Any?>,
        ): Any? {
            if (index >= snapshot.size) {
                return when (executable) {
                    is Method -> bridge.invokeOriginalMethod(executable, thisObj, args)
                    is Constructor<*> -> {
                        bridge.invokeOriginalConstructor(executable as Constructor<Any?>, thisObj, args)
                        null
                    }
                    else -> error("unsupported executable: $executable")
                }
            }

            val reg = snapshot[index]
            val chain = EmbeddedChain(executable, thisObj, args) { nextThis, nextArgs ->
                dispatchAt(snapshot, index + 1, nextThis, nextArgs)
            }
            return try {
                reg.hooker.intercept(chain)
            } catch (t: Throwable) {
                if (!reg.protective || t === chain.lastDownstreamThrowable) {
                    throw t
                }
                runCatching { Log.e("EmbeddedHook", "Protective hook caught exception in $executable", t) }
                if (!chain.proceeded) {
                    chain.proceed()
                } else {
                    chain.lastDownstreamThrowable?.let { throw it }
                    chain.lastDownstreamResult
                }
            }
        }
    }

    internal fun registerHooker(
        executable: Executable,
        priority: Int,
        protective: Boolean,
        hooker: XposedInterface.Hooker,
    ): XposedInterface.HookHandle {
        while (true) {
            val holder = memberHooks.computeIfAbsent(executable) { EmbeddedMemberHooks(it) }
            val entry = RegisteredHooker(hooker, priority, protective)
            val handle = holder.register(entry)
            if (memberHooks[executable] === holder) {
                return handle
            }
            handle.unhook()
        }
    }
}

private class EmbeddedHookBuilder(
    private val xposed: EmbeddedXposedInterface,
    private val bridge: IHookBridge,
    private val executable: Executable,
) : XposedInterface.HookBuilder {

    private var priority = 0
    private var exceptionMode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.DEFAULT

    override fun setPriority(priority: Int): XposedInterface.HookBuilder {
        this.priority = priority
        return this
    }

    override fun setExceptionMode(error: XposedInterface.ExceptionMode): XposedInterface.HookBuilder {
        this.exceptionMode = error
        return this
    }

    override fun intercept(hooker: XposedInterface.Hooker): XposedInterface.HookHandle {
        val protective = exceptionMode == XposedInterface.ExceptionMode.PROTECTIVE
        return xposed.registerHooker(executable, priority, protective, hooker)
    }
}

private class EmbeddedChain(
    private val executable: Executable,
    private val thisObj: Any?,
    private val argsArray: Array<Any?>,
    private val nextStep: (Any?, Array<Any?>) -> Any?,
) : XposedInterface.Chain {

    var proceeded: Boolean = false
        private set

    var lastDownstreamResult: Any? = null
        private set

    var lastDownstreamThrowable: Throwable? = null
        private set

    override fun getExecutable(): Executable = executable

    override fun getThisObject(): Any? = thisObj

    @Suppress("UNCHECKED_CAST")
    override fun getArgs(): List<Any> = argsArray.asList() as List<Any>

    override fun getArg(i: Int): Any? = argsArray[i]

    override fun proceed(): Any? = invokeNext(thisObj, argsArray)

    @Suppress("UNCHECKED_CAST")
    override fun proceed(p0: Array<Any>): Any? = invokeNext(thisObj, p0 as Array<Any?>)

    override fun proceedWith(p0: Any): Any? = invokeNext(p0, argsArray)

    @Suppress("UNCHECKED_CAST")
    override fun proceedWith(p0: Any, p1: Array<Any>): Any? = invokeNext(p0, p1 as Array<Any?>)

    private fun invokeNext(targetThis: Any?, targetArgs: Array<Any?>): Any? {
        proceeded = true
        lastDownstreamThrowable = null
        return try {
            val res = nextStep(targetThis, targetArgs)
            lastDownstreamResult = res
            res
        } catch (t: Throwable) {
            lastDownstreamThrowable = t
            throw t
        }
    }
}

private class EmbeddedMethodInvoker(
    private val bridge: IHookBridge,
    private val method: Method,
) : XposedInterface.Invoker<EmbeddedMethodInvoker, Method> {

    override fun setType(p0: XposedInterface.Invoker.Type): EmbeddedMethodInvoker = this

    override fun invoke(p0: Any?, vararg p1: Any?): Any? =
        invokeInternal(p0, arrayOf(*p1))

    override fun invokeSpecial(p0: Any, vararg p1: Any?): Any? =
        invokeInternal(p0, arrayOf(*p1))

    private fun invokeInternal(thisObject: Any?, args: Array<Any?>): Any? {
        if (bridge.isHooked(method)) {
            return bridge.invokeOriginalMethod(method, thisObject, args)
        }
        method.isAccessible = true
        return try {
            if (Modifier.isStatic(method.modifiers)) {
                method.invoke(null, *args)
            } else {
                method.invoke(thisObject, *args)
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
}

private class EmbeddedCtorInvoker(
    private val bridge: IHookBridge,
    private val constructor: Constructor<*>,
) : XposedInterface.CtorInvoker<Any> {

    override fun setType(p0: XposedInterface.Invoker.Type): XposedInterface.CtorInvoker<Any> = this

    @Suppress("UNCHECKED_CAST")
    override fun invoke(p0: Any?, vararg p1: Any?): Any? {
        val receiver = requireNotNull(p0) { "constructor receiver must not be null" }
        if (!bridge.isHooked(constructor)) {
            throw UnsupportedOperationException(
                "embedded: cannot invoke unhooked constructor on existing instance: $constructor",
            )
        }
        bridge.invokeOriginalConstructor(constructor as Constructor<Any?>, receiver, arrayOf(*p1))
        return null
    }

    @Suppress("UNCHECKED_CAST")
    override fun invokeSpecial(p0: Any, vararg p1: Any?): Any? {
        if (!bridge.isHooked(constructor)) {
            throw UnsupportedOperationException(
                "embedded: cannot invoke unhooked constructor on existing instance: $constructor",
            )
        }
        bridge.invokeOriginalConstructor(constructor as Constructor<Any?>, p0, arrayOf(*p1))
        return null
    }

    @Suppress("UNCHECKED_CAST")
    override fun newInstance(vararg p0: Any?): Any {
        if (!bridge.isHooked(constructor)) {
            constructor.isAccessible = true
            return try {
                constructor.newInstance(*p0)!!
            } catch (e: InvocationTargetException) {
                throw e.targetException ?: e
            }
        }
        return bridge.newInstanceOrigin(constructor as Constructor<Any?>, *p0)!!
    }

    override fun <U : Any> newInstanceSpecial(p0: Class<U>, vararg p1: Any?): U {
        return p0.cast(newInstance(*p1))!!
    }
}
