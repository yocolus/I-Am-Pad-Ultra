@file:Suppress("unused")

package io.github.ezta23x.impadultra.zygisk

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import androidx.annotation.Keep
import io.github.ezta23x.impadultra.bridge.IHookBridge
import io.github.ezta23x.impadultra.core.ZygiskRuntimeInfo
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zygisk JVM entry point (impadultra edition).
 *
 * Called from Rust postAppSpecialize:
 *   ZygiskEntry.init(processName, dexKitRegistered, diagLogEnabled)
 */
@Keep
object ZygiskEntry {

    private const val TAG = "ImpZygiskEntry"
    private val entryLock = Any()
    private val moduleStarted = AtomicBoolean(false)
    private val activatedPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hookedFactories: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

    @JvmStatic
    @Keep
    fun init(
        processName: String,
        dexKitRegistered: Boolean,
        diagLogEnabled: Boolean,
    ) {
        synchronized(entryLock) {
            if (moduleStarted.get()) return

            try {
                Log.i(TAG, "init process=$processName dexKitRegistered=$dexKitRegistered diagLog=$diagLogEnabled")

                val targetRoot = processName.substringBefore(':')
                if (targetRoot.isBlank()) {
                    Log.w(TAG, "blank process name, skip")
                    return
                }

                ZygiskRuntimeInfo.processName = processName
                ZygiskRuntimeInfo.dexKitRegistered = dexKitRegistered

                check(nativeInitialize()) { "failed to init ART hook runtime" }

                val bridge: IHookBridge = ArtHookBridge()
                val embedded = EmbeddedXposedInterface(bridge)

                var bootstrapHooks = 0

                runCatching {
                    val loadedApk = Class.forName("android.app.LoadedApk")
                    val createAppFactory = loadedApk.getDeclaredMethod(
                        "createAppFactory",
                        ApplicationInfo::class.java,
                        ClassLoader::class.java,
                    )
                    createAppFactory.makeAccessibleCompat()

                    bridge.hookMethod(
                        createAppFactory,
                        object : IHookBridge.IMemberHookCallback {
                            override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) = Unit

                            override fun afterHookedMember(param: IHookBridge.IMemberHookParam) {
                                if (param.throwable != null) return
                                val ai = param.args.getOrNull(0) as? ApplicationInfo ?: return
                                if (ai.packageName != targetRoot) return
                                val factory = param.result ?: return
                                installFinalClassLoaderHook(
                                    bridge = bridge,
                                    embedded = embedded,
                                    appComponentFactory = factory,
                                    targetRoot = targetRoot,
                                    processName = processName,
                                    diagLogEnabled = diagLogEnabled,
                                )
                            }
                        },
                        priority = 10000,
                    )
                    bootstrapHooks++
                }.onFailure {
                    Log.w(TAG, "LoadedApk.createAppFactory bootstrap hook unavailable: ${it.message}")
                }

                runCatching {
                    val newApp = Instrumentation::class.java.getDeclaredMethod(
                        "newApplication",
                        ClassLoader::class.java,
                        String::class.java,
                        Context::class.java,
                    )
                    newApp.makeAccessibleCompat()

                    bridge.hookMethod(
                        newApp,
                        object : IHookBridge.IMemberHookCallback {
                            override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                                val cl = param.args.getOrNull(0) as? ClassLoader ?: return
                                val ctx = param.args.getOrNull(2) as? Context ?: return
                                activateOnce(
                                    embedded = embedded,
                                    ai = ctx.applicationInfo,
                                    hostLoader = cl,
                                    targetRoot = targetRoot,
                                    processName = processName,
                                    diagLogEnabled = diagLogEnabled,
                                )
                            }

                            override fun afterHookedMember(param: IHookBridge.IMemberHookParam) = Unit
                        },
                        priority = 10000,
                    )
                    bootstrapHooks++
                }.onFailure {
                    Log.w(TAG, "Instrumentation.newApplication bootstrap hook unavailable: ${it.message}")
                }

                runCatching {
                    val callOnCreate = Instrumentation::class.java.getDeclaredMethod(
                        "callApplicationOnCreate",
                        Application::class.java,
                    )
                    callOnCreate.makeAccessibleCompat()

                    bridge.hookMethod(
                        callOnCreate,
                        object : IHookBridge.IMemberHookCallback {
                            override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) {
                                val app = param.args.getOrNull(0) as? Application ?: return
                                val prev = ZygiskRuntimeInfo.currentApplicationOnCreate.get()
                                ZygiskRuntimeInfo.currentApplicationOnCreate.set(WeakReference(app))
                                try {
                                    activateOnce(
                                        embedded = embedded,
                                        ai = app.applicationInfo,
                                        hostLoader = app.classLoader,
                                        targetRoot = targetRoot,
                                        processName = processName,
                                        diagLogEnabled = diagLogEnabled,
                                    )
                                } finally {
                                    if (prev == null) {
                                        ZygiskRuntimeInfo.currentApplicationOnCreate.remove()
                                    } else {
                                        ZygiskRuntimeInfo.currentApplicationOnCreate.set(prev)
                                    }
                                }
                            }

                            override fun afterHookedMember(param: IHookBridge.IMemberHookParam) = Unit
                        },
                        priority = 10000,
                    )
                    bootstrapHooks++
                }.onFailure {
                    Log.w(TAG, "Instrumentation.callApplicationOnCreate bootstrap hook unavailable: ${it.message}")
                }

