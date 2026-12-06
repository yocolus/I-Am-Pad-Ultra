package io.github.ezta23x.impadultra.hook

import io.github.ezta23x.impadultra.core.singleUniqueBy
import io.github.ezta23x.impadultra.core.singleUniqueByOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.stream.Stream

class WeChatHookerTest {

    private val workerProfile = "com.tencent.mm.app.s7"

    @Test
    fun supportedWeChatProcess_allowsMainAndPushAndSkipsOtherSubprocesses() {
        assertTrue(WeChatHooker.isSupportedWeChatProcess("com.tencent.mm"))
        assertTrue(WeChatHooker.isSupportedWeChatProcess("com.tencent.mm:push"))
        assertTrue(WeChatHooker.isSupportedWeChatProcess(null))
        assertTrue(WeChatHooker.isSupportedWeChatProcess(""))

        assertFalse(WeChatHooker.isSupportedWeChatProcess("com.tencent.mm:appbrand0"))
        assertFalse(WeChatHooker.isSupportedWeChatProcess("com.tencent.mm:tools"))
        assertFalse(WeChatHooker.isSupportedWeChatProcess("com.tencent.mm:toolsmp"))
        assertFalse(WeChatHooker.isSupportedWeChatProcess("com.tencent.mm:sandbox"))

        assertTrue(WeChatHooker.isPushProcess("com.tencent.mm:push"))
        assertFalse(WeChatHooker.isPushProcess("com.tencent.mm"))
        assertFalse(WeChatHooker.isPushProcess(null))
    }

    @Test
    fun spoofEnabled_forPadAuthCallersAndFallbackOnly() {
        val workerProfile = "com.tencent.mm.app.s7"
        val loginUtil = "com.tencent.mm.plugin.account.ui.n6"
        val manualAuth = "com.tencent.mm.plugin.account.ui.d1"

        val workerStack = Stream.of(
            "io.github.ezta23x.impadultra.hook.WeChatHooker\$hook\$1",
            "io.github.ezta23x.impadultra.zygisk.ArtHookBridgeRuntime",
            "java.lang.reflect.Method",
            "io.github.ezta23x.impadultra.zygisk.WkBr1",
            "com.tencent.mm.ui.ok",
            workerProfile,
            "com.tencent.mm.app.MMApplicationLike",
        )
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStream(
                workerStack,
                workerProfile,
                loginUtil,
                "com.tencent.mm.ui.ok",
                manualAuth,
            ),
        )

