package io.github.ezta23x.impadultra.core

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import com.highcapable.kavaref.extension.toClassOrNull
import io.github.ezta23x.impadultra.BuildConfig
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

private val IGNORED_AUX_PROCESS_PREFIXES = listOf(
    "gpu_process",
    "dex2oat",
    "dexopt",
    "heap_analysis",
    "sandboxed_process",
    "privileged_process",
    "xweb_sandboxed_process",
    "xweb_privileged_process",
    "normal_render_proc",
    "crash",
    "backtrace",
    "isolated_process",
)

internal fun isIgnoredAuxProcess(processName: String?): Boolean {
    if (processName.isNullOrBlank() || !processName.contains(':')) return false
    val suffix = processName.substringAfter(':').lowercase(Locale.ROOT)
    return IGNORED_AUX_PROCESS_PREFIXES.any { suffix.startsWith(it) }
}

internal fun findMethodInHierarchy(
    clazz: Class<*>?,
    name: String,
    paramTypes: Array<Class<*>>? = null,
    allowStatic: Boolean = false,
): Method? {
    var current: Class<*>? = clazz
    while (current != null && current != Any::class.java) {
        val match = runCatching {
            current.declaredMethods.firstOrNull { method ->
                method.name == name &&
                    !Modifier.isAbstract(method.modifiers) &&
                    (allowStatic || !Modifier.isStatic(method.modifiers)) &&
                    !method.isSynthetic &&
                    !method.isBridge &&
                    (paramTypes == null || method.parameterTypes.contentEquals(paramTypes))
            }
        }.getOrNull()
        if (match != null) {
            match.isAccessible = true
            return match
        }
        current = current.superclass
    }
    return null
}

internal fun findTinkerAttachMethod(tinkerApplicationClass: Class<*>?): Method? =
    findMethodInHierarchy(
        tinkerApplicationClass,
        "onBaseContextAttached",
        arrayOf(
            Context::class.java,
            Long::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!,
        ),
    ) ?: findMethodInHierarchy(
        tinkerApplicationClass,
        "onBaseContextAttached",
        arrayOf(Context::class.java),
    ) ?: findMethodInHierarchy(
        tinkerApplicationClass,
        "onBaseContextAttached",
    )

