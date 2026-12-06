package io.github.ezta23x.impadultra.hook

import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.kavaref.extension.toClassOrNull
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.afterApplicationAttach
import io.github.ezta23x.impadultra.core.hookAllToReturn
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

        internal fun hookServiceImpl(
            module: XposedModule,
            classLoader: ClassLoader,
            includeIsPad: Boolean = false,
        ): Int {
            var hookedCount = 0
            for (className in SERVICE_IMPL_CLASSES) {
                val serviceImpl = className.toClassOrNull(classLoader) ?: continue
                val methods = runCatching {
                    serviceImpl
                        .resolve()
                        .optional(true)
                        .method {
                            name { it.startsWith("isAndroidPad") || (includeIsPad && it == "isPad") }
                            emptyParameters()
                            returnType(Boolean::class)
                        }.map { it.self }.filter {
                            !Modifier.isAbstract(it.modifiers) &&
                                !Modifier.isNative(it.modifiers) &&
                                !it.isBridge &&
                                !it.isSynthetic
                        }
                }.getOrDefault(emptyList())
                module.hookAllToReturn(
                    methods = methods,
                    value = true,
                    protective = true,
                )
                hookedCount += methods.size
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