        val loginLaunchedFromLauncher = Stream.of(
            "com.tencent.mm.ui.ok",
            "com.tencent.mm.plugin.account.ui.LoginUI",
            "com.tencent.mm.ui.LauncherUI",
        )
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStream(
                loginLaunchedFromLauncher,
                workerProfile,
                loginUtil,
                "com.tencent.mm.ui.ok",
                manualAuth,
            ),
        )

        val fallbackWhenAnchorMissing = Stream.of(
            "com.tencent.mm.ui.ok",
            "com.tencent.mm.ui.LauncherUI",
        )
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStream(
                fallbackWhenAnchorMissing,
                null,
                loginUtil,
                "com.tencent.mm.ui.ok",
                manualAuth,
            ),
        )

        val nonAuthLauncherStack = Stream.of(
            "com.tencent.mm.ui.ok",
            "gg5.f",
            "com.tencent.mm.ui.LauncherUI",
            "android.app.ActivityThread",
        )
        assertFalse(
            WeChatHooker.shouldSpoofFoldableForStream(
                nonAuthLauncherStack,
                workerProfile,
                loginUtil,
                "com.tencent.mm.ui.ok",
                manualAuth,
            ),
        )

        val finderStack = Stream.of(
            "com.tencent.mm.ui.ok",
            "com.tencent.mm.plugin.finder.feed.ui.FinderHomeUI",
        )
        assertFalse(
            WeChatHooker.shouldSpoofFoldableForStream(
                finderStack,
                workerProfile,
                loginUtil,
                "com.tencent.mm.ui.ok",
                manualAuth,
            ),
        )
    }

    @Test
    fun spoofStackArrayOverload_matchesAllowlistAndIgnoresWrapperFrames() {
        val workerProfile = "com.tencent.mm.app.s7"
        val loginUtil = "com.tencent.mm.plugin.account.ui.n6"
        val manualAuth = "pd1.g"
        val frame = { cls: String -> StackTraceElement(cls, "run", "$cls.java", 1) }

        val workerFrames = arrayOf(
            frame("io.github.ezta23x.impadultra.zygisk.ArtHookBridgeRuntime"),
            frame("com.tencent.mm.ui.ok"),
            frame(workerProfile),
            frame("com.tencent.mm.app.MMApplicationLike"),
        )
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStack(
                frames = workerFrames,
                workerProfileClass = workerProfile,
                loginUtilClass = loginUtil,
                hookedUiClass = "com.tencent.mm.ui.ok",
                manualAuthClass = manualAuth,
            ),
        )

        val manualAuthFrames = arrayOf(
            frame("com.tencent.mm.ui.ok"),
            frame(manualAuth),
            frame("com.tencent.mm.modelbase.s1"),
        )
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStack(
                frames = manualAuthFrames,
                workerProfileClass = workerProfile,
                loginUtilClass = loginUtil,
                hookedUiClass = "com.tencent.mm.ui.ok",
                manualAuthClass = manualAuth,
            ),
        )

        val uiFrames = arrayOf(
            frame("com.tencent.mm.ui.ok"),
            frame("com.tencent.mm.ui.LauncherUI"),
            frame("android.app.ActivityThread"),
        )
        assertFalse(
            WeChatHooker.shouldSpoofFoldableForStack(
                frames = uiFrames,
                workerProfileClass = workerProfile,
                loginUtilClass = loginUtil,
                hookedUiClass = "com.tencent.mm.ui.ok",
                manualAuthClass = manualAuth,
            ),
        )
    }

    @Test
    fun hookInstallGate_retriesAfterFailureAndLocksAfterSuccess() {
        val gate = WeChatHooker.HookInstallGate()
        var attempts = 0

        assertFalse(gate.tryInstall {
            attempts++
            false
        })
        assertFalse(gate.isInstalled)

        assertFalse(gate.tryInstall {
            attempts++
            false
        })
        assertFalse(gate.isInstalled)

        assertTrue(gate.tryInstall {
            attempts++
            true
        })
        assertTrue(gate.isInstalled)

        assertTrue(gate.tryInstall {
            attempts++
            false
        })
        assertTrue(gate.isInstalled)
        assertTrue(attempts == 3)
    }

    @Test
    fun findMethodInHierarchy_findsInheritedMethodSkipsStaticAndChecksAuxProcesses() {
        val inherited = io.github.ezta23x.impadultra.core.findMethodInHierarchy(
            SubFixture::class.java,
            "onBaseContextAttached",
            arrayOf(String::class.java),
        )
        assertTrue(inherited != null && inherited.declaringClass == BaseFixture::class.java)
        assertTrue(
            io.github.ezta23x.impadultra.core.findMethodInHierarchy(
                SubFixture::class.java,
                "onBaseContextAttached",
                emptyArray(),
            ) == null,
        )
        assertTrue(
            io.github.ezta23x.impadultra.core.findMethodInHierarchy(
                SubFixture::class.java,
                "staticHelper",
            ) == null,
        )
        assertTrue(
            io.github.ezta23x.impadultra.core.findMethodInHierarchy(
                SubFixture::class.java,
                "staticHelper",
                emptyArray(),
                allowStatic = true,
            ) != null,
        )
        assertTrue(
            io.github.ezta23x.impadultra.core.findMethodInHierarchy(
                SubFixture::class.java,
                "createDelegate",
            ) == null,
        )

        assertTrue(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet:gpu_process"))
        assertTrue(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet:dex2oat"))
        assertTrue(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet:sandboxed_process0"))
        assertTrue(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet:normal_render_proc0"))
        assertFalse(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet"))
        assertFalse(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet:push"))
        assertFalse(io.github.ezta23x.impadultra.core.isIgnoredAuxProcess("com.alibaba.android.rimet:channel"))
    }

    @Test
    fun spoofStream_ignoresWalkerFramesRespectsDepthAndShortCircuitsLazily() {
        val workerProfile = "com.tencent.mm.app.s7"
        val loginUtil = "com.tencent.mm.plugin.account.ui.n6"
        val manualAuth = "pd1.g"
        val uiClass = "com.tencent.mm.ui.ok"

        // Ignored frames (StackWalker, Stream, invoke, hookedUiClass) do not consume the 16-frame budget
        val withIgnoredAnd16th = (
            listOf(
                "java.lang.StackWalker",
                "java.util.stream.ReferencePipeline\$2\$1",
                "java.lang.invoke.LambdaForm\$DMH",
                uiClass,
            ) + List(15) { i -> "com.tencent.mm.ui.Frame$i" } + listOf(manualAuth)
        ).stream()
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStream(
                frames = withIgnoredAnd16th,
                workerProfileClass = workerProfile,
                loginUtilClass = loginUtil,
                hookedUiClass = uiClass,
                manualAuthClass = manualAuth,
            ),
        )

        // 17th non-ignored frame is outside STACK_INSPECT_DEPTH = 16
        val at17th = (
            listOf("java.lang.StackWalker", uiClass) +
                List(16) { i -> "com.tencent.mm.ui.Frame$i" } +
                listOf("com.tencent.mm.plugin.account.ui.LoginUI")
        ).stream()
        assertFalse(
            WeChatHooker.shouldSpoofFoldableForStream(
                frames = at17th,
                workerProfileClass = workerProfile,
                loginUtilClass = loginUtil,
                hookedUiClass = uiClass,
                manualAuthClass = manualAuth,
            ),
        )

        // Missing anchors always allow without needing stream inspection
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStream(
                frames = Stream.empty(),
                workerProfileClass = null,
                loginUtilClass = loginUtil,
            ),
        )

        // Lazy evaluation stops after matching allowlist frame
        val backing = listOf(uiClass, workerProfile, "com.tencent.mm.ui.NeverPulled1", "com.tencent.mm.ui.NeverPulled2")
        var pulled = 0
        val lazyStream = Stream.iterate(0) { it + 1 }
            .limit(backing.size.toLong())
            .map { idx ->
                pulled++
                backing[idx]
            }
        assertTrue(
            WeChatHooker.shouldSpoofFoldableForStream(
                frames = lazyStream,
                workerProfileClass = workerProfile,
                loginUtilClass = loginUtil,
                hookedUiClass = uiClass,
            ),
        )
        assertEquals(2, pulled)
    }

    @Test
    fun stackSpoofInspector_usesModernFallsBackOnErrorOrLinkageErrorAndBypassWhenAnchorMissing() {
        var modernCalls = 0
        var legacyCalls = 0
        val happy = WeChatHooker.StackSpoofInspector(
            modernSupported = true,
            modern = { _, _, _, _ -> modernCalls++; false },
            legacy = { _, _, _, _ -> legacyCalls++; true },
        )
        assertFalse(happy.shouldSpoof("wp", "lu", "ui", null))
        assertTrue(happy.isUsingModern)
        assertEquals(1, modernCalls)
        assertEquals(0, legacyCalls)

        // Missing anchor returns true without invoking either inspector
        assertTrue(happy.shouldSpoof(null, "lu", "ui", null))
        assertTrue(happy.shouldSpoof("wp", null, "ui", null))
        assertEquals(1, modernCalls)
        assertEquals(0, legacyCalls)

        // RuntimeException permanently falls back to legacy
        var errModernCalls = 0
        var errLegacyCalls = 0
        val failingRuntime = WeChatHooker.StackSpoofInspector(
            modernSupported = true,
            modern = { _, _, _, _ -> errModernCalls++; throw RuntimeException("boom") },
            legacy = { _, _, _, _ -> errLegacyCalls++; true },
        )
        assertTrue(failingRuntime.shouldSpoof("wp", "lu", "ui", null))
        assertFalse(failingRuntime.isUsingModern)
        assertTrue(failingRuntime.shouldSpoof("wp", "lu", "ui", null))
        assertEquals(1, errModernCalls)
        assertEquals(2, errLegacyCalls)

        // LinkageError permanently falls back to legacy
        var linkModernCalls = 0
        var linkLegacyCalls = 0
        val failingLinkage = WeChatHooker.StackSpoofInspector(
            modernSupported = true,
            modern = { _, _, _, _ -> linkModernCalls++; throw NoSuchMethodError("missing") },
            legacy = { _, _, _, _ -> linkLegacyCalls++; false },
        )
        assertFalse(failingLinkage.shouldSpoof("wp", "lu", "ui", null))
        assertFalse(failingLinkage.isUsingModern)
        assertFalse(failingLinkage.shouldSpoof("wp", "lu", "ui", null))
        assertEquals(1, linkModernCalls)
        assertEquals(2, linkLegacyCalls)

        // modernSupported = false directly invokes legacy
        var legacyOnlyModernCalls = 0
        var legacyOnlyLegacyCalls = 0
        val legacyOnly = WeChatHooker.StackSpoofInspector(
            modernSupported = false,
            modern = { _, _, _, _ -> legacyOnlyModernCalls++; true },
            legacy = { _, _, _, _ -> legacyOnlyLegacyCalls++; false },
        )
        assertFalse(legacyOnly.isUsingModern)
        assertFalse(legacyOnly.shouldSpoof("wp", "lu", "ui", null))
        assertEquals(0, legacyOnlyModernCalls)
        assertEquals(1, legacyOnlyLegacyCalls)
    }

    @Test
    fun modernStackInspector_worksEndToEndOnJvmStackWalker() {
        assertFalse(
            WeChatHooker.ModernStackInspector.shouldSpoof(
                workerProfileClass = "com.tencent.mm.app.s7",
                loginUtilClass = "com.tencent.mm.plugin.account.ui.n6",
                hookedUiClass = null,
                manualAuthClass = null,
            ),
        )
        assertFalse(
            WeChatHooker.ModernStackInspector.shouldSpoof(
                workerProfileClass = WeChatHookerTest::class.java.name,
                loginUtilClass = "com.tencent.mm.plugin.account.ui.n6",
                hookedUiClass = null,
                manualAuthClass = null,
            ),
        )
        assertTrue(
            WeChatHooker.ModernStackInspector.shouldSpoof(
                workerProfileClass = org.junit.runners.BlockJUnit4ClassRunner::class.java.name,
                loginUtilClass = "com.tencent.mm.plugin.account.ui.n6",
                hookedUiClass = null,
                manualAuthClass = null,
            ),
        )
    }

    @Test
    fun singleUniqueBy_handlesEmptySingleDuplicatesAndDistinctElements() {
        data class Entry(val id: Int, val descriptor: String)

        assertNull(emptyList<Entry>().singleUniqueByOrNull { it.descriptor })
        var emptyThrew = false
        try {
            emptyList<Entry>().singleUniqueBy { it.descriptor }
        } catch (_: NoSuchElementException) {
            emptyThrew = true
        }
        assertTrue(emptyThrew)

        val first = Entry(1, "Lcom/tencent/mm/ui/ok;->B()Z")
        val duplicate = Entry(2, "Lcom/tencent/mm/ui/ok;->B()Z")
        val other = Entry(3, "Lcom/tencent/mm/ui/ok;->C()Z")

        assertSame(first, listOf(first).singleUniqueByOrNull { it.descriptor })
        assertSame(first, listOf(first).singleUniqueBy { it.descriptor })

        // Duplicate identical descriptors (e.g. base.apk + tinker_classN.apk) resolve to the first entry
        assertSame(first, listOf(first, duplicate).singleUniqueByOrNull { it.descriptor })
        assertSame(first, listOf(first, duplicate).singleUniqueBy { it.descriptor })

        // Distinct descriptors return null / throw mentioning both descriptors
        assertNull(listOf(first, other).singleUniqueByOrNull { it.descriptor })
        var distinctMsg: String? = null
        try {
            listOf(first, other).singleUniqueBy { it.descriptor }
        } catch (e: IllegalArgumentException) {
            distinctMsg = e.message
        }
        assertTrue(
            distinctMsg != null &&
                distinctMsg.contains(first.descriptor) &&
                distinctMsg.contains(other.descriptor),
        )
    }

    private open class BaseFixture {
        companion object {
            @JvmStatic
            @Suppress("unused")
            fun staticHelper() = Unit
        }

        @Suppress("unused")
        open fun onBaseContextAttached(tag: String) = Unit
    }

    private class SubFixture : BaseFixture()
}
