package io.github.ezta23x.impadultra.hook

import android.util.Log
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.kavaref.extension.toClassOrNull
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.afterApplicationAttach
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.hookAllToReturn
import io.github.ezta23x.impadultra.core.isIgnoredAuxProcess
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Modifier

internal class XhsHooker : AppHooker {

    override val name: String = "Xiaohongshu"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.XHS"
        private const val PAD_DEVICE_TYPE = "pad"
        private const val DEVICE_INFO_CONTAINER = "com.xingin.adaptation.device.DeviceInfoContainer"
    }

    override fun matchesPackage(packageName: String): Boolean =
        matchesPackageFamily(packageName, "com.xingin.xhs")

    override fun matchesClassLoader(classLoader: ClassLoader?): Boolean =
        classLoader.hasAnyClass(
            DEVICE_INFO_CONTAINER,
            "com.xingin.xhs.index.v2.IndexActivityV2",
        )

    override fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    ) {
        if (isIgnoredAuxProcess(processName)) {
            return
        }
        if (DEVICE_INFO_CONTAINER.toClassOrNull(param.classLoader) != null) {
            installHooks(module, param.classLoader)
            return
        }

        module.afterApplicationAttach(param.classLoader, TAG) { context ->
            installHooks(module, context.classLoader)
        }
    }

    private fun installHooks(module: XposedModule, classLoader: ClassLoader) {
        runCatching {
            val clazz = DEVICE_INFO_CONTAINER.toClassOrNull(classLoader) ?: run {
                module.log(Log.WARN, TAG, "XHS DeviceInfoContainer not found")
                return
            }
            installHooksForClass(module, clazz)
        }.onFailure {
            module.log(Log.ERROR, TAG, "Failed to install XHS hooks: ${it.stackTraceToString()}")
        }
    }

    internal fun installHooksForClass(module: XposedModule, clazz: Class<*>) {
        val isHookable: (java.lang.reflect.Method) -> Boolean = { method ->
            !Modifier.isAbstract(method.modifiers) &&
                !Modifier.isNative(method.modifiers) &&
                !method.isBridge &&
                !method.isSynthetic
        }
        clazz.resolve().optional(true).run {
            val deviceTypeMethods = runCatching {
                method {
                    name("getDeviceType")
                    emptyParameters()
                    returnType(String::class)
                }.map { it.self }.filter(isHookable)
            }.getOrDefault(emptyList())
            val savedDeviceTypeMethods = runCatching {
                method {
                    name("getSavedDeviceType")
                    emptyParameters()
                    returnType(String::class)
                }.map { it.self }.filter(isHookable)
            }.getOrDefault(emptyList())
            val predictPadMethods = runCatching {
                method {
                    name("predictPad")
                    emptyParameters()
                }.map { it.self }.filter {
                    isHookable(it) && (
                        it.returnType == Boolean::class.javaPrimitiveType ||
                            it.returnType == Boolean::class.javaObjectType
                        )
                }
            }.getOrDefault(emptyList())
            val updateCloudMethods = runCatching {
                method {
                    name("updateCloudDeviceType")
                    parameters(String::class)
                }.map { it.self }.filter(isHookable)
            }.getOrDefault(emptyList())

            runCatching { module.hookAllToReturn(deviceTypeMethods, PAD_DEVICE_TYPE, protective = true) }
                .onFailure { module.log(Log.WARN, TAG, "XHS getDeviceType hook failed: ${it.message}") }
            runCatching { module.hookAllToReturn(savedDeviceTypeMethods, PAD_DEVICE_TYPE, protective = true) }
                .onFailure { module.log(Log.WARN, TAG, "XHS getSavedDeviceType hook failed: ${it.message}") }
            runCatching { module.hookAllToReturn(predictPadMethods, true, protective = true) }
                .onFailure { module.log(Log.WARN, TAG, "XHS predictPad hook failed: ${it.message}") }
            updateCloudMethods.forEach { method ->
                runCatching {
                    module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            chain.proceed(arrayOf<Any>(PAD_DEVICE_TYPE))
                        }
                }.onFailure {
                    module.log(Log.WARN, TAG, "XHS updateCloudDeviceType hook failed ($method): ${it.message}")
                }
            }

            module.log(
                Log.INFO,
                TAG,
                "Installed XHS pad hooks: getDeviceType=${deviceTypeMethods.size}, " +
                    "getSavedDeviceType=${savedDeviceTypeMethods.size}, " +
                    "predictPad=${predictPadMethods.size}, " +
                    "updateCloudDeviceType=${updateCloudMethods.size}",
            )
        }
    }
}
