package io.github.ezta23x.impadultra.hook

import android.annotation.TargetApi
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.util.Log
import com.highcapable.kavaref.extension.toClassOrNull
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.DexMethodCache
import io.github.ezta23x.impadultra.core.ZygiskRuntimeInfo
import io.github.ezta23x.impadultra.core.findMethodInHierarchy
import io.github.ezta23x.impadultra.core.findTinkerAttachMethod
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.hookToReturn
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.ezta23x.impadultra.core.singleUnique
import io.github.ezta23x.impadultra.core.singleUniqueOrNull
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.StackWalker
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.stream.Stream
import kotlin.coroutines.Continuation

internal class WeChatHooker : AppHooker {

    override val name: String = "WeChat"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.WeChat"
        private const val CALLERS_CACHE_KEY = "m_wc5"
        private const val STACK_INSPECT_DEPTH = 16
        private const val PUSH_PROCESS_SUFFIX = ":push"
        private const val TINKER_APPLICATION_CLASS = "com.tencent.tinker.loader.app.TinkerApplication"
        private const val DEFAULT_APP_LIKE_CLASS = "com.tencent.tinker.entry.DefaultApplicationLike"

        private val HOOK_FRAME_PREFIXES = listOf(
            "io.github.ezta23x.impadultra.",
            "io.github.libxposed.",
            "de.robv.android.xposed.",
            "org.lsposed.",
            "LSPHooker_",
            "EdHooker_",
            "java.lang.reflect.",
            "java.lang.invoke.",
            "java.lang.StackWalker",
            "java.lang.Thread",
            "java.lang.Throwable",
            "java.util.stream.",
            "dalvik.system.",
        )

        private val PAD_AUTH_PREFIXES = listOf(
            "com.tencent.mm.plugin.account.",
            "com.tencent.mm.plugin.login_exdevice.",
            "com.tencent.mm.plugin.setting.ui.setting.SettingsSwitchAccount",
        )

        internal fun isSupportedWeChatProcess(processName: String?): Boolean =
            processName.isNullOrBlank() ||
                !processName.contains(':') ||
                processName.endsWith(PUSH_PROCESS_SUFFIX)

        internal fun isPushProcess(processName: String?): Boolean =
            processName != null && processName.endsWith(PUSH_PROCESS_SUFFIX)

        internal fun isPadAuthCallerClass(
            className: String,
            workerProfileClass: String?,
            loginUtilClass: String?,
            manualAuthClass: String? = null,
        ): Boolean {
            if (className.isBlank()) return false
            if (
                className == workerProfileClass ||
                className == loginUtilClass ||
                (manualAuthClass != null && className == manualAuthClass)
            ) {
                return true
            }
            return PAD_AUTH_PREFIXES.any { className.startsWith(it) }
        }

        private fun isIgnoredFrame(name: String, hookedUiClass: String?): Boolean {
            if (name == hookedUiClass) return true
            for (prefix in HOOK_FRAME_PREFIXES) {
                if (name.startsWith(prefix)) return true
            }
            return false
        }

        internal fun shouldSpoofFoldableForStack(
            frames: Array<StackTraceElement>,
            workerProfileClass: String?,
            loginUtilClass: String?,
            hookedUiClass: String? = null,
            manualAuthClass: String? = null,
        ): Boolean {
            if (workerProfileClass == null || loginUtilClass == null) {
                return true
            }
            var inspected = 0
            for (frame in frames) {
                val name = frame.className
                if (isIgnoredFrame(name, hookedUiClass)) continue
                if (isPadAuthCallerClass(name, workerProfileClass, loginUtilClass, manualAuthClass)) {
                    return true
                }
                inspected++
                if (inspected >= STACK_INSPECT_DEPTH) break
            }
            return false
        }

        internal fun shouldSpoofFoldableForStream(
            frames: Stream<String>,
            workerProfileClass: String?,
            loginUtilClass: String?,
            hookedUiClass: String? = null,
            manualAuthClass: String? = null,
        ): Boolean {
            if (workerProfileClass == null || loginUtilClass == null) {
                return true
            }
            return frames
                .filter { !isIgnoredFrame(it, hookedUiClass) }
                .limit(STACK_INSPECT_DEPTH.toLong())
                .anyMatch { isPadAuthCallerClass(it, workerProfileClass, loginUtilClass, manualAuthClass) }
        }

