package io.github.ezta23x.impadultra.hook

import android.app.Activity
import android.util.Log
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.DexMethodCache
import io.github.ezta23x.impadultra.core.afterApplicationAttach
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.hookToReturn
import io.github.ezta23x.impadultra.core.isIgnoredAuxProcess
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.ezta23x.impadultra.core.singleUnique
import io.github.ezta23x.impadultra.core.singleUniqueOrNull
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class DingTalkHooker : AppHooker {

    override val name: String = "DingTalk"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.DingTalk"
        private const val GLOBAL_PACKAGE = "com.alibaba.dingtalk.global"
        private const val LOGIN_V3_PACKAGE = "com.alibaba.android.user.login.v3"
        private const val THIRD_PARTY_MANAGER_CLASS = "$LOGIN_V3_PACKAGE.LoginThirdPartyManager"
        private const val CN_LOGIN_HOST = "login.dingtalk.com"
        private const val GLOBAL_LOGIN_HOST = "login.dingtalk.io"

        private const val KEY_FOLDABLE = "m_d1"
        private const val KEY_SCAN_FLAG = "m_d2"
        private const val KEY_SCAN_LAUNCHER = "m_d3"
        private const val KEY_THIRD_PARTY_HIDE = "m_d4_hide"
        private const val KEY_THIRD_PARTY_SCAN = "m_d4_scan"
        private const val KEY_THIRD_PARTY_CONF = "m_d4_conf"
        private const val KEY_GLOBAL_SCAN_URL = "m_d5_url"
        private const val KEY_GLOBAL_SCAN_URL_LEGACY = "m_d5_url0"

        internal fun isGlobalPackage(packageName: String): Boolean =
            matchesPackageFamily(packageName, GLOBAL_PACKAGE)

        internal fun isGlobalEdition(packageName: String, classLoader: ClassLoader?): Boolean {
            if (isGlobalPackage(packageName)) return true
            if (matchesPackageFamily(packageName, "com.alibaba.android.rimet")) return false
            if (classLoader.hasAnyClass(
                    "com.alibaba.dingtalk.global.BuildConfig",
                    "com.alibaba.dingtalk.global.R",
                )
            ) {
                return true
            }
            val rimetAppId = runCatching {
                val bc = Class.forName("com.alibaba.android.rimet.BuildConfig", false, classLoader)
                bc.getField("APPLICATION_ID").get(null) as? String
            }.getOrNull()
            return rimetAppId != null && isGlobalPackage(rimetAppId)
        }

        internal fun rewriteGlobalScanLoginUrl(url: String): String =
            url.replace(CN_LOGIN_HOST, GLOBAL_LOGIN_HOST)

        internal fun hookGlobalScanLoginUrl(module: XposedModule, method: Method) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (result is String && result.contains(CN_LOGIN_HOST)) {
                        rewriteGlobalScanLoginUrl(result)
                    } else {
                        result
                    }
                }
        }

        internal fun hookScanLoginLauncher(module: XposedModule, method: Method) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val args = Array<Any?>(chain.args.size) { index ->
                        if (index == 0) true else chain.getArg(index)
                    }
                    @Suppress("UNCHECKED_CAST")
                    chain.proceed(args as Array<Any>)
                }
        }

        internal fun hookThirdPartyListener(
            module: XposedModule,
            method: Method,
            hideOverlayMethod: Method?,
        ) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val receiver = chain.thisObject ?: return@intercept chain.proceed()
                    hideThirdPartyOverlayIfPossible(module, receiver, hideOverlayMethod)

                    val (delegate, delegateMethod) = findDelegateTarget(
                        receiver = receiver,
                        targetMethod = method,
                        managerClass = hideOverlayMethod?.declaringClass,
                    ) ?: return@intercept chain.proceed()

                    delegateMethod.isAccessible = true
                    val rawArgs = chain.args.toTypedArray()
                    try {
                        delegateMethod.invoke(delegate, *rawArgs)
                    } catch (e: InvocationTargetException) {
                        throw e.targetException ?: e
                    }
                }
        }

        private fun hideThirdPartyOverlayIfPossible(
            module: XposedModule,
            receiver: Any,
            hideOverlayMethod: Method?,
        ) {
            if (hideOverlayMethod == null) return
            if (Modifier.isStatic(hideOverlayMethod.modifiers)) return
            val managerClass = hideOverlayMethod.declaringClass
            val managerInstance = receiver.javaClass.declaredFields
                .firstOrNull { field ->
                    field.type == managerClass || field.type.name == THIRD_PARTY_MANAGER_CLASS
                }
                ?.let { field ->
                    runCatching {
                        field.isAccessible = true
                        field.get(receiver)
                    }.getOrNull()
                } ?: return

            runCatching {
                hideOverlayMethod.isAccessible = true
                hideOverlayMethod.invoke(managerInstance, false, false)
            }.onFailure { err ->
                val cause = (err as? InvocationTargetException)?.targetException ?: err
                module.log(Log.WARN, TAG, "Failed to hide DingTalk third-party overlay: ${cause.message}")
            }
        }

        private fun findDelegateTarget(
            receiver: Any,
            targetMethod: Method,
            managerClass: Class<*>?,
        ): Pair<Any, Method>? {
            val fields = receiver.javaClass.declaredFields.sortedByDescending { field ->
                field.type.isInterface && field.type.isAssignableFrom(receiver.javaClass)
            }
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type.isPrimitive) continue
                if (field.type == managerClass || field.type.name == THIRD_PARTY_MANAGER_CLASS) continue
                val candidate = runCatching {
                    field.isAccessible = true
                    field.get(receiver)
                }.getOrNull() ?: continue
                if (candidate === receiver) continue

                val matchingMethod = findCompatibleMethod(candidate.javaClass, targetMethod)
                if (matchingMethod != null) {
                    return candidate to matchingMethod
                }
            }
            return null
        }

        private fun findCompatibleMethod(clazz: Class<*>, targetMethod: Method): Method? {
            runCatching {
                val m = clazz.getMethod(targetMethod.name, *targetMethod.parameterTypes)
                if (!Modifier.isStatic(m.modifiers) && m.returnType == targetMethod.returnType) {
                    return m
                }
            }
            var current: Class<*>? = clazz
            while (current != null && current != Any::class.java) {
                runCatching {
                    val m = current.getDeclaredMethod(targetMethod.name, *targetMethod.parameterTypes)
                    if (!Modifier.isStatic(m.modifiers) && m.returnType == targetMethod.returnType) {
                        return m
                    }
                }
                current = current.superclass
            }
            return null
        }

        private fun DexKitBridge.findThirdPartyListenerMethod(
            methodName: String,
            vararg paramTypes: Class<*>,
        ): DexMethod? = findMethod {
            searchPackages(LOGIN_V3_PACKAGE)
            matcher {
                name(methodName)
                paramCount(paramTypes.size)
                if (paramTypes.isNotEmpty()) {
                    paramTypes(*paramTypes)
                }
                returnType(Void.TYPE)
                declaredClass {
                    className("$THIRD_PARTY_MANAGER_CLASS$", StringMatchType.StartsWith)
                }
            }
        }.singleUniqueOrNull()?.toDexMethod()
    }

    override fun matchesPackage(packageName: String): Boolean =
        matchesPackageFamily(packageName, "com.alibaba.android.rimet") ||
            isGlobalPackage(packageName)

    override fun matchesClassLoader(classLoader: ClassLoader?): Boolean =
        classLoader.hasAnyClass(
            "com.alibaba.android.rimet.LauncherApplication",
            "com.alibaba.android.rimet.biz.LaunchHomeActivity",
            "com.alibaba.android.dingtalkbase.foldable.FoldableUtil",
        )

    override fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    ) {
        if (isIgnoredAuxProcess(processName)) {
            return
        }
        module.afterApplicationAttach(param.classLoader, TAG) { context ->
            val checkGlobalScanUrl = isGlobalEdition(param.packageName, context.classLoader)
            val cache = DexMethodCache(module, context)
            val optionalFinders = linkedMapOf<String, DexKitBridge.() -> DexMethod?>(
                KEY_SCAN_FLAG to {
                    findMethod {
                        matcher {
                            paramCount(0)
                            returnType(Boolean::class.javaPrimitiveType!!)
                            usingStrings("login_foldable_scan_android")
                        }
                    }.singleUniqueOrNull()?.toDexMethod()
                },
                KEY_SCAN_LAUNCHER to {
                    findMethod {
                        matcher {
                            paramCount(2)
                            paramTypes(
                                Boolean::class.javaPrimitiveType!!,
                                Boolean::class.javaPrimitiveType!!,
                            )
                            returnType(Void.TYPE)
                            usingStrings("ClickSignAsTablet")
                        }
                    }.singleUniqueOrNull()?.toDexMethod()
                },
                KEY_THIRD_PARTY_HIDE to {
                    findMethod {
                        searchPackages(LOGIN_V3_PACKAGE)
                        matcher {
                            declaredClass(THIRD_PARTY_MANAGER_CLASS)
                            paramCount(2)
                            paramTypes(
                                Boolean::class.javaPrimitiveType!!,
                                Boolean::class.javaPrimitiveType!!,
                            )
                            returnType(Void.TYPE)
                        }
                    }.filter {
                        !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers)
                    }.singleUniqueOrNull()?.toDexMethod()
                },
                KEY_THIRD_PARTY_SCAN to {
                    findThirdPartyListenerMethod(
                        methodName = "onScanLoginClicked",
                        Boolean::class.javaPrimitiveType!!,
                        Boolean::class.javaPrimitiveType!!,
                    )
                },
                KEY_THIRD_PARTY_CONF to {
                    findThirdPartyListenerMethod(methodName = "onAddConfClicked")
                },
            )
            if (checkGlobalScanUrl) {
                optionalFinders[KEY_GLOBAL_SCAN_URL] = {
                    findMethod {
                        matcher {
                            modifiers(Modifier.STATIC)
                            paramCount(1)
                            paramTypes(Boolean::class.javaPrimitiveType!!)
                            returnType(String::class.java)
                            usingStrings("pad_call_back.htm", "FEShowFoldByPadTips")
                        }
                    }.singleUniqueOrNull()?.toDexMethod()
                }
                optionalFinders[KEY_GLOBAL_SCAN_URL_LEGACY] = {
                    findMethod {
                        matcher {
                            modifiers(Modifier.STATIC)
                            paramCount(0)
                            returnType(String::class.java)
                            usingStrings("pad_call_back.htm")
                        }
                    }.singleUniqueOrNull()?.toDexMethod()
                }
            }
            val resolved = cache.findOrLoadBatch(
                classLoader = context.classLoader,
                finders = mapOf(
                    KEY_FOLDABLE to {
                        findMethod {
                            searchPackages("com.alibaba.android.dingtalkbase.foldable")
                            matcher {
                                modifiers(Modifier.STATIC)
                                paramCount(1)
                                paramTypes(Activity::class.java)
                                returnType(Boolean::class.javaPrimitiveType!!)
                                usingStrings("isMultiLoginFoldableDevice")
                            }
                        }.singleUnique().toDexMethod()
                    },
                ),
                optionalFinders = optionalFinders,
            )

            resolved.methods[KEY_FOLDABLE]?.let { method ->
                runCatching { module.hookToReturn(method, true, protective = true) }
                    .onFailure { module.log(Log.WARN, TAG, "DingTalk foldable hook failed: ${it.message}") }
            }
            resolved.optionalMethods[KEY_SCAN_FLAG]?.let { method ->
                runCatching { module.hookToReturn(method, true, protective = true) }
                    .onFailure { module.log(Log.WARN, TAG, "DingTalk scan flag hook failed: ${it.message}") }
            }
            resolved.optionalMethods[KEY_SCAN_LAUNCHER]?.let { method ->
                runCatching { hookScanLoginLauncher(module, method) }
                    .onFailure { module.log(Log.WARN, TAG, "DingTalk scan launcher hook failed: ${it.message}") }
            }
            if (checkGlobalScanUrl) {
                resolved.optionalMethods[KEY_GLOBAL_SCAN_URL]?.let { method ->
                    runCatching { hookGlobalScanLoginUrl(module, method) }
                        .onFailure { module.log(Log.WARN, TAG, "DingTalk global URL hook failed: ${it.message}") }
                }
                resolved.optionalMethods[KEY_GLOBAL_SCAN_URL_LEGACY]?.let { method ->
                    runCatching { hookGlobalScanLoginUrl(module, method) }
                        .onFailure { module.log(Log.WARN, TAG, "DingTalk legacy global URL hook failed: ${it.message}") }
                }
            }

            val hideOverlayMethod = resolved.optionalMethods[KEY_THIRD_PARTY_HIDE]
            resolved.optionalMethods[KEY_THIRD_PARTY_SCAN]?.let { method ->
                runCatching { hookThirdPartyListener(module, method, hideOverlayMethod) }
                    .onFailure { module.log(Log.WARN, TAG, "DingTalk 3p scan hook failed: ${it.message}") }
            }
            resolved.optionalMethods[KEY_THIRD_PARTY_CONF]?.let { method ->
                runCatching { hookThirdPartyListener(module, method, hideOverlayMethod) }
                    .onFailure { module.log(Log.WARN, TAG, "DingTalk 3p conf hook failed: ${it.message}") }
            }
        }
    }
}