internal fun XposedModule.afterApplicationAttach(
    hostClassLoader: ClassLoader,
    tag: String = BuildConfig.APPLICATION_ID,
    action: (Context) -> Unit,
) {
    val gateLock = Any()
    var inProgress = false
    var completed = false
    val installedHandles = CopyOnWriteArrayList<XposedInterface.HookHandle>()

    fun unhookInstalled() {
        val snapshot = installedHandles.toList()
        installedHandles.clear()
        snapshot.forEach { handle ->
            runCatching { handle.unhook() }
        }
    }

    fun registerHandle(handle: XposedInterface.HookHandle) {
        val shouldUnhookImmediately = synchronized(gateLock) {
            if (completed) {
                true
            } else {
                installedHandles.add(handle)
                false
            }
        }
        if (shouldUnhookImmediately) {
            runCatching { handle.unhook() }
        }
    }

    val actionWrapper: (Context, Boolean) -> Unit = { context, unhookNow ->
        val claimed = synchronized(gateLock) {
            if (completed || inProgress) {
                false
            } else {
                inProgress = true
                true
            }
        }
        if (claimed) {
            var succeeded = false
            try {
                action(context)
                succeeded = true
            } catch (t: Throwable) {
                log(Log.ERROR, tag, "Failed to execute afterApplicationAttach hook: ${t.message}")
            } finally {
                synchronized(gateLock) {
                    inProgress = false
                    if (succeeded) {
                        completed = true
                    }
                }
                if (succeeded && unhookNow) {
                    unhookInstalled()
                }
            }
        }
    }

    val activeApp = ZygiskRuntimeInfo.currentApplicationOnCreate.get()?.get()
    if (activeApp != null && activeApp.classLoader === hostClassLoader) {
        actionWrapper(activeApp, true)
        return
    }

    val tinkerApplicationClass = "com.tencent.tinker.loader.app.TinkerApplication".toClassOrNull(hostClassLoader)
    val tinkerMethod = findTinkerAttachMethod(tinkerApplicationClass)

    var tinkerHooked = false
    if (tinkerMethod != null) {
        runCatching {
            val handle = hook(tinkerMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val context = (chain.thisObject as? Context)?.takeIf { it.classLoader != null }
                        ?: (chain.args.firstOrNull() as? Context)
                    context?.let { actionWrapper(it, true) }
                    result
                }
            registerHandle(handle)
            tinkerHooked = true
        }.onFailure {
            log(Log.WARN, tag, "TinkerApplication attach hook failed: ${it.message}")
        }
    }
    if (!tinkerHooked) {
        runCatching {
            val attachBaseContext = ContextWrapper::class.java.getDeclaredMethod(
                "attachBaseContext",
                Context::class.java,
            ).apply { isAccessible = true }
            val handle = hook(attachBaseContext)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (chain.thisObject is Application) {
                        (chain.thisObject as? Context)?.let { actionWrapper(it, true) }
                    }
                    result
                }
            registerHandle(handle)
        }.onFailure {
            log(Log.WARN, tag, "ContextWrapper.attachBaseContext hook failed: ${it.message}")
        }
    }

    runCatching {
        val callApplicationOnCreate = Instrumentation::class.java.getDeclaredMethod(
            "callApplicationOnCreate",
            Application::class.java,
        ).apply { isAccessible = true }
        val handle = hook(callApplicationOnCreate)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                (chain.args.firstOrNull() as? Application)?.let { actionWrapper(it, false) }
                try {
                    chain.proceed()
                } finally {
                    if (synchronized(gateLock) { completed }) {
                        unhookInstalled()
                    }
                }
            }
        registerHandle(handle)
    }.onFailure {
        log(Log.WARN, tag, "Instrumentation.callApplicationOnCreate hook failed: ${it.message}")
    }
}

internal fun XposedModule.hookToReturn(
    method: Method,
    value: Any?,
    protective: Boolean = false,
): XposedInterface.HookHandle {
    val builder = hook(method)
    if (protective) {
        builder.setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
    }
    return builder.intercept { value }
}

internal fun XposedModule.hookAllToReturn(
    methods: Iterable<Method>,
    value: Any?,
    protective: Boolean = false,
) {
    methods.forEach { hookToReturn(it, value, protective) }
}

internal fun XposedModule.hookDexMethodToReturn(
    cache: DexMethodCache,
    cacheKey: String,
    classLoader: ClassLoader,
    value: Any?,
    protective: Boolean = false,
    finder: DexKitBridge.() -> DexMethod,
) {
    val method = cache.findOrLoad(cacheKey, classLoader, finder)
    hookToReturn(method, value, protective)
}

internal inline fun <T> Iterable<T>.singleUniqueByOrNull(
    keySelector: (T) -> String,
): T? {
    var unique: T? = null
    var uniqueKey: String? = null
    for (item in this) {
        val key = keySelector(item)
        if (uniqueKey == null) {
            unique = item
            uniqueKey = key
        } else if (uniqueKey != key) {
            return null
        }
    }
    return unique
}

internal inline fun <T> Iterable<T>.singleUniqueBy(
    keySelector: (T) -> String,
): T {
    var unique: T? = null
    var uniqueKey: String? = null
    for (item in this) {
        val key = keySelector(item)
        if (uniqueKey == null) {
            unique = item
            uniqueKey = key
        } else if (uniqueKey != key) {
            throw IllegalArgumentException(
                "Collection has more than one distinct element ($uniqueKey, $key).",
            )
        }
    }
    if (uniqueKey == null) {
        throw NoSuchElementException("Collection is empty.")
    }
    @Suppress("UNCHECKED_CAST")
    return unique as T
}

internal fun Iterable<MethodData>.singleUniqueOrNull(): MethodData? =
    singleUniqueByOrNull { it.descriptor }

internal fun Iterable<MethodData>.singleUnique(): MethodData =
    singleUniqueBy { it.descriptor }
