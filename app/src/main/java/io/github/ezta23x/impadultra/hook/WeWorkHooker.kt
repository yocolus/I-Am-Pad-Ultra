package io.github.ezta23x.impadultra.hook

import android.util.Log
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.kavaref.extension.toClassOrNull
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.afterApplicationAttach
import io.github.ezta23x.impadultra.core.hookToReturn
import io.github.ezta23x.impadultra.core.isIgnoredAuxProcess
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Modifier

internal class WeWorkHooker : AppHooker {

    override val name: String = "WeWork"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.WeWork"
        private val SERVICE_IMPL_CLASSES = listOf(
            "com.tencent.wework.foundation.impl.WeworkServiceImpl",
            "com.tencent.weworklocal.foundation.impl.WeworkServiceImpl",
        )
        private val APPLICATION_CLASSES = listOf(
            "com.tencent.weworklocal.foundation.logic.Application",
            "com.tencent.wework.foundation.logic.Application",
        )
        private val LAUNCH_API_CLASSES = listOf(
            "com.tencent.weworklocal.launch.LaunchApiImpl",
            "com.tencent.wework.launch.LaunchApiImpl",
        )

        private fun hookBooleanNoArgMethods(
            module: XposedModule,
            classLoader: ClassLoader,
            classNames: List<String>,
            namePredicate: (String) -> Boolean,
        ): Int {
            var hookedCount = 0
            for (className in classNames) {
                val targetClass = className.toClassOrNull(classLoader) ?: continue
                val methods = runCatching {
                    targetClass
                        .resolve()
                        .optional(true)
                        .method {
                            name(namePredicate)
                            emptyParameters()
                            returnType(Boolean::class)
                        }.map { it.self }.filter {
                            !Modifier.isAbstract(it.modifiers) &&
                                !Modifier.isNative(it.modifiers) &&
                                !it.isBridge &&
                                !it.isSynthetic
                        }
                }.getOrDefault(emptyList())
                for (method in methods) {
                    runCatching {
                        module.hookToReturn(method = method, value = true, protective = true)
                        hookedCount++
                    }.onFailure { err ->
                        module.log(
                            Log.WARN,
                            TAG,
                            "Failed to hook ${method.declaringClass.name}.${method.name}: ${err.message}",
                        )
                    }
                }
            }
            return hookedCount
        }

        internal fun hookServiceImpl(
            module: XposedModule,
            classLoader: ClassLoader,
            includeIsPad: Boolean = false,
        ): Int {
            var hookedCount = hookBooleanNoArgMethods(module, classLoader, SERVICE_IMPL_CLASSES) {
                it.startsWith("isAndroidPad") || (includeIsPad && it == "isPad")
            }
            if (includeIsPad) {
                hookedCount += hookBooleanNoArgMethods(module, classLoader, APPLICATION_CLASSES) {
                    it == "isPad"
                }
                hookedCount += hookBooleanNoArgMethods(module, classLoader, LAUNCH_API_CLASSES) {
                    it == "isAndroidPadDeviceType"
                }
            }
            return hookedCount
        }
    }

    override fun matchesPackage(packageName: String): Boolean =
        matchesPackageFamily(packageName, "com.tencent.wework")

    override fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    ) {
        if (isIgnoredAuxProcess(processName)) {
            return
        }
        module.afterApplicationAttach(param.classLoader, TAG) { context ->
            hookServiceImpl(module, context.classLoader)
        }
    }
}
