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
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        private const val MAX_DIAG_LOG_BYTES = 16 * 1024L
        private const val KEEP_DIAG_LOG_BYTES = 8 * 1024
        private val diagLock = Any()
        private val diagDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    private var diagLogFile: File? = null

    @Volatile
    private var diagProcessName: String = ""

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
                    val tmp = File(file.parentFile, "${file.name}.${android.os.Process.myPid()}.$tid.tmp")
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
        }
    }

    override fun getApiVersion(): Int = XposedInterface.API_101

    override fun getFrameworkName(): String = "Zygisk"

    override fun getFrameworkVersion(): String = "v1"

    override fun getFrameworkVersionCode(): Long = 1

    override fun getFrameworkProperties(): Long = 0

    override fun hook(executable: Executable): XposedInterface.HookBuilder =
        EmbeddedHookBuilder(bridge, executable)

    override fun hookClassInitializer(clazz: Class<*>): XposedInterface.HookBuilder {
        val clinit: Method = clazz.getDeclaredMethod("<clinit>")
        return EmbeddedHookBuilder(bridge, clinit)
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
}

private class EmbeddedHookBuilder(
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
        val handle = bridge.hookMethod(
            executable,
            object : IHookBridge.IMemberHookCallback {
                override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                    val chain = EmbeddedChain(bridge, executable, param)
                    try {
                        val result: Any? = hooker.intercept(chain)
                        param.result = result
                        param.extra = chain
                    } catch (t: Throwable) {
                        if (!protective || t === chain.lastOriginalThrowable) {
                            param.throwable = t
                            return
                        }
                        runCatching { Log.e("EmbeddedHook", "Protective hook caught exception in $executable", t) }
                        if (!chain.proceeded) {
                            try {
                                param.result = chain.proceed()
                            } catch (origError: Throwable) {
                                param.throwable = origError
                            }
                        }
                    }
                }

                override fun afterHookedMember(param: IHookBridge.IMemberHookParam) = Unit
            },
            priority,
        )
        return EmbeddedHookHandle(executable, handle)
    }
}

private class EmbeddedChain(
    private val bridge: IHookBridge,
    private val executable: Executable,
    private val param: IHookBridge.IMemberHookParam,
) : XposedInterface.Chain {

    var proceeded: Boolean = false
        private set

    var lastOriginalThrowable: Throwable? = null
        private set

    override fun getExecutable(): Executable = executable

    override fun getThisObject(): Any? = param.thisObject

    @Suppress("UNCHECKED_CAST")
    override fun getArgs(): List<Any> = param.args.asList() as List<Any>

    override fun getArg(i: Int): Any? = param.args[i]

    override fun proceed(): Any? {
        proceeded = true
        val res = invokeOriginal(param.thisObject, param.args)
        param.result = res
        return res
    }

    override fun proceed(p0: Array<Any>): Any? {
        proceeded = true
        @Suppress("UNCHECKED_CAST")
        val res = invokeOriginal(param.thisObject, p0 as Array<Any?>)
        param.result = res
        return res
    }

    override fun proceedWith(p0: Any): Any? {
        proceeded = true
        val res = invokeOriginal(p0, param.args)
        param.result = res
        return res
    }

    override fun proceedWith(p0: Any, p1: Array<Any>): Any? {
        proceeded = true
        @Suppress("UNCHECKED_CAST")
        val res = invokeOriginal(p0, p1 as Array<Any?>)
        param.result = res
        return res
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeOriginal(thisObject: Any?, args: Array<Any?>): Any? = try {
        when (executable) {
            is Method -> bridge.invokeOriginalMethod(executable, thisObject, args)
            is Constructor<*> -> {
                bridge.invokeOriginalConstructor(executable as Constructor<Any?>, thisObject, args)
                null
            }
            else -> error("unsupported executable: $executable")
        }
    } catch (t: Throwable) {
        lastOriginalThrowable = t
        throw t
    }
}

private class EmbeddedHookHandle(
    private val executable: Executable,
    private val handle: IHookBridge.MemberUnhookHandle,
) : XposedInterface.HookHandle {

    override fun getExecutable(): Executable = executable

    override fun unhook() {
        handle.unhook()
    }
}

private class EmbeddedMethodInvoker(
    private val bridge: IHookBridge,
    private val method: Method,
) : XposedInterface.Invoker<EmbeddedMethodInvoker, Method> {

    override fun setType(p0: XposedInterface.Invoker.Type): EmbeddedMethodInvoker = this

    override fun invoke(p0: Any, vararg p1: Any): Any? {
        @Suppress("UNCHECKED_CAST")
        val arr = p1 as Array<Any?>
        return bridge.invokeOriginalMethod(method, p0, arr)
    }

    override fun invokeSpecial(p0: Any, vararg p1: Any): Any? {
        @Suppress("UNCHECKED_CAST")
        val arr = p1 as Array<Any?>
        return bridge.invokeOriginalMethod(method, p0, arr)
    }
}

private class EmbeddedCtorInvoker(
    private val bridge: IHookBridge,
    private val constructor: Constructor<*>,
) : XposedInterface.CtorInvoker<Any> {

    override fun setType(p0: XposedInterface.Invoker.Type): XposedInterface.CtorInvoker<Any> = this

    @Suppress("UNCHECKED_CAST")
    override fun invoke(p0: Any, vararg p1: Any): Any? {
        val arr = p1 as Array<Any?>
        bridge.invokeOriginalConstructor(constructor as Constructor<Any?>, p0, arr)
        return null
    }

    @Suppress("UNCHECKED_CAST")
    override fun invokeSpecial(p0: Any, vararg p1: Any): Any? {
        val arr = p1 as Array<Any?>
        bridge.invokeOriginalConstructor(constructor as Constructor<Any?>, p0, arr)
        return null
    }

    @Suppress("UNCHECKED_CAST")
    override fun newInstance(vararg p0: Any): Any {
        return bridge.newInstanceOrigin(constructor as Constructor<Any?>, *p0)
    }

    @Suppress("UNCHECKED_CAST")
    override fun <U : Any> newInstanceSpecial(p0: Class<U>, vararg p1: Any): U {
        return p0.cast(bridge.newInstanceOrigin(constructor as Constructor<Any?>, *p1))!!
    }
}
