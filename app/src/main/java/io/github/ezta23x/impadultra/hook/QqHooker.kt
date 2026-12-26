package io.github.ezta23x.impadultra.hook

import android.annotation.SuppressLint
import android.os.Build
import android.util.Log
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.DexMethodCache
import io.github.ezta23x.impadultra.core.PropCowNative
import io.github.ezta23x.impadultra.core.ZygiskRuntimeInfo
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Multi-brand tablet adapter shared by QQ (`com.tencent.mobileqq`) and TIM (`com.tencent.tim`):
 * - Leaves `Build`, `Settings`, `Pandora`, `SystemProperties`, and `DexKit` untouched on the
 *   primary path.
 * - Under Zygisk, mainstream devices update `/dev/__properties__` per-process via COW in
 *   `preAppSpecialize` and `dlclose` immediately (zero hooks, zero DEX, zero `.so`).
 * - Under LSPosed (and Zygisk non-mainstream OEM fallback when COW alone isn't sufficient),
 *   primes `PadUtil`'s static `DeviceType` and `AtomicBoolean` cache fields via pure Java
 *   reflection — zero ART hooks, zero `libimpad_cow.so` loaded into `/proc/self/maps` or
 *   `/proc/self/smaps`, covering all brands uniformly.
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

        val hookSysProps = if (ZygiskRuntimeInfo.processName == null) {
            val primedClass = primePadUtil(param.classLoader)
            if (primedClass != null) {
                module.log(
                    Log.INFO,
                    TAG,
                    "QQ zero-hook PadUtil primed (LSPosed, $primedClass, ${processName ?: "unknown"})",
                )
                return
            }
            val cow = PropCowNative.applyPadProperties()
            if (cow.loaded) {
                evaluateCowAndNeedSysProps(
                    module = module,
                    classLoader = param.classLoader,
                    processName = processName,
                    modeLabel = "LSPosed",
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
                module.log(
                    Log.INFO,
                    TAG,
                    "QQ zero-hook PadUtil primed (Zygisk, $primedClass, ${processName ?: "unknown"})",
                )
                return
            }
            needSysProps
        }

        var installedCount = 0
        if (hookSysProps) {
            runCatching {
                @SuppressLint("PrivateApi")
                val sysPropsClass = Class.forName("android.os.SystemProperties", false, param.classLoader)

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
                param.classLoader,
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
            val ftCls = Class.forName("android.util.FtDeviceInfo", false, param.classLoader)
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
                    param.classLoader,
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
