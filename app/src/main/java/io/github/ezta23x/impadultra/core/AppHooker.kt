package io.github.ezta23x.impadultra.core

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * Contract for a target host application adapter.
 */
internal interface AppHooker {
    val name: String

    fun matchesPackage(packageName: String): Boolean = false

    fun matchesClassLoader(classLoader: ClassLoader?): Boolean = false

    fun hook(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam,
        processName: String?,
    )
}

internal fun ClassLoader?.hasAnyClass(vararg classNames: String): Boolean {
    val loader = this ?: return false
    return classNames.any { name ->
        runCatching { Class.forName(name, false, loader) }.isSuccess
    }
}

internal fun matchesPackageFamily(packageName: String?, basePackage: String): Boolean {
    if (packageName.isNullOrEmpty() || basePackage.isEmpty()) return false
    var offset = 0
    val len = packageName.length
    val blen = basePackage.length
    while (offset <= len - blen) {
        val idx = packageName.indexOf(basePackage, offset)
        if (idx < 0) return false
        val prevOk = idx == 0 || !packageName[idx - 1].let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
        val nextIdx = idx + blen
        val nextOk = nextIdx >= len || !packageName[nextIdx].let { it in 'a'..'z' || it in 'A'..'Z' }
        if (prevOk && nextOk) return true
        offset = idx + 1
    }
    return false
}
