package io.github.ezta23x.impadultra.hook

import android.content.Context
import android.util.Log
import io.github.ezta23x.impadultra.BuildConfig
import io.github.ezta23x.impadultra.core.AppHooker
import io.github.ezta23x.impadultra.core.DexMethodCache
import io.github.ezta23x.impadultra.core.afterApplicationAttach
import io.github.ezta23x.impadultra.core.hasAnyClass
import io.github.ezta23x.impadultra.core.hookDexMethodToReturn
import io.github.ezta23x.impadultra.core.matchesPackageFamily
import io.github.ezta23x.impadultra.core.singleUnique
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Modifier

internal class PddHooker : AppHooker {

    override val name: String = "Pinduoduo"

    companion object {
        private const val TAG = "${BuildConfig.APPLICATION_ID}.PDD"
    }

    override fun matchesPackage(packageName: String): Boolean =
        matchesPackageFamily(packageName, "com.xunmeng.pinduoduo")

    override fun matchesClassLoader(classLoader: ClassLoader?): Boolean =
        classLoader.hasAnyClass(
            "com.xunmeng.pinduoduo.ui.activity.MainFrameActivity",
            "com.xunmeng.pinduoduo.ui.activity.HomeActivity",
            "com.xunmeng.pinduoduo.basekit.BaseApplication",
        )

    override fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    ) {
        if (processName != null && processName.contains(':')) {
            return
        }

        module.afterApplicationAttach(param.classLoader, TAG) { context ->
            val cache = DexMethodCache(module, context)
            val classLoader = context.classLoader

            runCatching {
                module.hookDexMethodToReturn(
                    cache = cache,
                    cacheKey = "m_p1",
                    classLoader = classLoader,
                    value = true,
                    protective = true,
                ) {
                    val matches = findMethod {
                        matcher {
                            modifiers(Modifier.PUBLIC or Modifier.STATIC)
                            returnType(Boolean::class.javaPrimitiveType!!)
                            paramTypes(Context::class.java)
                            usingEqStrings("ro.build.characteristics", "tablet")
                        }
                    }
                    module.log(Log.INFO, TAG, "PDD pad decision candidates=${matches.size}")
                    matches.singleUnique().toDexMethod()
                }
            }.onFailure {
                module.log(Log.WARN, TAG, "PDD pad decision hook failed (ignored): ${it.message}")
            }
        }
    }
}
