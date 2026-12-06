package io.github.ezta23x.impadultra.core

import android.util.Log
import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-process Bionic Copy-On-Write property helper for LSPosed mode.
 *
 * Mirrors the Zygisk native `prop_cow` logic so QQ / TIM can avoid `SystemProperties`
 * ART hooks on mainstream devices while keeping Java fallback for OEM feature getters.
 */
@Keep
internal object PropCowNative {

    private const val LIB_NAME = "impad_cow"

    internal const val FLAG_CHAR_OK = 1 shl 0
    internal const val FLAG_FOLD_OK = 1 shl 1
    internal const val FLAG_ZUI_OK = 1 shl 2
    internal const val FLAG_VIVO_OK = 1 shl 3
    internal const val FLAG_FOLD_FAILED = 1 shl 4

    internal data class CowResult(
        val loaded: Boolean,
        val charOk: Boolean,
        val foldOk: Boolean,
        val zuiOk: Boolean,
        val vivoOk: Boolean,
        val foldFailed: Boolean = false,
    )

    private val libraryLoaded = AtomicBoolean(false)
    private val loadLock = Any()

    fun applyPadProperties(): CowResult {
        val loaded = ensureLoaded()
        if (!loaded) {
            return CowResult(
                loaded = false,
                charOk = false,
                foldOk = false,
                zuiOk = false,
                vivoOk = false,
            )
        }
        val mask = runCatching { nativeApplyPadProperties() }.getOrElse {
            return CowResult(
                loaded = false,
                charOk = false,
                foldOk = false,
                zuiOk = false,
                vivoOk = false,
            )
        }
        return CowResult(
            loaded = true,
            charOk = (mask and FLAG_CHAR_OK) != 0,
            foldOk = (mask and FLAG_FOLD_OK) != 0,
            zuiOk = (mask and FLAG_ZUI_OK) != 0,
            vivoOk = (mask and FLAG_VIVO_OK) != 0,
            foldFailed = (mask and FLAG_FOLD_FAILED) != 0,
        )
    }

    private fun ensureLoaded(): Boolean {
        if (libraryLoaded.get()) return true
        synchronized(loadLock) {
            if (libraryLoaded.get()) return true
            val result = runCatching { System.loadLibrary(LIB_NAME) }
            result.onFailure {
                Log.w("ImPadCow", "Failed to load lib$LIB_NAME: ${it.message}")
            }
            val ok = result.isSuccess
            if (ok) {
                libraryLoaded.set(true)
            }
            return ok
        }
    }

    @JvmStatic
    private external fun nativeApplyPadProperties(): Int
}
