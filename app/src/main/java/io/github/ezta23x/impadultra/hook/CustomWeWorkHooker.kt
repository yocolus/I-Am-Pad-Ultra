package io.github.ezta23x.impadultra.hook

import android.util.Log
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.DexMethodCache
import io.github.ezta23x.impadultra.core.afterApplicationAttach
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.hookDexMethodToReturn
import io.github.ezta23x.impadultra.core.isIgnoredAuxProcess
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Modifier

internal class CustomWeWorkHooker : AppHooker {

    override val name: String = "CustomWeWork"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.CustomWeWork"

        @Suppress("SpellCheckingInspection")
        private val customPackages = setOf(
            "com.airchina.wecompro",
            "com.zwfw.YueZhengYi",
            "com.cscec.portal",
            "cn.powerchina.pact",
            "com.tencent.weworklocal",
        )
    }

    override fun matchesPackage(packageName: String): Boolean =
        customPackages.any { matchesPackageFamily(packageName, it) }

    override fun matchesClassLoader(classLoader: ClassLoader?): Boolean =
        classLoader.hasAnyClass(
            "com.tencent.wework.common.utils.WwUtil",
            "com.tencent.wework.launch.WwApplication",
            "com.tencent.weworklocal.foundation.impl.WeworkServiceImpl",
            "com.tencent.weworklocal.foundation.logic.Application",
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
            val cache = DexMethodCache(module, context)
            val wwUtilHooked = runCatching {
                module.hookDexMethodToReturn(cache, "m_cw1", context.classLoader, true, protective = true) {
                    findMethod {
                        searchPackages("com.tencent.wework.common.utils")
                        matcher {
                            declaredClass("com.tencent.wework.common.utils.WwUtil")
                            returnType(Boolean::class.javaPrimitiveType!!)
                            paramCount(0)
                            modifiers(Modifier.STATIC)
                            usingStrings(
                                "isPadJudge",
                                "isPadWhiteListFromServer", "isPadBlackListFromServer",
                                "isPadWhiteListFromLocal", "isPadBlackListFromLocal",
                            )
                        }
                    }.singleOrNull()?.toDexMethod()
                        ?: findMethod {
                            searchPackages("com.tencent.wework.common.utils")
                            matcher {
                                declaredClass("com.tencent.wework.common.utils.WwUtil")
                                returnType(Boolean::class.javaPrimitiveType!!)
                                paramCount(0)
                                modifiers(Modifier.STATIC)
                                usingStrings("isPadJudge confirm no pad")
                            }
                        }.singleOrNull()?.toDexMethod()
                        ?: findMethod {
                            searchPackages("com.tencent.wework.common.utils")
                            matcher {
                                declaredClass("com.tencent.wework.common.utils.WwUtil")
                                name("isPad")
                                returnType(Boolean::class.javaPrimitiveType!!)
                                paramCount(0)
                                modifiers(Modifier.STATIC)
                            }
                        }.single().toDexMethod()
                }
                true
            }.getOrElse { err ->
                module.log(Log.WARN, TAG, "CustomWeWork WwUtil hook failed, falling back to WeworkServiceImpl: ${err.message}")
                false
            }
            // Also hook WeworkServiceImpl.isAndroidPad* (needed by WeWork Local independent-Pad QR
            // getDeviceType() -> 0x00020003), and include isPad() / isAndroidPadDeviceType() fallbacks
            // if WwUtil lookup failed.
            WeWorkHooker.hookServiceImpl(module, context.classLoader, includeIsPad = !wwUtilHooked)
        }
    }
}
