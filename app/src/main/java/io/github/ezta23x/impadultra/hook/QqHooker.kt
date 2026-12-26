package io.github.ezta23x.impadultra.hook

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.os.Build
import android.util.Log
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.DexMethodCache
import io.github.ezta23x.impadultra.core.PropCowNative
import io.github.ezta23x.impadultra.core.ZygiskRuntimeInfo
import io.github.ezta23x.impadultra.core.findMethodInHierarchy
import io.github.ezta23x.impadultra.core.findTinkerAttachMethod
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Multi-brand tablet adapter shared by QQ (`com.tencent.mobileqq`) and TIM (`com.tencent.tim`):
 * - Leaves `Build`, `Settings`, `Pandora`, `SystemProperties`, and `DexKit` untouched on the
 *   primary path.
 * - Under Zygisk, mainstream devices update `/dev/__properties__` per-process via COW in
 *   `preAppSpecialize` and `dlclose` immediately (zero hooks, zero DEX, zero `.so`).
 * - Under LSPosed (and Zygisk non-mainstream OEM fallback when COW alone isn't sufficient),
 *   primes `PadUtil`'s static `DeviceType` and `AtomicBoolean` cache fields via pure Java
 *   reflection — zero permanent ART hooks, zero `libimpad_cow.so` loaded into `/proc/self/maps`
 *   or `/proc/self/smaps`, covering all brands uniformly. When RFix/Tinker replaces the host
 *   `ClassLoader` during `Application.attachBaseContext`, one-shot startup hooks re-prime the
 *   post-patch `ClassLoader` before QQ initializes and unhook immediately in `finally`.
 * - Falls back to `PropCowNative` (`libimpad_cow.so`), `SystemProperties`, or OEM system-service
 *   getters (`OplusFeatureConfigManager`, `FtDeviceInfo`, `EEBBK`) only if `PadUtil`'s layout is
 *   unavailable.
 */
internal class QqHooker : AppHooker {

    override val name: String = "QQ/TIM"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.QQ"
        internal val TARGET_PACKAGES = setOf(
            "com.tencent.mobileqq",
            "com.tencent.tim",
        )
        internal val PAD_UTIL_CLASSES = listOf(
            "com.tencent.common.config.pad.PadUtil",
            "com.tencent.common.config.PadUtil",
        )
        internal const val RFIX_APPLICATION_CLASS = "com.tencent.rfix.loader.app.RFixApplication"
        internal const val RFIX_PROXY_APPLICATION_CLASS = "com.tencent.rfix.loader.app.RFixProxyApplication"
        internal const val TINKER_APPLICATION_CLASS = "com.tencent.tinker.loader.app.TinkerApplication"
        internal const val TABLET_ENUM_NAME = "TABLET"
        internal const val PROP_CHARACTERISTICS = "ro.build.characteristics"
        internal const val PROP_MULTI_DISPLAY_TYPE = "persist.sys.muiltdisplay_type"
        internal const val PROP_ZUI_DEVICE_TYPE = "ro.config.zui.devicetype"
        internal const val PROP_VIVO_DEVICE_TYPE = "ro.vivo.device.type"
        internal const val VALUE_TABLET = "tablet"
        internal const val VALUE_ZUI_PAD = "PAD"
        internal const val OPLUS_FEATURE_TABLET = "oplus.hardware.type.tablet"
        internal const val OPLUS_FEATURE_FOLD = "oplus.hardware.type.fold"
        internal const val EEBBK_FEATURE_PAD = "com.eebbk.features.pad"

        internal fun isTargetPackage(packageName: String?): Boolean =
            packageName != null && TARGET_PACKAGES.any { matchesPackageFamily(packageName, it) }

        internal fun resolveTabletEnumConstant(enumType: Class<*>): Any? {
            if (!enumType.isEnum) return null
            return enumType.enumConstants?.singleOrNull { (it as? Enum<*>)?.name == TABLET_ENUM_NAME }
        }

        internal fun primePadUtilClass(padUtilClass: Class<*>): Boolean =
            runCatching {
                val staticFields = padUtilClass.declaredFields.filter { Modifier.isStatic(it.modifiers) }
                val deviceTypeField = staticFields
                    .filter {
                        !Modifier.isFinal(it.modifiers) &&
                            it.type.isEnum &&
                            resolveTabletEnumConstant(it.type) != null
                    }
                    .singleOrNull()
                    ?: return@runCatching false
                val initFlagField = staticFields
                    .filter { it.type == AtomicBoolean::class.java }
                    .singleOrNull()
                    ?: return@runCatching false
                val tabletConstant = resolveTabletEnumConstant(deviceTypeField.type)
                    ?: return@runCatching false

                deviceTypeField.isAccessible = true
                initFlagField.isAccessible = true

                // Trigger <clinit> only after confirming the expected static field layout.
                Class.forName(padUtilClass.name, true, padUtilClass.classLoader)

                val initFlag = initFlagField.get(null) as? AtomicBoolean ?: return@runCatching false
                synchronized(padUtilClass) {
                    deviceTypeField.set(null, tabletConstant)
                    initFlag.set(true)
                }
                deviceTypeField.get(null) === tabletConstant && initFlag.get()
            }.getOrDefault(false)

        internal fun primePadUtil(classLoader: ClassLoader?): String? {
            if (classLoader == null) return null
            for (className in PAD_UTIL_CLASSES) {
                val cls = runCatching { Class.forName(className, false, classLoader) }.getOrNull()
                    ?: continue
                if (primePadUtilClass(cls)) {
                    return className
                }
            }
            return null
        }

        internal fun resolvePostPatchClassLoaders(
            tinkerApp: Any?,
            context: Context?,
            fallbackLoader: ClassLoader? = null,
        ): List<ClassLoader> {
            val loaders = ArrayList<ClassLoader>(3)
            fun addUnique(loader: ClassLoader?) {
                if (loader != null && loaders.none { it === loader }) {
                    loaders.add(loader)
                }
            }
            if (tinkerApp != null) {
                val currentLoader = runCatching {
                    var current: Class<*>? = tinkerApp.javaClass
                    var field: java.lang.reflect.Field? = null
                    while (current != null && current != Any::class.java && field == null) {
                        field = runCatching { current.getDeclaredField("mCurrentClassLoader") }.getOrNull()
                        current = current.superclass
                    }
                    field?.apply { isAccessible = true }?.get(tinkerApp) as? ClassLoader
                }.getOrNull()
                addUnique(currentLoader)
            }
            addUnique(context?.classLoader)
            addUnique((tinkerApp as? Context)?.classLoader)
            addUnique(fallbackLoader)
            return loaders
        }

        internal fun isTabletCharacteristics(value: String?): Boolean =
            value?.contains(VALUE_TABLET) == true

        internal fun isZuiPadValue(value: String?): Boolean =
            value.equals(VALUE_ZUI_PAD, ignoreCase = true) ||
                value.equals("PAD_WITH_SIM", ignoreCase = true)

        internal fun isVivoTabletValue(value: String?): Boolean =
            value.equals(VALUE_TABLET, ignoreCase = true)

        internal fun isVivoRuntimeTabletOk(
            manufacturer: String?,
            vivoPropOk: Boolean,
            ftDeviceType: String?,
        ): Boolean {
            if (!vivoPropOk) return false
            val m = manufacturer.orEmpty().trim().lowercase()
            if (m == "vivo" || m == "iqoo") {
                return ftDeviceType == null || ftDeviceType.equals(VALUE_TABLET, ignoreCase = true)
            }
            return true
        }

        internal fun resolveStringPropertyOverride(key: String?): String? = when (key) {
            PROP_CHARACTERISTICS, PROP_VIVO_DEVICE_TYPE -> VALUE_TABLET
            PROP_ZUI_DEVICE_TYPE -> VALUE_ZUI_PAD
            else -> null
        }

        internal fun resolveIntPropertyOverride(key: String?): Int? =
            if (key == PROP_MULTI_DISPLAY_TYPE) 0 else null

        internal fun resolveOplusFeatureOverride(feature: String?): Boolean? = when (feature) {
            OPLUS_FEATURE_TABLET -> true
            OPLUS_FEATURE_FOLD -> false
            else -> null
        }

        internal fun needsJavaHookFallback(
            brand: String?,
            manufacturer: String?,
            charOk: Boolean,
            zuiOk: Boolean,
            vivoOk: Boolean,
            foldFailed: Boolean = false,
        ): Boolean {
            if (foldFailed) return true
            val b = brand.orEmpty().trim().lowercase()
            val m = manufacturer.orEmpty().trim().lowercase()
            if (b in setOf("oppo", "oneplus", "realme", "eebbk") ||
                m in setOf("oppo", "oneplus", "realme", "eebbk")
            ) {
                return true
            }
            if (b in setOf("vivo", "iqoo") || m in setOf("vivo", "iqoo")) {
                return !vivoOk
            }
            if (b == "lenovo" || m == "lenovo") {
                return !zuiOk
            }
            return !charOk
        }

        internal fun needsSystemPropertiesHook(
            brand: String?,
            manufacturer: String?,
            charOk: Boolean,
            zuiOk: Boolean,
            vivoOk: Boolean,
            foldFailed: Boolean = false,
        ): Boolean {
            if (!charOk || foldFailed) return true
            val b = brand.orEmpty().trim().lowercase()
            val m = manufacturer.orEmpty().trim().lowercase()
            if ((b in setOf("vivo", "iqoo") || m in setOf("vivo", "iqoo")) && !vivoOk) return true
            if ((b == "lenovo" || m == "lenovo") && !zuiOk) return true
            return false
        }
    }

    private val hooked = AtomicBoolean(false)

    override fun matchesPackage(packageName: String): Boolean =
        isTargetPackage(packageName)

    override fun matchesClassLoader(classLoader: ClassLoader?): Boolean =
        classLoader.hasAnyClass(
            "com.tencent.common.config.pad.PadUtil",
            "com.tencent.common.config.PadUtil",
            "com.tencent.mobileqq.qfix.QFixApplicationImpl",
            "com.tencent.mobileqq.activity.SplashActivity",
        )

    override fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    ) {
        if (processName == null || processName == param.packageName) {
            cleanupQqLegacyTraces(param)
        }

        if (!hooked.compareAndSet(false, true)) {
            return
        }

        if (ZygiskRuntimeInfo.processName == null) {
            val primedClass = primePadUtil(param.classLoader)
            if (primedClass != null) {
                attachPostPatchPadUtilPrimer(
                    module = module,
                    processName = processName,
                    modeLabel = "LSPosed",
                    initialClassLoader = param.classLoader,
                    initialPrimedClass = primedClass,
                    allowCowFallback = true,
                    needSysPropsFallback = true,
                )
                return
            }
            installLegacyFallbacks(
                module = module,
                classLoader = param.classLoader,
                processName = processName,
                modeLabel = "LSPosed",
                allowCowFallback = true,
                needSysPropsFallback = true,
            )
        } else {
            val live = probeLivePropertyStatus(param.classLoader)
            val needSysProps = if (live != null) {
                evaluateCowAndNeedSysProps(
                    module = module,
                    classLoader = param.classLoader,
                    processName = processName,
                    modeLabel = "Zygisk",
                    cow = live,
                ) ?: return
            } else {
                true
            }
            val primedClass = primePadUtil(param.classLoader)
            if (primedClass != null) {
                attachPostPatchPadUtilPrimer(
                    module = module,
                    processName = processName,
                    modeLabel = "Zygisk",
                    initialClassLoader = param.classLoader,
                    initialPrimedClass = primedClass,
                    allowCowFallback = false,
                    needSysPropsFallback = needSysProps,
                )
                return
            }
            installLegacyFallbacks(
                module = module,
                classLoader = param.classLoader,
                processName = processName,
                modeLabel = "Zygisk",
                allowCowFallback = false,
                needSysPropsFallback = needSysProps,
            )
        }
    }

    private fun attachPostPatchPadUtilPrimer(
        module: XposedModule,
        processName: String?,
        modeLabel: String,
        initialClassLoader: ClassLoader,
        initialPrimedClass: String,
        allowCowFallback: Boolean,
        needSysPropsFallback: Boolean,
    ) {
        val activeApp = ZygiskRuntimeInfo.currentApplicationOnCreate.get()?.get()
        if (activeApp != null) {
            handlePostPatchClassLoaders(
                module = module,
                processName = processName,
                modeLabel = modeLabel,
                initialClassLoader = initialClassLoader,
                initialPrimedClass = initialPrimedClass,
                candidateLoaders = resolvePostPatchClassLoaders(activeApp, activeApp, activeApp.classLoader),
                allowCowFallback = allowCowFallback,
                needSysPropsFallback = needSysPropsFallback,
            )
            return
        }

        val rfixAppClass = runCatching {
            Class.forName(RFIX_APPLICATION_CLASS, false, initialClassLoader)
        }.getOrNull()
        val rfixProxyClass = runCatching {
            Class.forName(RFIX_PROXY_APPLICATION_CLASS, false, initialClassLoader)
        }.getOrNull()
        val tinkerAppClass = runCatching {
            Class.forName(TINKER_APPLICATION_CLASS, false, initialClassLoader)
        }.getOrNull()

        if (rfixAppClass == null && rfixProxyClass == null && tinkerAppClass == null) {
            module.log(
                Log.INFO,
                TAG,
                "QQ zero-hook PadUtil primed ($modeLabel, $initialPrimedClass, sameCl=true, ${processName ?: "unknown"})",
            )
            return
        }

        val completed = AtomicBoolean(false)
        val handlesLock = Any()
        val startupHandles = CopyOnWriteArrayList<XposedInterface.HookHandle>()

        fun unhookStartupHandles() {
            val toUnhook = ArrayList<XposedInterface.HookHandle>()
            synchronized(handlesLock) {
                toUnhook.addAll(startupHandles)
                startupHandles.clear()
            }
            toUnhook.forEach { handle -> runCatching { handle.unhook() } }
        }

        fun registerStartupHandle(handle: XposedInterface.HookHandle) {
            val unhookNow = synchronized(handlesLock) {
                if (completed.get()) {
                    true
                } else {
                    startupHandles.add(handle)
                    false
                }
            }
            if (unhookNow) {
                runCatching { handle.unhook() }
            }
        }

        fun runOnce(tinkerApp: Any?, context: Context?) {
            val loaders = resolvePostPatchClassLoaders(tinkerApp, context)
            if (loaders.isEmpty()) return
            if (!completed.compareAndSet(false, true)) return
            handlePostPatchClassLoaders(
                module = module,
                processName = processName,
                modeLabel = modeLabel,
                initialClassLoader = initialClassLoader,
                initialPrimedClass = initialPrimedClass,
                candidateLoaders = loaders,
                allowCowFallback = allowCowFallback,
                needSysPropsFallback = needSysPropsFallback,
            )
        }

        var registeredCount = 0

        // 1) QQ RFixApplication.createInlineFence runs right after loadPatch() updates
        // mCurrentClassLoader = base.getClassLoader(), and before DefaultRFixApplicationLike,
        // QFixApplicationImpl, or libfekit.so initialize.
        val rfixCreateInlineFence = findMethodInHierarchy(rfixAppClass, "createInlineFence")
        if (rfixCreateInlineFence != null) {
            runCatching {
                val handle = module.hook(rfixCreateInlineFence)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val context = (chain.args.firstOrNull() as? Context)
                            ?: (chain.thisObject as? Context)
                        runOnce(chain.thisObject, context)
                        try {
                            chain.proceed()
                        } finally {
                            if (completed.get()) {
                                unhookStartupHandles()
                            }
                        }
                    }
                registerStartupHandle(handle)
                registeredCount++
            }.onFailure {
                module.log(Log.WARN, TAG, "QQ RFixApplication.createInlineFence hook failed: ${it.message}")
            }
        }

        // 2) Secondary net for QQ: RFixProxyApplication.initDelegateApplication runs right after
        // super.attachBaseContext() and before instantiating QFixApplicationImpl.
        val rfixInitDelegate = findMethodInHierarchy(
            rfixProxyClass,
            "initDelegateApplication",
            arrayOf(Context::class.java),
        )
        if (rfixInitDelegate != null) {
            runCatching {
                val handle = module.hook(rfixInitDelegate)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val context = (chain.args.firstOrNull() as? Context)
                            ?: (chain.thisObject as? Context)
                        runOnce(chain.thisObject, context)
                        try {
                            chain.proceed()
                        } finally {
                            if (completed.get()) {
                                unhookStartupHandles()
                            }
                        }
                    }
                registerStartupHandle(handle)
                registeredCount++
            }.onFailure {
                module.log(Log.WARN, TAG, "QQ RFixProxyApplication.initDelegateApplication hook failed: ${it.message}")
            }
        }

        // 3) Plain Tinker hosts (e.g. TIM or QQ builds without RFixApplication).
        if (rfixCreateInlineFence == null && tinkerAppClass != null) {
            val tinkerCreateInlineFence = findMethodInHierarchy(tinkerAppClass, "createInlineFence")
            if (tinkerCreateInlineFence != null) {
                runCatching {
                    val handle = module.hook(tinkerCreateInlineFence)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val context = (chain.thisObject as? Context)
                                ?: (chain.args.firstOrNull() as? Context)
                            runOnce(chain.thisObject, context)
                            try {
                                chain.proceed()
                            } finally {
                                if (completed.get()) {
                                    unhookStartupHandles()
                                }
                            }
                        }
                    registerStartupHandle(handle)
                    registeredCount++
                }.onFailure {
                    module.log(Log.WARN, TAG, "QQ TinkerApplication.createInlineFence hook failed: ${it.message}")
                }
            }

            val tinkerAttach = findTinkerAttachMethod(tinkerAppClass)
            if (tinkerAttach != null) {
                runCatching {
                    val handle = module.hook(tinkerAttach)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val result = chain.proceed()
                            val context = (chain.thisObject as? Context)?.takeIf { it.classLoader != null }
                                ?: (chain.args.firstOrNull() as? Context)
                            runOnce(chain.thisObject, context)
                            if (completed.get()) {
                                unhookStartupHandles()
                            }
                            result
                        }
                    registerStartupHandle(handle)
                    registeredCount++
                }.onFailure {
                    module.log(Log.WARN, TAG, "QQ TinkerApplication.onBaseContextAttached hook failed: ${it.message}")
                }
            }
        }

        // 4) Final safety net: ensures all temporary startup hooks are guaranteed to trigger
        // and unhook before Application.onCreate.
        runCatching {
            val callAppOnCreate = Instrumentation::class.java.getDeclaredMethod(
                "callApplicationOnCreate",
                Application::class.java,
            ).apply { isAccessible = true }
            val handle = module.hook(callAppOnCreate)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val app = chain.args.firstOrNull() as? Application
                    if (app != null) {
                        runOnce(app, app)
                    }
                    try {
                        chain.proceed()
                    } finally {
                        if (completed.get()) {
                            unhookStartupHandles()
                        }
                    }
                }
            registerStartupHandle(handle)
            registeredCount++
        }.onFailure {
            module.log(Log.WARN, TAG, "QQ Instrumentation.callApplicationOnCreate hook failed: ${it.message}")
        }

        module.log(
            Log.INFO,
            TAG,
            "QQ zero-hook PadUtil primed ($modeLabel, $initialPrimedClass, postPatchHooks=$registeredCount, ${processName ?: "unknown"})",
        )
    }

    private fun handlePostPatchClassLoaders(
        module: XposedModule,
        processName: String?,
        modeLabel: String,
        initialClassLoader: ClassLoader,
        initialPrimedClass: String,
        candidateLoaders: List<ClassLoader>,
        allowCowFallback: Boolean,
        needSysPropsFallback: Boolean,
    ) {
        val replacedLoaders = candidateLoaders.filter { it !== initialClassLoader }
        if (replacedLoaders.isEmpty()) {
            module.log(
                Log.INFO,
                TAG,
                "QQ zero-hook PadUtil verified post-patch ($modeLabel, $initialPrimedClass, sameCl=true, ${processName ?: "unknown"})",
            )
            return
        }

        var failedLoader: ClassLoader? = null
        var lastPrimedClass: String? = null
        for (loader in replacedLoaders) {
            val primed = primePadUtil(loader)
            if (primed != null) {
                lastPrimedClass = primed
            } else {
                failedLoader = loader
                break
            }
        }

        if (failedLoader == null) {
            val loaderNames = replacedLoaders.joinToString(",") { it.javaClass.simpleName }
            module.log(
                Log.INFO,
                TAG,
                "QQ zero-hook PadUtil re-primed post-patch ($modeLabel, ${lastPrimedClass ?: initialPrimedClass}, sameCl=false, loader=$loaderNames, ${processName ?: "unknown"})",
            )
        } else {
            module.log(
                Log.WARN,
                TAG,
                "QQ post-patch PadUtil priming failed ($modeLabel, loader=${failedLoader.javaClass.simpleName}, ${processName ?: "unknown"}), falling back",
            )
            installLegacyFallbacks(
                module = module,
                classLoader = failedLoader,
                processName = processName,
                modeLabel = modeLabel,
                allowCowFallback = allowCowFallback,
                needSysPropsFallback = needSysPropsFallback,
            )
        }
    }

    private fun installLegacyFallbacks(
        module: XposedModule,
        classLoader: ClassLoader,
        processName: String?,
        modeLabel: String,
        allowCowFallback: Boolean,
        needSysPropsFallback: Boolean,
    ) {
        val hookSysProps = if (allowCowFallback) {
            val cow = PropCowNative.applyPadProperties()
            if (cow.loaded) {
                evaluateCowAndNeedSysProps(
                    module = module,
                    classLoader = classLoader,
                    processName = processName,
                    modeLabel = modeLabel,
                    cow = cow,
                ) ?: return
            } else {
                module.log(
                    Log.WARN,
                    TAG,
                    "QQ native COW unavailable, falling back to Java hooks (${processName ?: "unknown"})",
                )
                true
            }
        } else {
            needSysPropsFallback
        }

        var installedCount = 0
        if (hookSysProps) {
            runCatching {
                @SuppressLint("PrivateApi")
                val sysPropsClass = Class.forName("android.os.SystemProperties", false, classLoader)

                val stringHooker = { chain: XposedInterface.Chain ->
                    val key = chain.args.firstOrNull() as? String
                    resolveStringPropertyOverride(key) ?: chain.proceed()
                }

                runCatching {
                    val getSingle = sysPropsClass.getDeclaredMethod("get", String::class.java)
                    getSingle.isAccessible = true
                    module.hook(getSingle)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(stringHooker)
                    installedCount++
                }.onFailure {
                    module.log(Log.WARN, TAG, "QQ hook SystemProperties.get(String) failed: ${it.message}")
                }

                runCatching {
                    val getWithDef = sysPropsClass.getDeclaredMethod(
                        "get",
                        String::class.java,
                        String::class.java,
                    )
                    getWithDef.isAccessible = true
                    module.hook(getWithDef)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(stringHooker)
                    installedCount++
                }.onFailure {
                    module.log(Log.WARN, TAG, "QQ hook SystemProperties.get(String,String) failed: ${it.message}")
                }

                runCatching {
                    val getInt = sysPropsClass.getDeclaredMethod(
                        "getInt",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                    )
                    getInt.isAccessible = true
                    module.hook(getInt)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val key = chain.args.firstOrNull() as? String
                            resolveIntPropertyOverride(key) ?: chain.proceed()
                        }
                    installedCount++
                }.onFailure {
                    module.log(Log.WARN, TAG, "QQ hook SystemProperties.getInt(String,int) failed: ${it.message}")
                }
            }.onFailure {
                module.log(Log.WARN, TAG, "QQ SystemProperties hook failed: ${it.message}")
            }
        }

        runCatching {
            @SuppressLint("PrivateApi")
            val oplusCls = Class.forName(
                "com.oplus.content.OplusFeatureConfigManager",
                false,
                classLoader,
            )
            oplusCls.declaredMethods
                .filter { method ->
                    method.name == "hasFeature" &&
                        method.parameterTypes.firstOrNull() == String::class.java &&
                        method.returnType == Boolean::class.javaPrimitiveType &&
                        !Modifier.isAbstract(method.modifiers) &&
                        !Modifier.isNative(method.modifiers) &&
                        !method.isBridge &&
                        !method.isSynthetic
                }
                .forEach { hasFeature ->
                    runCatching {
                        hasFeature.isAccessible = true
                        module.hook(hasFeature)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept { chain ->
                                val feature = chain.args.firstOrNull() as? String
                                resolveOplusFeatureOverride(feature) ?: chain.proceed()
                            }
                        installedCount++
                    }
                }
        }

        runCatching {
            @SuppressLint("PrivateApi")
            val ftCls = Class.forName("android.util.FtDeviceInfo", false, classLoader)
            val getDeviceType = ftCls.getDeclaredMethod("getDeviceType")
            getDeviceType.isAccessible = true
            module.hook(getDeviceType)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { VALUE_TABLET }
            installedCount++
        }

        if ("EEBBK".equals(Build.BRAND, ignoreCase = true) ||
            "EEBBK".equals(Build.MANUFACTURER, ignoreCase = true)
        ) {
            runCatching {
                @SuppressLint("PrivateApi")
                val pmCls = Class.forName(
                    "android.app.ApplicationPackageManager",
                    false,
                    classLoader,
                )
                pmCls.declaredMethods
                    .filter { method ->
                        method.name == "hasSystemFeature" &&
                            method.parameterTypes.firstOrNull() == String::class.java &&
                            method.returnType == Boolean::class.javaPrimitiveType &&
                            !Modifier.isAbstract(method.modifiers) &&
                            !Modifier.isNative(method.modifiers) &&
                            !method.isBridge &&
                            !method.isSynthetic
                    }
                    .forEach { hasSysFeature ->
                        runCatching {
                            hasSysFeature.isAccessible = true
                            module.hook(hasSysFeature)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept { chain ->
                                    if (chain.args.firstOrNull() == EEBBK_FEATURE_PAD) {
                                        true
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            installedCount++
                        }
                    }
            }
        }

        if (installedCount == 0) {
            if (!hookSysProps) {
                module.log(
                    Log.INFO,
                    TAG,
                    "QQ COW active without OEM feature manager (${processName ?: "unknown"})",
                )
            } else {
                module.log(Log.WARN, TAG, "QQ system-API hook installed 0 methods (${processName ?: "unknown"})")
            }
        } else {
            module.log(
                Log.INFO,
                TAG,
                "QQ system-API hook installed ($installedCount methods, ${processName ?: "unknown"})",
            )
        }
    }

    private fun evaluateCowAndNeedSysProps(
        module: XposedModule,
        classLoader: ClassLoader,
        processName: String?,
        modeLabel: String,
        cow: PropCowNative.CowResult,
    ): Boolean? {
        val isVivoVendor = Build.BRAND.orEmpty().trim().lowercase() in setOf("vivo", "iqoo") ||
            Build.MANUFACTURER.orEmpty().trim().lowercase() in setOf("vivo", "iqoo")
        val ftDeviceType = if (cow.vivoOk && isVivoVendor) {
            probeFtDeviceType(classLoader)
        } else {
            null
        }
        val vivoRuntimeOk = if (isVivoVendor) {
            isVivoRuntimeTabletOk("vivo", cow.vivoOk, ftDeviceType)
        } else {
            true
        }
        module.log(
            Log.INFO,
            TAG,
            "QQ $modeLabel COW active (${processName ?: "unknown"}): " +
                "char=${cow.charOk} fold=${cow.foldOk} zui=${cow.zuiOk} " +
                "vivo=${cow.vivoOk} vivoRt=$vivoRuntimeOk foldFailed=${cow.foldFailed}",
        )
        if (!needsJavaHookFallback(
                Build.BRAND,
                Build.MANUFACTURER,
                cow.charOk,
                cow.zuiOk,
                vivoRuntimeOk,
                cow.foldFailed,
            )
        ) {
            module.log(Log.INFO, TAG, "QQ zero-hook COW active ($modeLabel, ${processName ?: "unknown"})")
            return null
        }
        // Intentionally pass cow.vivoOk (not vivoRuntimeOk): if native COW already flipped
        // ro.vivo.device.type but FtDeviceInfo still returns "phone", only FtDeviceInfo needs
        // Java hooking and SystemProperties does not need redundant hooks.
        return needsSystemPropertiesHook(
            Build.BRAND,
            Build.MANUFACTURER,
            cow.charOk,
            cow.zuiOk,
            cow.vivoOk,
            cow.foldFailed,
        )
    }

    @SuppressLint("PrivateApi")
    private fun probeLivePropertyStatus(classLoader: ClassLoader): PropCowNative.CowResult? =
        runCatching {
            val sysPropsClass = Class.forName("android.os.SystemProperties", false, classLoader)
            val getWithDef = sysPropsClass.getDeclaredMethod(
                "get",
                String::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            val getInt = sysPropsClass.getDeclaredMethod(
                "getInt",
                String::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            val charVal = getWithDef.invoke(null, PROP_CHARACTERISTICS, "") as? String
            val zuiVal = getWithDef.invoke(null, PROP_ZUI_DEVICE_TYPE, "") as? String
            val vivoVal = getWithDef.invoke(null, PROP_VIVO_DEVICE_TYPE, "") as? String
            val foldVal = (getInt.invoke(null, PROP_MULTI_DISPLAY_TYPE, 0) as? Int) ?: 0

            PropCowNative.CowResult(
                loaded = true,
                charOk = isTabletCharacteristics(charVal),
                foldOk = foldVal != 2,
                zuiOk = isZuiPadValue(zuiVal),
                vivoOk = isVivoTabletValue(vivoVal),
                foldFailed = foldVal == 2,
            )
        }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun probeFtDeviceType(classLoader: ClassLoader): String? =
        runCatching {
            val ftCls = Class.forName("android.util.FtDeviceInfo", false, classLoader)
            val getDeviceType = ftCls.getDeclaredMethod("getDeviceType").apply { isAccessible = true }
            getDeviceType.invoke(null) as? String
        }.getOrNull()

    private fun cleanupQqLegacyTraces(param: XposedModuleInterface.PackageReadyParam) {
        DexMethodCache.cleanupLegacyTraces(
            dataDir = param.applicationInfo.dataDir,
            removeMethodCache = true,
        )
    }
}
