package io.github.ezta23x.impadultra.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import io.github.ezta23x.impadultra.BuildConfig
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * File-backed, host-version-aware cache for resolved DexKit method descriptors.
 *
 * Stores descriptors inside Android's `code_cache` directory using a neutral
 * filename (`.oat_profile_meta`) instead of `shared_prefs`, so Android's "Clear Cache"
 * cleanly resets it and security SDKs scanning `shared_prefs` do not see module
 * identifiers. Closes [DexKitBridge] immediately on cache misses to free native memory.
 */
internal class DexMethodCache private constructor(
    private val cacheFile: File?,
    private val hostFingerprint: String,
    private val logger: (Int, String, String) -> Unit,
) {
    constructor(module: XposedModule, context: Context) : this(
        cacheFile = resolveCodeCacheDir(context)?.let { File(it, CACHE_FILE_NAME) },
        hostFingerprint = computeHostFingerprint(context),
        logger = { priority, tag, msg -> module.log(priority, tag, msg) },
    ) {
        cleanupLegacyTraces(context)
    }

    companion object {
        private const val TAG = "DexMethodCache"
        internal const val CACHE_FILE_NAME = ".oat_profile_meta"
        internal const val LOCK_FILE_NAME = ".oat_profile_meta.lock"
        internal const val DIAG_LOG_FILE_NAME = ".oat_profile_log"
        internal const val DIAG_LOG_LOCK_FILE_NAME = ".oat_profile_log.lock"
        private const val KEY_FINGERPRINT = "_fp"
        internal const val EMPTY_LIST_SENTINEL = "_empty_"
        internal const val OPTIONAL_ABSENT_SENTINEL = "_absent_"
        private val processLocks = ConcurrentHashMap<String, Any>()

        private fun processLockFor(file: File?): Any {
            if (file == null) return Any()
            val lockTarget = file.parentFile?.let { File(it, LOCK_FILE_NAME) } ?: file
            val key = runCatching { lockTarget.canonicalPath }.getOrDefault(lockTarget.absolutePath)
            return processLocks.computeIfAbsent(key) { Any() }
        }

        internal fun encodeExecutableDescriptors(descriptors: List<String>): String =
            if (descriptors.isEmpty()) EMPTY_LIST_SENTINEL else descriptors.joinToString("|")

        internal fun decodeExecutableDescriptors(raw: String): List<String>? = when {
            raw.isBlank() -> null
            raw == EMPTY_LIST_SENTINEL -> emptyList()
            else -> raw.split('|').filter { it.isNotBlank() }
        }

        internal fun forTesting(
            cacheDir: File,
            hostFingerprint: String,
            logger: (Int, String, String) -> Unit = { _, _, _ -> },
        ): DexMethodCache = DexMethodCache(
            cacheFile = File(cacheDir, CACHE_FILE_NAME),
            hostFingerprint = hostFingerprint,
            logger = logger,
        )

        internal fun cleanupLegacyTraces(
            dataDir: String?,
            removeMethodCache: Boolean = false,
            removeDiagLog: Boolean = false,
        ) {
            runCatching {
                val dir = dataDir?.takeIf { it.isNotBlank() } ?: return
                val root = File(dir)
                val codeCache = File(root, "code_cache")
                val sharedPrefs = File(root, "shared_prefs")

                if (removeMethodCache) {
                    File(codeCache, CACHE_FILE_NAME).takeIf { it.exists() }?.delete()
                    File(codeCache, LOCK_FILE_NAME).takeIf { it.exists() }?.delete()
                }
                if (removeDiagLog) {
                    File(codeCache, DIAG_LOG_FILE_NAME).takeIf { it.exists() }?.delete()
                    File(codeCache, DIAG_LOG_LOCK_FILE_NAME).takeIf { it.exists() }?.delete()
                }
                codeCache.listFiles()?.forEach { file ->
                    if (file.name.startsWith(".oat_rt_")) {
                        file.delete()
                    }
                }
                listOf(
                    "IAMPAD_dexkit.xml",
                    "IAMPAD_dexkit.bak",
                    "IM_PAD_ULTRA_dexkit.xml",
                    "IM_PAD_ULTRA_dexkit.bak",
                ).forEach { name ->
                    File(sharedPrefs, name).takeIf { it.exists() }?.delete()
                }
                File(root, "files/impad").takeIf { it.exists() }?.deleteRecursively()
                if (ZygiskRuntimeInfo.processName == null) {
                    File(root, "files/mmkv").listFiles()?.forEach { f ->
                        if (f.name.startsWith(".mmkv_rt_")) {
                            f.delete()
                        }
                    }
                }
            }
        }

        private fun cleanupLegacyTraces(context: Context) {
            cleanupLegacyTraces(context.applicationInfo?.dataDir, removeMethodCache = false)
        }

        private fun resolveCodeCacheDir(context: Context): File? = runCatching {
            val dir = context.codeCacheDir ?: File(context.applicationInfo.dataDir, "code_cache")
            if (!dir.exists()) {
                dir.mkdirs()
            }
            dir.takeIf { it.isDirectory }
        }.getOrNull()

        internal fun computeTinkerStamp(dataDir: File?): String {
            if (dataDir == null) return "0"
            return runCatching {
                val tinkerDir = File(dataDir, "tinker")
                if (!tinkerDir.isDirectory) return@runCatching "0"
                val patchInfoFile = File(tinkerDir, "patch.info")
                val patchInfoSig = if (patchInfoFile.isFile && patchInfoFile.length() <= 64 * 1024L) {
                    runCatching {
                        val parsed = Properties()
                        patchInfoFile.inputStream().buffered().use { parsed.load(it) }
                        val tracked = listOf("old", "new", "is_remove_new_version")
                            .mapNotNull { key ->
                                parsed.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }?.let { "$key=$it" }
                            }
                        if (tracked.isNotEmpty()) {
                            tracked.joinToString("|")
                        } else {
                            parsed.stringPropertyNames()
                                .sorted()
                                .joinToString("|") { key -> "$key=${parsed.getProperty(key).orEmpty().trim()}" }
                        }
                    }.getOrDefault("")
                } else {
                    ""
                }
                val patchDirs = tinkerDir.listFiles()
                    ?.asSequence()
                    ?.filter { it.isDirectory && it.name.startsWith("patch-") }
                    ?.map { it.name }
                    ?.sorted()
                    ?.joinToString("|")
                    .orEmpty()
                if (patchInfoSig.isEmpty() && patchDirs.isEmpty()) {
                    return@runCatching "0"
                }
                "$patchInfoSig\n$patchDirs".hashCode().toUInt().toString(16)
            }.getOrDefault("0")
        }

        private fun computeHostFingerprint(context: Context): String {
            val dataDir = context.applicationInfo?.dataDir?.takeIf { it.isNotBlank() }?.let(::File)
            val tinkerStamp = computeTinkerStamp(dataDir)

            val pkgIdentity = runCatching {
                val pm = context.packageManager
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(context.packageName, 0)
                }
                val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
                "${versionCode}_${info.lastUpdateTime}"
            }.getOrNull()

            if (pkgIdentity != null) {
                return "${pkgIdentity}_${tinkerStamp}_${BuildConfig.VERSION_CODE}_${BuildConfig.VERSION_NAME}"
            }

            val apkIdentity = runCatching {
                val apk = File(context.applicationInfo.sourceDir)
                "${apk.length()}_${apk.lastModified()}"
            }.getOrDefault("unknown")

            return "${apkIdentity}_${tinkerStamp}_${BuildConfig.VERSION_CODE}_${BuildConfig.VERSION_NAME}"
        }
    }

    private val lock: Any = processLockFor(cacheFile)
    private val props = Properties()
    private val dirtyEntries = LinkedHashMap<String, String>()
    private val removedKeys = LinkedHashSet<String>()

    @Volatile
    private var initialized = false

    fun findOrLoad(
        cacheKey: String,
        classLoader: ClassLoader,
        finder: DexKitBridge.() -> DexMethod,
    ): Method = synchronized(lock) {
        ensureLoaded()
        loadCachedMethod(cacheKey, classLoader)?.let { return it }

        DexKitLoader.ensureLoaded()
        val foundMethod = DexKitBridge.create(classLoader, true).use { bridge ->
            bridge.finder()
        }
        val method = foundMethod.getMethodInstance(classLoader)
        putAndFlush(cacheKey, foundMethod.serialize())
        logger(Log.DEBUG, TAG, "Resolved [$cacheKey]: $method")
        return method
    }

    internal data class ResolvedMethods(
        val methods: Map<String, Method>,
        val optionalMethods: Map<String, Method?>,
    )

    internal data class ResolvedHooks(
        val methods: Map<String, Method>,
        val optionalMethods: Map<String, Method?>,
        val callers: List<Executable>,
    )

    private class PartitionedTargets(
        val resolved: Map<String, Method>,
        val missing: Map<String, DexKitBridge.() -> DexMethod>,
        val resolvedOptional: Map<String, Method?>,
        val missingOptional: Map<String, DexKitBridge.() -> DexMethod?>,
    )

    /**
     * Resolves required [finders] and [optionalFinders], caching both in `.oat_profile_meta`
     * under a single [DexKitBridge] session on any cache miss.
     */
    fun findOrLoadBatch(
        classLoader: ClassLoader,
        finders: Map<String, DexKitBridge.() -> DexMethod>,
        optionalFinders: Map<String, DexKitBridge.() -> DexMethod?> = emptyMap(),
        invalidateOnFailure: Boolean = true,
    ): ResolvedMethods = synchronized(lock) {
        ensureLoaded()
        val partitioned = partitionTargets(classLoader, finders, optionalFinders, invalidateOnFailure)
        if (partitioned.missing.isEmpty() && partitioned.missingOptional.isEmpty()) {
            return ResolvedMethods(partitioned.resolved, partitioned.resolvedOptional)
        }

        DexKitLoader.ensureLoaded()
        return DexKitBridge.create(classLoader, true).use { bridge ->
            val combined = resolveAndRecordMissing(bridge, classLoader, partitioned)
            flushProps()
            combined
        }
    }

    /**
     * Resolves required [finders] and [optionalFinders] together with their filtered direct
     * Dex call sites (`callers`), caching both in `.oat_profile_meta` under a single
     * [DexKitBridge] session on cache miss.
     */
    fun findOrLoadAllWithCallers(
        classLoader: ClassLoader,
        callersCacheKey: String,
        finders: Map<String, DexKitBridge.() -> DexMethod>,
        optionalFinders: Map<String, DexKitBridge.() -> DexMethod?> = emptyMap(),
        invalidateOnFailure: Boolean = true,
        persistOptionalAbsent: Boolean = true,
        persistCallersWhen: (Map<String, Method?>) -> Boolean = { true },
        callerFilter: (targetKey: String, targetMethod: Method, callerClassName: String, optionalMethods: Map<String, Method?>) -> Boolean =
            { _, _, _, _ -> true },
    ): ResolvedHooks = synchronized(lock) {
        ensureLoaded()
        val partitioned = partitionTargets(classLoader, finders, optionalFinders, invalidateOnFailure)
        val cachedCallers = if (partitioned.missing.isEmpty() && partitioned.missingOptional.isEmpty()) {
            loadCachedCallers(callersCacheKey, classLoader, invalidateOnFailure)
        } else {
            null
        }
        if (partitioned.missing.isEmpty() && partitioned.missingOptional.isEmpty() && cachedCallers != null) {
            return ResolvedHooks(partitioned.resolved, partitioned.resolvedOptional, cachedCallers)
        }

        DexKitLoader.ensureLoaded()
        DexKitBridge.create(classLoader, true).use { bridge ->
            val combined = resolveAndRecordMissing(
                bridge = bridge,
                classLoader = classLoader,
                partitioned = partitioned,
                persistOptionalAbsent = persistOptionalAbsent,
            )
            val callerExecutables = LinkedHashMap<String, Executable>()
            for ((targetKey, targetMethod) in combined.methods) {
                val callers = bridge.getMethodData(targetMethod)?.callers.orEmpty()
                for (callerData in callers) {
                    if (!callerData.isMethod && !callerData.isConstructor) continue
                    if (!callerFilter(targetKey, targetMethod, callerData.className, combined.optionalMethods)) continue
                    val serialized = callerData.toDexMethod().serialize()
                    if (callerExecutables.containsKey(serialized)) continue
                    val exec: Executable? = runCatching {
                        if (callerData.isConstructor) {
                            callerData.getConstructorInstance(classLoader)
                        } else {
                            callerData.getMethodInstance(classLoader)
                        }
                    }.getOrNull()
                    if (exec != null) {
                        callerExecutables[serialized] = exec
                    }
                }
            }

            if (persistCallersWhen(combined.optionalMethods)) {
                recordProperty(
                    callersCacheKey,
                    encodeExecutableDescriptors(callerExecutables.keys.toList()),
                )
            }
            flushProps()
            return ResolvedHooks(combined.methods, combined.optionalMethods, callerExecutables.values.toList())
        }
    }

    private fun partitionTargets(
        classLoader: ClassLoader,
        finders: Map<String, DexKitBridge.() -> DexMethod>,
        optionalFinders: Map<String, DexKitBridge.() -> DexMethod?>,
        invalidateOnFailure: Boolean,
    ): PartitionedTargets {
        val resolved = LinkedHashMap<String, Method>(finders.size)
        val missing = LinkedHashMap<String, DexKitBridge.() -> DexMethod>()
        for ((key, finder) in finders) {
            val cached = loadCachedMethod(key, classLoader, invalidateOnFailure)
            if (cached != null) {
                resolved[key] = cached
            } else {
                missing[key] = finder
            }
        }

        val resolvedOptional = LinkedHashMap<String, Method?>(optionalFinders.size)
        val missingOptional = LinkedHashMap<String, DexKitBridge.() -> DexMethod?>()
        for ((key, finder) in optionalFinders) {
            when (props.getProperty(key)?.trim()) {
                null, "" -> missingOptional[key] = finder
                OPTIONAL_ABSENT_SENTINEL -> resolvedOptional[key] = null
                else -> {
                    val cached = loadCachedMethod(key, classLoader, invalidateOnFailure)
                    if (cached != null) {
                        resolvedOptional[key] = cached
                    } else {
                        missingOptional[key] = finder
                    }
                }
            }
        }
        return PartitionedTargets(resolved, missing, resolvedOptional, missingOptional)
    }

    private fun resolveAndRecordMissing(
        bridge: DexKitBridge,
        classLoader: ClassLoader,
        partitioned: PartitionedTargets,
        persistOptionalAbsent: Boolean = true,
    ): ResolvedMethods {
        val newlyFound = LinkedHashMap<String, DexMethod>(partitioned.missing.size)
        for ((key, finder) in partitioned.missing) {
            newlyFound[key] = bridge.finder()
        }
        val newlyResolved = LinkedHashMap<String, Method>(newlyFound.size)
        for ((key, dexMethod) in newlyFound) {
            newlyResolved[key] = dexMethod.getMethodInstance(classLoader)
        }

        val newlyFoundOptional = LinkedHashMap<String, DexMethod?>(partitioned.missingOptional.size)
        val newlyResolvedOptional = LinkedHashMap<String, Method?>(partitioned.missingOptional.size)
        for ((key, finder) in partitioned.missingOptional) {
            val dexMethod = runCatching { bridge.finder() }.getOrNull()
            newlyFoundOptional[key] = dexMethod
            newlyResolvedOptional[key] = dexMethod?.let { dm ->
                runCatching { dm.getMethodInstance(classLoader) }.getOrNull()
            }
        }

        val allTargetMethods = LinkedHashMap<String, Method>(
            partitioned.resolved.size + newlyResolved.size,
        )
        allTargetMethods.putAll(partitioned.resolved)
        allTargetMethods.putAll(newlyResolved)

        val allOptionalMethods = LinkedHashMap<String, Method?>(
            partitioned.resolvedOptional.size + newlyResolvedOptional.size,
        )
        allOptionalMethods.putAll(partitioned.resolvedOptional)
        allOptionalMethods.putAll(newlyResolvedOptional)

        for ((key, dexMethod) in newlyFound) {
            recordProperty(key, dexMethod.serialize())
            logger(Log.DEBUG, TAG, "Resolved [$key]: ${newlyResolved.getValue(key)}")
        }
        for ((key, dexMethod) in newlyFoundOptional) {
            val method = newlyResolvedOptional[key]
            if (method != null && dexMethod != null) {
                recordProperty(key, dexMethod.serialize())
            } else if (persistOptionalAbsent) {
                recordProperty(key, OPTIONAL_ABSENT_SENTINEL)
            }
            logger(Log.DEBUG, TAG, "Resolved optional [$key]: $method")
        }

        return ResolvedMethods(allTargetMethods, allOptionalMethods)
    }

    fun tryLoadCached(
        cacheKey: String,
        classLoader: ClassLoader,
        invalidateOnFailure: Boolean = true,
    ): Method? = synchronized(lock) {
        ensureLoaded()
        return loadCachedMethod(cacheKey, classLoader, invalidateOnFailure)
    }

    fun tryLoadCachedCallers(
        cacheKey: String,
        classLoader: ClassLoader,
        invalidateOnFailure: Boolean = true,
    ): List<Executable>? = synchronized(lock) {
        ensureLoaded()
        return loadCachedCallers(cacheKey, classLoader, invalidateOnFailure)
    }

    internal fun getRaw(cacheKey: String): String? = synchronized(lock) {
        ensureLoaded()
        return props.getProperty(cacheKey)
    }

    internal fun putRaw(cacheKey: String, value: String) = synchronized(lock) {
        ensureLoaded()
        putAndFlush(cacheKey, value)
    }

    /**
     * Marks an optional cache [cacheKey] as absent (`_absent_`) without loading DexKit,
     * no-oping when already recorded so repeated cold starts skip disk writes.
     */
    fun markOptionalAbsent(cacheKey: String) {
        synchronized(lock) {
            ensureLoaded()
            if (props.getProperty(cacheKey)?.trim() != OPTIONAL_ABSENT_SENTINEL) {
                putAndFlush(cacheKey, OPTIONAL_ABSENT_SENTINEL)
            }
        }
    }

    private fun recordProperty(key: String, value: String) {
        props.setProperty(key, value)
        removedKeys.remove(key)
        dirtyEntries[key] = value
    }

    private fun removeProperty(key: String) {
        props.remove(key)
        dirtyEntries.remove(key)
        removedKeys.add(key)
    }

    private fun ensureLoaded() {
        if (initialized) return
        val file = cacheFile
        if (file != null && file.isFile) {
            runCatching {
                file.inputStream().buffered().use { props.load(it) }
            }.onFailure {
                props.clear()
            }
        }

        val savedFingerprint = props.getProperty(KEY_FINGERPRINT)
        if (savedFingerprint != hostFingerprint) {
            props.clear()
            dirtyEntries.clear()
            removedKeys.clear()
            props.setProperty(KEY_FINGERPRINT, hostFingerprint)
            if (savedFingerprint != null || (file != null && file.isFile)) {
                flushProps()
            }
            if (savedFingerprint != null) {
                logger(
                    Log.INFO,
                    TAG,
                    "Host fingerprint changed ($savedFingerprint -> $hostFingerprint), cleared cache",
                )
            }
        }
        initialized = true
    }

    private fun loadCachedMethod(
        cacheKey: String,
        classLoader: ClassLoader,
        invalidateOnFailure: Boolean = true,
    ): Method? {
        val serializedMethod = props.getProperty(cacheKey)?.takeIf { it.isNotBlank() } ?: return null
        if (serializedMethod == OPTIONAL_ABSENT_SENTINEL) return null
        return runCatching {
            DexMethod(serializedMethod).getMethodInstance(classLoader)
        }.onSuccess {
            logger(Log.DEBUG, TAG, "Cache hit [$cacheKey]: $it")
        }.onFailure {
            if (invalidateOnFailure) {
                removeProperty(cacheKey)
                flushProps()
                logger(
                    Log.WARN,
                    TAG,
                    "Cached method invalid [$cacheKey], falling back to DexKit: ${it.message}",
                )
            } else {
                logger(
                    Log.DEBUG,
                    TAG,
                    "Cached method deferred [$cacheKey]: ${it.message}",
                )
            }
        }.getOrNull()
    }

    private fun loadCachedCallers(
        cacheKey: String,
        classLoader: ClassLoader,
        invalidateOnFailure: Boolean = true,
    ): List<Executable>? {
        val raw = props.getProperty(cacheKey) ?: return null
        val descriptors = decodeExecutableDescriptors(raw) ?: return null
        val loaded = ArrayList<Executable>(descriptors.size)
        for (descriptor in descriptors) {
            val exec = runCatching {
                val dexMethod = DexMethod(descriptor)
                if (dexMethod.isConstructor) {
                    dexMethod.getConstructorInstance(classLoader)
                } else {
                    dexMethod.getMethodInstance(classLoader)
                }
            }.getOrNull()
            if (exec == null) {
                if (invalidateOnFailure) {
                    removeProperty(cacheKey)
                    flushProps()
                    logger(Log.WARN, TAG, "Cached callers invalid [$cacheKey], falling back to DexKit")
                }
                return null
            }
            loaded.add(exec)
        }
        return loaded
    }

    private fun putAndFlush(key: String, value: String) {
        recordProperty(key, value)
        flushProps()
    }

    private inline fun withBestEffortFileLock(parent: File?, block: () -> Unit) {
        val lockFile = parent?.let { File(it, LOCK_FILE_NAME) }
        val raf = lockFile?.let { runCatching { RandomAccessFile(it, "rw") }.getOrNull() }
        val fileLock = raf?.let {
            runCatching { it.channel.lock() }.onFailure { err ->
                logger(Log.DEBUG, TAG, "Cache file lock unavailable, falling back to unlocked write: ${err.message}")
            }.getOrNull()
        }
        try {
            block()
        } finally {
            runCatching { fileLock?.release() }
            runCatching { raf?.close() }
        }
    }

    private fun flushProps() {
        val file = cacheFile ?: return
        runCatching {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            withBestEffortFileLock(parent) {
                val merged = Properties()
                if (file.isFile) {
                    val diskProps = Properties()
                    val loaded = runCatching {
                        file.inputStream().buffered().use { diskProps.load(it) }
                        true
                    }.getOrDefault(false)
                    if (loaded && diskProps.getProperty(KEY_FINGERPRINT) == hostFingerprint) {
                        merged.putAll(diskProps)
                    }
                }
                removedKeys.forEach { merged.remove(it) }
                dirtyEntries.forEach { (k, v) -> merged.setProperty(k, v) }
                merged.setProperty(KEY_FINGERPRINT, hostFingerprint)

                @Suppress("DEPRECATION")
                val tid = Thread.currentThread().id
                val tmp = File(
                    parent,
                    "${file.name}.${android.os.Process.myPid()}.$tid.tmp",
                )
                try {
                    tmp.outputStream().buffered().use { out ->
                        merged.store(out, null)
                    }
                    if (tmp.renameTo(file)) {
                        props.clear()
                        props.putAll(merged)
                        dirtyEntries.clear()
                        removedKeys.clear()
                    } else {
                        logger(Log.WARN, TAG, "Failed to atomically replace cache file")
                    }
                } finally {
                    if (tmp.exists()) {
                        tmp.delete()
                    }
                }
            }
        }.onFailure {
            logger(Log.WARN, TAG, "Failed to persist cache: ${it.message}")
        }
    }
}
