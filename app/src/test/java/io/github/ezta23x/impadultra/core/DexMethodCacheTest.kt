package io.github.ezta23x.impadultra.core

import io.github.ezta23x.impadultra.zygisk.EmbeddedXposedInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DexMethodCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cache_persistsAcrossInstancesAndInvalidatesOnFingerprintChange() {
        val cacheDir = tempFolder.newFolder("code_cache")
        val cacheV1 = DexMethodCache.forTesting(cacheDir, "100_1000_18")
        cacheV1.putRaw("m_q1", "Lcom/example/A;->foo()V")
        assertEquals("Lcom/example/A;->foo()V", cacheV1.getRaw("m_q1"))

        val cacheFile = File(cacheDir, DexMethodCache.CACHE_FILE_NAME)
        assertTrue(cacheFile.isFile)

        val cacheV1Reloaded = DexMethodCache.forTesting(cacheDir, "100_1000_18")
        assertEquals("Lcom/example/A;->foo()V", cacheV1Reloaded.getRaw("m_q1"))

        val cacheV2 = DexMethodCache.forTesting(cacheDir, "101_2000_18")
        assertNull(cacheV2.getRaw("m_q1"))
    }

    @Test
    fun tinkerStamp_changesWhenHotPatchDirectoryMutates() {
        val dataDir = tempFolder.newFolder("host_data")
        val initialStamp = DexMethodCache.computeTinkerStamp(dataDir)
        assertEquals("0", initialStamp)

        val tinkerDir = File(dataDir, "tinker").apply { mkdirs() }
        val patchInfo = File(tinkerDir, "patch.info").apply { writeText("old=0\nnew=abc\n") }
        val patchedStamp = DexMethodCache.computeTinkerStamp(dataDir)
        assertTrue(patchedStamp != initialStamp)

        patchInfo.writeText("old=abc\nnew=def12345\n")
        patchInfo.setLastModified(patchInfo.lastModified() + 5_000L)
        val updatedStamp = DexMethodCache.computeTinkerStamp(dataDir)
        assertTrue(updatedStamp != patchedStamp)

        // Runtime lock/temp files, Properties timestamp comments, reordered/volatile keys, and mtime churn must NOT invalidate the cache.
        File(tinkerDir, "info.lock").writeText("1")
        File(tinkerDir, "tinker_temp").mkdirs()
        patchInfo.writeText("#Fri Dec 05 00:38:00 CST 2026\nnew=def12345\ndir=odex\nis_protected_app=1\nold=abc\n")
        patchInfo.setLastModified(patchInfo.lastModified() + 10_000L)
        tinkerDir.setLastModified(tinkerDir.lastModified() + 10_000L)
        assertEquals(updatedStamp, DexMethodCache.computeTinkerStamp(dataDir))

        // A real patch-* directory change should still invalidate.
        File(tinkerDir, "patch-641e634c").mkdirs()
        assertTrue(DexMethodCache.computeTinkerStamp(dataDir) != updatedStamp)
    }

    @Test
    fun executableDescriptorCodec_preservesSemicolonsAndEmptySentinel() {
        val descriptors = listOf(
            "Lcom/tencent/mm/ui/LauncherUI;->onCreate(Landroid/os/Bundle;)V",
            "Lcom/tencent/mm/app/Worker;-><init>(Ljava/lang/String;)V",
        )
        val encoded = DexMethodCache.encodeExecutableDescriptors(descriptors)
        assertEquals(descriptors, DexMethodCache.decodeExecutableDescriptors(encoded))

        val emptyEncoded = DexMethodCache.encodeExecutableDescriptors(emptyList())
        assertEquals(DexMethodCache.EMPTY_LIST_SENTINEL, emptyEncoded)
        assertEquals(emptyList<String>(), DexMethodCache.decodeExecutableDescriptors(emptyEncoded))
        assertNull(DexMethodCache.decodeExecutableDescriptors(""))
    }

    @Test
    fun optionalAbsentSentinel_persistsUntilFingerprintChange() {
        val cacheDir = tempFolder.newFolder("code_cache_opt")
        val cacheV1 = DexMethodCache.forTesting(cacheDir, "200_1000_25")
        cacheV1.putRaw("m_w3", DexMethodCache.OPTIONAL_ABSENT_SENTINEL)

        val reloaded = DexMethodCache.forTesting(cacheDir, "200_1000_25")
        assertEquals(DexMethodCache.OPTIONAL_ABSENT_SENTINEL, reloaded.getRaw("m_w3"))
        assertNull(reloaded.tryLoadCached("m_w3", DexMethodCacheTest::class.java.classLoader!!))
        assertEquals(DexMethodCache.OPTIONAL_ABSENT_SENTINEL, reloaded.getRaw("m_w3"))

        val invalidated = DexMethodCache.forTesting(cacheDir, "201_2000_25")
        assertNull(invalidated.getRaw("m_w3"))
    }

    @Test
    fun tryLoadCached_preservesUnresolvedEntryWhenInvalidateOnFailureIsFalse() {
        val cacheDir = tempFolder.newFolder("code_cache_defer")
        val descriptor = "Lcom/example/SecondaryDexMissing;->foo()V"
        val writer = DexMethodCache.forTesting(cacheDir, "300_1000_25")
        writer.putRaw("m_w1", descriptor)

        val reader = DexMethodCache.forTesting(cacheDir, "300_1000_25")
        val cl = DexMethodCacheTest::class.java.classLoader!!

        assertNull(reader.tryLoadCached("m_w1", cl, invalidateOnFailure = false))
        assertEquals(descriptor, reader.getRaw("m_w1"))

        assertNull(reader.tryLoadCached("m_w1", cl, invalidateOnFailure = true))
        assertNull(reader.getRaw("m_w1"))
    }

    @Test
    fun findOrLoadBatch_returnsCachedRequiredAndOptionalMethodsWithoutDexKit() {
        val cacheDir = tempFolder.newFolder("code_cache_batch")
        val writer = DexMethodCache.forTesting(cacheDir, "400_1000_25")
        val targetDescriptor =
            "Lio/github/ezta23x/impadultra/core/DexMethodCacheTest\$BatchFixture;->sample()Z"
        writer.putRaw("m_req", targetDescriptor)
        writer.putRaw("m_opt_absent", DexMethodCache.OPTIONAL_ABSENT_SENTINEL)

        val reader = DexMethodCache.forTesting(cacheDir, "400_1000_25")
        val cl = DexMethodCacheTest::class.java.classLoader!!
        val resolved = reader.findOrLoadBatch(
            classLoader = cl,
            finders = mapOf("m_req" to { error("required finder must not run on cache hit") }),
            optionalFinders = mapOf(
                "m_opt_absent" to { error("optional finder must not run on absent sentinel hit") },
            ),
        )

        assertEquals(
            BatchFixture::class.java.getDeclaredMethod("sample"),
            resolved.methods.getValue("m_req"),
        )
        assertNull(resolved.optionalMethods.getValue("m_opt_absent"))
        assertTrue(resolved.optionalMethods.containsKey("m_opt_absent"))
    }

    @Test
    fun markOptionalAbsent_persistsSentinelAndSkipsDexKitOnSubsequentBatch() {
        val cacheDir = tempFolder.newFolder("code_cache_mark_absent")
        val firstRun = DexMethodCache.forTesting(cacheDir, "450_1000_25")
        firstRun.markOptionalAbsent("m_cw1")
        assertEquals(DexMethodCache.OPTIONAL_ABSENT_SENTINEL, firstRun.getRaw("m_cw1"))

        val propsFile = File(cacheDir, DexMethodCache.CACHE_FILE_NAME)
        val mtimeBefore = propsFile.lastModified()
        // Calling markOptionalAbsent a second time should be a no-op.
        firstRun.markOptionalAbsent("m_cw1")
        assertEquals(mtimeBefore, propsFile.lastModified())

        val secondRun = DexMethodCache.forTesting(cacheDir, "450_1000_25")
        val resolved = secondRun.findOrLoadBatch(
            classLoader = DexMethodCacheTest::class.java.classLoader!!,
            finders = emptyMap(),
            optionalFinders = mapOf(
                "m_cw1" to { error("optional finder must not run after markOptionalAbsent") },
            ),
        )
        assertTrue(resolved.optionalMethods.containsKey("m_cw1"))
        assertNull(resolved.optionalMethods["m_cw1"])
    }

    @Test
    fun concurrentInstances_mergeKeysInsteadOfClobberingDiskState() {
        val cacheDir = tempFolder.newFolder("code_cache_merge")
        val instanceA = DexMethodCache.forTesting(cacheDir, "500_1000_25")
        val instanceB = DexMethodCache.forTesting(cacheDir, "500_1000_25")

        // Load both instances before either writes, simulating concurrent startup.
        assertNull(instanceA.getRaw("m_a"))
        assertNull(instanceB.getRaw("m_b"))

        instanceA.putRaw("m_a", "Lcom/example/A;->a()Z")
        instanceB.putRaw("m_b", "Lcom/example/B;->b()Z")

        val reloaded = DexMethodCache.forTesting(cacheDir, "500_1000_25")
        assertEquals("Lcom/example/A;->a()Z", reloaded.getRaw("m_a"))
        assertEquals("Lcom/example/B;->b()Z", reloaded.getRaw("m_b"))
    }

    @Test
    fun coldReadOnEmptyDirDoesNotWriteFilesAndCleanupRemovesLockFile() {
        val dataDir = tempFolder.newFolder("host_cleanup")
        val codeCache = File(dataDir, "code_cache").apply { mkdirs() }
        val coldReader = DexMethodCache.forTesting(codeCache, "600_1000_25")

        assertNull(coldReader.getRaw("m_missing"))
        assertFalse(File(codeCache, DexMethodCache.CACHE_FILE_NAME).exists())
        assertFalse(File(codeCache, DexMethodCache.LOCK_FILE_NAME).exists())

        coldReader.putRaw("m_a", "Lcom/example/A;->a()Z")
        val logFile = File(codeCache, EmbeddedXposedInterface.DIAG_LOG_FILE_NAME).apply { writeText("diag\n") }
        assertTrue(File(codeCache, DexMethodCache.CACHE_FILE_NAME).isFile)
        assertTrue(File(codeCache, DexMethodCache.LOCK_FILE_NAME).isFile)
        assertTrue(logFile.isFile)

        DexMethodCache.cleanupLegacyTraces(dataDir.absolutePath, removeMethodCache = true)
        assertFalse(File(codeCache, DexMethodCache.CACHE_FILE_NAME).exists())
        assertFalse(File(codeCache, DexMethodCache.LOCK_FILE_NAME).exists())
        assertTrue(logFile.exists())

        DexMethodCache.cleanupLegacyTraces(dataDir.absolutePath, removeDiagLog = true)
        assertFalse(logFile.exists())
    }

    @Suppress("unused")
    private class BatchFixture {
        fun sample(): Boolean = true
    }
}