                check(bootstrapHooks > 0) { "no Zygisk bootstrap hooks registered" }
                moduleStarted.set(true)
            } catch (t: Throwable) {
                moduleStarted.set(false)
                Log.e(TAG, "init failed", t)
            }
        }
    }

    @JvmStatic
    internal fun resetForTesting() {
        moduleStarted.set(false)
        activatedPackages.clear()
        hookedFactories.clear()
    }

    internal fun activateOnce(
        embedded: EmbeddedXposedInterface,
        ai: ApplicationInfo?,
        hostLoader: ClassLoader?,
        targetRoot: String,
        processName: String,
        diagLogEnabled: Boolean,
        starter: (EmbeddedXposedInterface, ApplicationInfo, ClassLoader, String, Boolean) -> Boolean = ModuleActivator::start,
    ) {
        if (ai == null || hostLoader == null || ai.packageName != targetRoot) return
        if (!activatedPackages.add(targetRoot)) return
        val ok = try {
            starter(embedded, ai, hostLoader, processName, diagLogEnabled)
        } catch (t: Throwable) {
            Log.e(TAG, "activateOnce failed for $targetRoot", t)
            false
        }
        if (!ok) {
            activatedPackages.remove(targetRoot)
        }
    }

    private fun installFinalClassLoaderHook(
        bridge: IHookBridge,
        embedded: EmbeddedXposedInterface,
        appComponentFactory: Any,
        targetRoot: String,
        processName: String,
        diagLogEnabled: Boolean,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val factoryClass = appComponentFactory.javaClass
        if (!hookedFactories.add(factoryClass)) return
        try {
            val instantiateClassLoader = factoryClass.getMethod(
                "instantiateClassLoader",
                ClassLoader::class.java,
                ApplicationInfo::class.java,
            )
            instantiateClassLoader.makeAccessibleCompat()

            bridge.hookMethod(
                instantiateClassLoader,
                object : IHookBridge.IMemberHookCallback {
                    override fun beforeHookedMember(param: IHookBridge.IMemberHookParam) = Unit

                    override fun afterHookedMember(param: IHookBridge.IMemberHookParam) {
                        if (param.throwable != null) return
                        val ai = param.args.getOrNull(1) as? ApplicationInfo ?: return
                        val hostLoader = param.result as? ClassLoader ?: return
                        activateOnce(embedded, ai, hostLoader, targetRoot, processName, diagLogEnabled)
                    }
                },
                priority = 10,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "failed to hook instantiateClassLoader", t)
        }
    }

    @JvmStatic
    private external fun nativeInitialize(): Boolean
}
