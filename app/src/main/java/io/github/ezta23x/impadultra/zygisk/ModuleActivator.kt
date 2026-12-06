package io.github.ezta23x.impadultra.zygisk

import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Proxy

/**
 * Bootstraps [io.github.ezta23x.impadultra.HookEntrance] in Zygisk mode by attaching
 * [EmbeddedXposedInterface] and driving both `onModuleLoaded` and `onPackageReady`.
 */
object ModuleActivator {

    private const val TAG = "ModuleActivator"
    private const val HOOK_ENTRANCE = "io.github.ezta23x.impadultra.HookEntrance"

    @JvmStatic
    fun start(
        embedded: EmbeddedXposedInterface,
        appInfo: ApplicationInfo,
        hostLoader: ClassLoader,
        processName: String? = null,
        diagLogEnabled: Boolean = false,
    ): Boolean {
        return try {
            val moduleLoader = ModuleActivator::class.java.classLoader
                ?: error("no module ClassLoader")

            Log.i(TAG, "loading $HOOK_ENTRANCE with ${moduleLoader.javaClass.name}")
            val entranceClass = moduleLoader.loadClass(HOOK_ENTRANCE)
            val entrance = entranceClass.getDeclaredConstructor().newInstance() as XposedModuleInterface

            val wrapper = entrance as io.github.libxposed.api.XposedInterfaceWrapper
            wrapper.attachFramework(embedded)

            val resolvedProc = processName?.takeIf { it.isNotBlank() } ?: appInfo.processName ?: appInfo.packageName
            if (diagLogEnabled) {
                embedded.attachDiagLogDir(appInfo.dataDir, resolvedProc)
            }
            val loadedParam = synthesizeModuleLoadedParam(resolvedProc, moduleLoader)
            entrance.onModuleLoaded(loadedParam)

            val readyParam = synthesizePackageReadyParam(appInfo, hostLoader, moduleLoader)
            entrance.onPackageReady(readyParam)

            Log.i(TAG, "impadultra module started for ${appInfo.packageName} (process=$resolvedProc)")
            embedded.recordDiagLine(Log.INFO, TAG, "started pkg=${appInfo.packageName} proc=$resolvedProc")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "failed to activate module", t)
            embedded.recordDiagLine(Log.ERROR, TAG, "activate failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun synthesizeModuleLoadedParam(
        processName: String,
        ifaceLoader: ClassLoader,
    ): XposedModuleInterface.ModuleLoadedParam {
        return Proxy.newProxyInstance(
            ifaceLoader,
            arrayOf(XposedModuleInterface.ModuleLoadedParam::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "ImpPadUltraModuleLoadedParam{$processName}"
                "hashCode" -> processName.hashCode()
                "equals" -> (args?.firstOrNull() === proxy)
                "getProcessName" -> processName
                "isSystemServer" -> java.lang.Boolean.FALSE
                else -> null
            }
        } as XposedModuleInterface.ModuleLoadedParam
    }

    private fun synthesizePackageReadyParam(
        appInfo: ApplicationInfo,
        hostLoader: ClassLoader,
        ifaceLoader: ClassLoader,
    ): XposedModuleInterface.PackageReadyParam {
        val pkg = appInfo.packageName.orEmpty()
        return Proxy.newProxyInstance(
            ifaceLoader,
            arrayOf(XposedModuleInterface.PackageReadyParam::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "ImpPadUltraPackageReadyParam{$pkg}"
                "hashCode" -> pkg.hashCode()
                "equals" -> (args?.firstOrNull() === proxy)
                "getPackageName" -> pkg
                "getApplicationInfo" -> appInfo
                "getClassLoader", "getDefaultClassLoader" -> hostLoader
                "isFirstPackage" -> java.lang.Boolean.TRUE
                "getAppComponentFactory" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    appInfo.appComponentFactory
                } else {
                    null
                }
                else -> null
            }
        } as XposedModuleInterface.PackageReadyParam
    }
}