        private val defaultStackInspector = StackSpoofInspector(
            modernSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            modern = { wp, lu, ui, ma -> ModernStackInspector.shouldSpoof(wp, lu, ui, ma) },
            legacy = { wp, lu, ui, ma ->
                shouldSpoofFoldableForStack(
                    frames = Throwable().stackTrace,
                    workerProfileClass = wp,
                    loginUtilClass = lu,
                    hookedUiClass = ui,
                    manualAuthClass = ma,
                )
            },
        )
    }

    internal class StackSpoofInspector(
        modernSupported: Boolean,
        private val modern: (String?, String?, String?, String?) -> Boolean,
        private val legacy: (String?, String?, String?, String?) -> Boolean,
    ) {
        @Volatile
        private var useModern: Boolean = modernSupported

        internal val isUsingModern: Boolean
            get() = useModern

        fun shouldSpoof(
            workerProfileClass: String?,
            loginUtilClass: String?,
            hookedUiClass: String?,
            manualAuthClass: String?,
        ): Boolean {
            if (workerProfileClass == null || loginUtilClass == null) {
                return true
            }
            if (useModern) {
                try {
                    return modern(workerProfileClass, loginUtilClass, hookedUiClass, manualAuthClass)
                } catch (_: Exception) {
                    useModern = false
                } catch (_: LinkageError) {
                    useModern = false
                }
            }
            return legacy(workerProfileClass, loginUtilClass, hookedUiClass, manualAuthClass)
        }
    }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    internal object ModernStackInspector {
        private val walker: StackWalker = StackWalker.getInstance()

        fun shouldSpoof(
            workerProfileClass: String?,
            loginUtilClass: String?,
            hookedUiClass: String?,
            manualAuthClass: String?,
        ): Boolean = walker.walk { frames ->
            shouldSpoofFoldableForStream(
                frames = frames.map(StackWalker.StackFrame::getClassName),
                workerProfileClass = workerProfileClass,
                loginUtilClass = loginUtilClass,
                hookedUiClass = hookedUiClass,
                manualAuthClass = manualAuthClass,
            )
        }
    }

    internal class HookInstallGate {
        private val lock = Any()
        private val installed = AtomicBoolean(false)

        val isInstalled: Boolean get() = installed.get()

        fun tryInstall(block: () -> Boolean): Boolean {
            if (installed.get()) return true
            synchronized(lock) {
                if (installed.get()) return true
                val ok = runCatching { block() }.getOrDefault(false)
                if (ok) {
                    installed.set(true)
                }
                return ok
            }
        }
    }

    override fun matchesPackage(packageName: String): Boolean =
        matchesPackageFamily(packageName, "com.tencent.mm")

    override fun matchesClassLoader(classLoader: ClassLoader?): Boolean =
        classLoader.hasAnyClass(
            "com.tencent.mm.app.Application",
            "com.tencent.mm.app.MMApplicationLike",
            "com.tencent.mm.ui.LauncherUI",
        )

    override fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    ) {
        if (!isSupportedWeChatProcess(processName)) {
            return
        }
        attachBeforeWeChatStartup(module, param.classLoader) { context, classLoader, isEarlyAttempt, refreshDeviceType ->
            installHooks(module, context, classLoader, processName, isEarlyAttempt, refreshDeviceType)
        }
    }

    private fun installHooks(
        module: XposedModule,
        context: Context,
        classLoader: ClassLoader,
        processName: String?,
        isEarlyAttempt: Boolean,
        refreshDeviceTypeAfterHook: Boolean,
    ): Boolean {
        val cache = DexMethodCache(module, context)
        val invalidateOnFailure = !isEarlyAttempt
        val isPreAttach = !isEarlyAttempt && !refreshDeviceTypeAfterHook

        return runCatching {
            if (isPushProcess(processName)) {
                val cachedFoldable = cache.tryLoadCached("m_w2", classLoader, invalidateOnFailure)
                val (workerReady, cachedWorker) = tryLoadOptionalCached(
                    cache = cache,
                    cacheKey = "m_w3",
                    classLoader = classLoader,
                    invalidateOnFailure = invalidateOnFailure,
                )
                val cachedCallers = cache.tryLoadCachedCallers(
                    CALLERS_CACHE_KEY,
                    classLoader,
                    invalidateOnFailure,
                )
                if (cachedFoldable != null && workerReady && cachedCallers != null) {
                    module.hookToReturn(cachedFoldable, true, protective = true)
                    val (deoptimized, total) = deoptimizePushCallers(
                        module = module,
                        workerMethod = cachedWorker,
                        callers = cachedCallers,
                    )
                    module.log(
                        Log.INFO,
                        TAG,
                        "WeChat :push hooked m_w2 from cache (deoptimized=$deoptimized/$total)",
                    )
                    if (refreshDeviceTypeAfterHook) {
                        refreshDeviceTypeIfPossible(module, cachedWorker)
                    }
                    return@runCatching true
                }
                if (isEarlyAttempt) {
                    return@runCatching false
                }
            } else if (isEarlyAttempt) {
                return@runCatching tryInstallFromCacheOnly(module, cache, classLoader)
            }

            val finders = buildRequiredFinders()
            val optionalFinders = buildOptionalFinders()

            val resolved = cache.findOrLoadAllWithCallers(
                classLoader = classLoader,
                callersCacheKey = CALLERS_CACHE_KEY,
                finders = finders,
                optionalFinders = optionalFinders,
                invalidateOnFailure = invalidateOnFailure,
                persistOptionalAbsent = !isPreAttach,
                persistCallersWhen = { opt -> !isPreAttach || (opt["m_w3"] != null && opt["m_w4"] != null) },
                callerFilter = { key, targetMethod, callerCls, opt ->
                    if (key == "m_w1" || callerCls == targetMethod.declaringClass.name) {
                        true
                    } else {
                        val wpCls = opt["m_w3"]?.declaringClass?.name
                        val luCls = opt["m_w4"]?.declaringClass?.name
                        val maCls = opt["m_w5"]?.declaringClass?.name
                        wpCls == null ||
                            luCls == null ||
                            isPadAuthCallerClass(callerCls, wpCls, luCls, maCls)
                    }
                },
            )

            val isFoldableOrTablet = resolved.methods.getValue("m_w2")
            val workerProfileMethod = resolved.optionalMethods["m_w3"]
            val workerProfileClass = workerProfileMethod?.declaringClass?.name

            if (isPushProcess(processName)) {
                if (isPreAttach && workerProfileMethod == null) {
                    module.log(
                        Log.INFO,
                        TAG,
                        "WeChat :push pre-attach scan missing m_w3, deferring to attach",
                    )
                    return@runCatching false
                }
                module.hookToReturn(isFoldableOrTablet, true, protective = true)
                val (deoptimized, total) = deoptimizePushCallers(
                    module = module,
                    workerMethod = workerProfileMethod,
                    callers = resolved.callers,
                )
                module.log(
                    Log.INFO,
                    TAG,
                    "WeChat :push hooked m_w2 after scan (deoptimized=$deoptimized/$total)",
                )
                if (refreshDeviceTypeAfterHook) {
                    refreshDeviceTypeIfPossible(module, workerProfileMethod)
                }
                return@runCatching true
            }

            val checkLoginAsPad = resolved.methods.getValue("m_w1")
            val loginUtilClass = resolved.optionalMethods["m_w4"]?.declaringClass?.name
            val manualAuthClass = resolved.optionalMethods["m_w5"]?.declaringClass?.name
            if (isPreAttach && (workerProfileClass == null || loginUtilClass == null)) {
                module.log(
                    Log.INFO,
                    TAG,
                    "WeChat pre-attach scan missing anchors (w3=${workerProfileClass != null}, w4=${loginUtilClass != null}), deferring to attach",
                )
                return@runCatching false
            }

            applyMainProcessHooks(
                module = module,
                checkLoginAsPad = checkLoginAsPad,
                isFoldableOrTablet = isFoldableOrTablet,
                workerProfileClass = workerProfileClass,
                loginUtilClass = loginUtilClass,
                manualAuthClass = manualAuthClass,
                callers = resolved.callers,
                sourceLabel = if (refreshDeviceTypeAfterHook) "attach" else "pre-attach",
            )
            if (refreshDeviceTypeAfterHook) {
                refreshDeviceTypeIfPossible(module, workerProfileMethod)
            }
            true
        }.getOrElse {
            if (isEarlyAttempt) {
                module.log(
                    Log.INFO,
                    TAG,
                    "WeChat early hook deferred until Application attach: ${it.message}",
                )
            } else {
                module.log(Log.ERROR, TAG, "WeChat atomic pad hook skipped: ${it.message}")
            }
            false
        }
    }

    private fun tryLoadOptionalCached(
        cache: DexMethodCache,
        cacheKey: String,
        classLoader: ClassLoader,
        invalidateOnFailure: Boolean = false,
    ): Pair<Boolean, Method?> {
        val raw = cache.getRaw(cacheKey)?.trim()
        if (raw.isNullOrEmpty()) return false to null
        if (raw == DexMethodCache.OPTIONAL_ABSENT_SENTINEL) return true to null
        val method = cache.tryLoadCached(cacheKey, classLoader, invalidateOnFailure = invalidateOnFailure)
            ?: return false to null
        return true to method
    }

    private fun tryInstallFromCacheOnly(
        module: XposedModule,
        cache: DexMethodCache,
        classLoader: ClassLoader,
    ): Boolean {
        val checkLoginAsPad = cache.tryLoadCached("m_w1", classLoader, invalidateOnFailure = false)
            ?: return false
        val isFoldableOrTablet = cache.tryLoadCached("m_w2", classLoader, invalidateOnFailure = false)
            ?: return false
        val (w3Ready, w3Method) = tryLoadOptionalCached(cache, "m_w3", classLoader)
        if (!w3Ready) return false
        val (w4Ready, w4Method) = tryLoadOptionalCached(cache, "m_w4", classLoader)
        if (!w4Ready) return false
        val (w5Ready, w5Method) = tryLoadOptionalCached(cache, "m_w5", classLoader)
        if (!w5Ready) return false
        val callers = cache.tryLoadCachedCallers(
            CALLERS_CACHE_KEY,
            classLoader,
            invalidateOnFailure = false,
        ) ?: return false

        applyMainProcessHooks(
            module = module,
            checkLoginAsPad = checkLoginAsPad,
            isFoldableOrTablet = isFoldableOrTablet,
            workerProfileClass = w3Method?.declaringClass?.name,
            loginUtilClass = w4Method?.declaringClass?.name,
            manualAuthClass = w5Method?.declaringClass?.name,
            callers = callers,
            sourceLabel = "early cache",
        )
        return true
    }

    private fun applyMainProcessHooks(
        module: XposedModule,
        checkLoginAsPad: Method,
        isFoldableOrTablet: Method,
        workerProfileClass: String?,
        loginUtilClass: String?,
        manualAuthClass: String?,
        callers: Collection<Executable>,
        sourceLabel: String,
    ) {
        val foldableUiClass = isFoldableOrTablet.declaringClass.name

        val hasAnchors = workerProfileClass != null && loginUtilClass != null
        val installedHandles = ArrayList<XposedInterface.HookHandle>(2)
        try {
            installedHandles += module.hookToReturn(checkLoginAsPad, true, protective = true)
            installedHandles += if (hasAnchors) {
                module.hook(isFoldableOrTablet)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (
                            defaultStackInspector.shouldSpoof(
                                workerProfileClass = workerProfileClass,
                                loginUtilClass = loginUtilClass,
                                hookedUiClass = foldableUiClass,
                                manualAuthClass = manualAuthClass,
                            )
                        ) {
                            true
                        } else {
                            chain.proceed()
                        }
                    }
            } else {
                module.hookToReturn(isFoldableOrTablet, true, protective = true)
            }
        } catch (t: Throwable) {
            installedHandles.asReversed().forEach { handle -> runCatching { handle.unhook() } }
            throw t
        }

        var deoptimized = 0
        for (caller in callers) {
            if (runCatching { module.deoptimize(caller) }.getOrDefault(false)) {
                deoptimized++
            }
        }
        module.log(
            Log.INFO,
            TAG,
            "WeChat hooked m_w1/m_w2 ($sourceLabel, mode=${if (hasAnchors) "allowlist" else "fallback"}, w3=${workerProfileClass != null}, w4=${loginUtilClass != null}, w5=${manualAuthClass != null}, deoptimized=$deoptimized/${callers.size})",
        )
    }

    private fun deoptimizePushCallers(
        module: XposedModule,
        workerMethod: Executable?,
        callers: Collection<Executable>,
    ): Pair<Int, Int> {
        val targets = LinkedHashSet<Executable>(callers.size + 1)
        if (workerMethod != null) {
            targets.add(workerMethod)
        }
        targets.addAll(callers)
        var deoptimized = 0
        for (exec in targets) {
            if (runCatching { module.deoptimize(exec) }.getOrDefault(false)) {
                deoptimized++
            }
        }
        return deoptimized to targets.size
    }

    /**
     * Tries to install WeChat hooks right after Tinker loads patch DEXes (`createInlineFence` /
     * `createDelegate` / `DefaultApplicationLike.onBaseContextAttached`), and if secondary DEXes
     * are not loaded yet on that host build, retries after `TinkerApplication.onBaseContextAttached`
     * and `Instrumentation.callApplicationOnCreate` instead of consuming a one-shot guard.
     */
    private fun resolveInlineFenceClassLoader(tinkerApp: Any?, context: Context?): ClassLoader? {
        val contextLoader = context?.classLoader ?: return null
        if (tinkerApp == null) return contextLoader
        val currentLoader = runCatching {
            var current: Class<*>? = tinkerApp.javaClass
            var field: java.lang.reflect.Field? = null
            while (current != null && current != Any::class.java && field == null) {
                field = runCatching { current.getDeclaredField("mCurrentClassLoader") }.getOrNull()
                current = current.superclass
            }
            field?.apply { isAccessible = true }?.get(tinkerApp) as? ClassLoader
        }.getOrNull()
        // If Tinker has already switched mCurrentClassLoader away from context.classLoader, defer
        // to later Tinker hooks so scans/caches run against the final patched ClassLoader.
        return if (currentLoader != null && currentLoader !== contextLoader) {
            null
        } else {
            contextLoader
        }
    }

    private fun refreshDeviceTypeIfPossible(module: XposedModule, workerProfileMethod: Method?) {
        val method = workerProfileMethod ?: return
        if (!Modifier.isStatic(method.modifiers)) return
        if (method.parameterCount != 1 || method.parameterTypes[0] != Int::class.javaPrimitiveType) return
        runCatching {
            method.isAccessible = true
            method.invoke(null, -1)
            module.log(Log.INFO, TAG, "WeChat refreshed DEVICE_TYPE via m_w3")
        }.onFailure { err ->
            val cause = (err as? java.lang.reflect.InvocationTargetException)?.targetException ?: err
            module.log(Log.WARN, TAG, "WeChat DEVICE_TYPE refresh skipped: ${cause.message}")
        }
    }

    private fun attachBeforeWeChatStartup(
        module: XposedModule,
        hostClassLoader: ClassLoader,
        action: (
            context: Context,
            classLoader: ClassLoader,
            isEarlyAttempt: Boolean,
            refreshDeviceTypeAfterHook: Boolean,
        ) -> Boolean,
    ) {
        val gate = HookInstallGate()
        val handlesLock = Any()
        val startupHandles = java.util.concurrent.CopyOnWriteArrayList<XposedInterface.HookHandle>()
        val unhookStartupHandles = {
            val toUnhook = ArrayList<XposedInterface.HookHandle>()
            synchronized(handlesLock) {
                toUnhook.addAll(startupHandles)
                startupHandles.clear()
            }
            toUnhook.forEach { handle -> runCatching { handle.unhook() } }
        }
        val registerStartupHandle: (XposedInterface.HookHandle) -> Unit = { handle ->
            var unhookNow = false
            synchronized(handlesLock) {
                if (gate.isInstalled) {
                    unhookNow = true
                } else {
                    startupHandles.add(handle)
                }
            }
            if (unhookNow) {
                runCatching { handle.unhook() }
            }
        }
        val tryRun: (Context, ClassLoader, Boolean, Boolean, Boolean) -> Unit = { context, classLoader, isEarlyAttempt, refreshDeviceType, unhookNow ->
            gate.tryInstall {
                action(context, classLoader, isEarlyAttempt, refreshDeviceType)
            }
            if (unhookNow && gate.isInstalled) {
                unhookStartupHandles()
            }
        }

        val activeApp = ZygiskRuntimeInfo.currentApplicationOnCreate.get()?.get()
        if (activeApp != null && activeApp.classLoader === hostClassLoader) {
            tryRun(activeApp, hostClassLoader, false, true, true)
            return
        }

        val tinkerApplicationClass = TINKER_APPLICATION_CLASS.toClassOrNull(hostClassLoader)
        if (tinkerApplicationClass != null) {
            val tinkerAttach = findTinkerAttachMethod(tinkerApplicationClass)
            if (tinkerAttach != null) {
                runCatching {
                    val handle = module.hook(tinkerAttach)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val result = chain.proceed()
                            if (!gate.isInstalled) {
                                val context = (chain.thisObject as? Context)?.takeIf { it.classLoader != null }
                                    ?: (chain.args.firstOrNull() as? Context)
                                val classLoader = context?.classLoader
                                if (context != null && classLoader != null) {
                                    tryRun(context, classLoader, false, true, true)
                                }
                            }
                            result
                        }
                    registerStartupHandle(handle)
                }.onFailure {
                    module.log(Log.WARN, TAG, "TinkerApplication.onBaseContextAttached hook failed: ${it.message}")
                }
            }

            val createInlineFence = findMethodInHierarchy(tinkerApplicationClass, "createInlineFence")
            if (createInlineFence != null) {
                runCatching {
                    val handle = module.hook(createInlineFence)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            if (!gate.isInstalled) {
                                val context = (chain.thisObject as? Context)?.takeIf { it.classLoader != null }
                                    ?: (chain.args.firstOrNull() as? Context)
                                val classLoader = resolveInlineFenceClassLoader(chain.thisObject, context)
                                if (context != null && classLoader != null) {
                                    tryRun(context, classLoader, true, false, false)
                                }
                            }
                            try {
                                chain.proceed()
                            } finally {
                                if (gate.isInstalled) {
                                    unhookStartupHandles()
                                }
                            }
                        }
                    registerStartupHandle(handle)
                }.onFailure {
                    module.log(Log.WARN, TAG, "TinkerApplication.createInlineFence hook failed: ${it.message}")
                }
            }

            val createDelegate = findMethodInHierarchy(tinkerApplicationClass, "createDelegate")
            if (createDelegate != null) {
                runCatching {
                    val handle = module.hook(createDelegate)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val delegate = chain.proceed()
                            if (!gate.isInstalled) {
                                val context = (chain.thisObject as? Context)?.takeIf { it.classLoader != null }
                                    ?: (chain.args.firstOrNull() as? Context)
                                val classLoader = delegate?.javaClass?.classLoader ?: context?.classLoader
                                if (context != null && classLoader != null) {
                                    tryRun(context, classLoader, true, false, true)
                                }
                            }
                            delegate
                        }
                    registerStartupHandle(handle)
                }.onFailure {
                    module.log(Log.WARN, TAG, "TinkerApplication.createDelegate hook failed: ${it.message}")
                }
            }

            val defaultAppLikeClass = DEFAULT_APP_LIKE_CLASS.toClassOrNull(hostClassLoader)
            val appLikeAttach = findMethodInHierarchy(
                defaultAppLikeClass,
                "onBaseContextAttached",
                arrayOf(Context::class.java),
            )
            if (appLikeAttach != null) {
                runCatching {
                    val handle = module.hook(appLikeAttach)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            if (!gate.isInstalled) {
                                val appLike = chain.thisObject
                                val appContext = runCatching {
                                    appLike?.javaClass?.getMethod("getApplication")?.invoke(appLike) as? Context
                                }.getOrNull()
                                val context = appContext ?: (chain.args.firstOrNull() as? Context)
                                val classLoader = appLike?.javaClass?.classLoader ?: context?.classLoader
                                if (context != null && classLoader != null) {
                                    tryRun(context, classLoader, false, false, false)
                                }
                            }
                            try {
                                chain.proceed()
                            } finally {
                                if (gate.isInstalled) {
                                    unhookStartupHandles()
                                }
                            }
                        }
                    registerStartupHandle(handle)
                }.onFailure {
                    module.log(
                        Log.WARN,
                        TAG,
                        "DefaultApplicationLike.onBaseContextAttached hook failed: ${it.message}",
                    )
                }
            }
        } else {
            runCatching {
                val attachBaseContext = ContextWrapper::class.java.getDeclaredMethod(
                    "attachBaseContext",
                    Context::class.java,
                ).apply { isAccessible = true }
                val handle = module.hook(attachBaseContext)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (!gate.isInstalled && chain.thisObject is Application) {
                            val app = chain.thisObject as Context
                            tryRun(app, app.classLoader, false, true, true)
                        }
                        result
                    }
                registerStartupHandle(handle)
            }.onFailure {
                module.log(Log.WARN, TAG, "ContextWrapper.attachBaseContext hook failed: ${it.message}")
            }
        }

        runCatching {
            val callApplicationOnCreate = Instrumentation::class.java.getDeclaredMethod(
                "callApplicationOnCreate",
                Application::class.java,
            ).apply { isAccessible = true }
            val handle = module.hook(callApplicationOnCreate)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    if (!gate.isInstalled) {
                        val app = chain.args.firstOrNull() as? Application
                        if (app != null) {
                            tryRun(app, app.classLoader, false, true, false)
                        }
                    }
                    try {
                        chain.proceed()
                    } finally {
                        if (gate.isInstalled) {
                            unhookStartupHandles()
                        }
                    }
                }
            registerStartupHandle(handle)
        }.onFailure {
            module.log(Log.WARN, TAG, "Instrumentation.callApplicationOnCreate hook failed: ${it.message}")
        }
    }

    private fun buildRequiredFinders(): LinkedHashMap<String, DexKitBridge.() -> DexMethod> =
        linkedMapOf(
            "m_w1" to {
                findMethod {
                    excludePackages("android", "androidx", "com")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.FINAL)
                        paramCount(3)
                        paramTypes(
                            String::class.java,
                            String::class.java,
                            Continuation::class.java,
                        )
                        usingStrings(
                            "MicroMsg.CgiCheckLoginAsPad",
                            "/cgi-bin/micromsg-bin/checkloginaspad",
                        )
                    }
                }.singleUniqueOrNull()?.toDexMethod() ?: findMethod {
                    excludePackages("android", "androidx", "kotlin", "kotlinx")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.FINAL)
                        paramCount(3)
                        paramTypes(
                            String::class.java,
                            String::class.java,
                            Continuation::class.java,
                        )
                        usingStrings(
                            "MicroMsg.CgiCheckLoginAsPad",
                            "/cgi-bin/micromsg-bin/checkloginaspad",
                        )
                    }
                }.singleUnique().toDexMethod()
            },
            "m_w2" to {
                findMethod {
                    searchPackages("com.tencent.mm.ui")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.STATIC)
                        paramCount(0)
                        usingStrings("royole", "tecno", "ro.os_foldable_screen_support")
                        returnType(Boolean::class.javaPrimitiveType!!)
                    }
                }.singleUniqueOrNull()?.toDexMethod() ?: findMethod {
                    searchPackages("com.tencent.mm.ui")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.STATIC)
                        paramCount(0)
                        returnType(Boolean::class.javaPrimitiveType!!)
                        invokeMethods {
                            add { usingStrings("royole") }
                            add { usingStrings("ro.os_foldable_screen_support") }
                        }
                    }
                }.singleUniqueOrNull()?.toDexMethod() ?: findMethod {
                    searchPackages("com.tencent.mm")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.STATIC)
                        paramCount(0)
                        returnType(Boolean::class.javaPrimitiveType!!)
                        usingStrings("inTabletEnv")
                    }
                }.singleUnique().toDexMethod()
            },
        )

    private fun buildOptionalFinders(): LinkedHashMap<String, DexKitBridge.() -> DexMethod?> =
        linkedMapOf(
            "m_w3" to {
                findMethod {
                    searchPackages("com.tencent.mm.app")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.STATIC)
                        paramCount(1)
                        paramTypes(Int::class.javaPrimitiveType!!)
                        returnType(Void.TYPE)
                        usingStrings("pad-android-", "reset DEVICE_TYPE: %s")
                    }
                }.singleUniqueOrNull()?.toDexMethod()
            },
            "m_w4" to {
                findMethod {
                    excludePackages("android", "androidx", "kotlin", "kotlinx")
                    matcher {
                        modifiers(Modifier.PUBLIC or Modifier.STATIC)
                        paramCount(2)
                        returnType(Void.TYPE)
                        usingStrings("loginAsOtherDeviceBtn", "aspad")
                    }
                }.singleUniqueOrNull()?.toDexMethod()
            },
            "m_w5" to {
                findMethod {
                    excludePackages("android", "androidx", "kotlin", "kotlinx")
                    matcher {
                        name("onSceneEnd")
                        paramCount(4)
                        returnType(Void.TYPE)
                        usingStrings("MicroMsg.AccountManualAuthUIC")
                    }
                }.singleUniqueOrNull()?.toDexMethod()
            },
        )
}
