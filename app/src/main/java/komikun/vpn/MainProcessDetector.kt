// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Decides whether the current process is the app's main process.
 *
 * `Application.getProcessName()` only exists on API 28+, so the pre-28 path used to fall back to
 * `true`, which made the `:error_handler` crash process build `VpnHost`/`WgTunnelRuntime` and
 * install routing. This resolves the real process name on every supported API:
 * - API 28+: [Application.getProcessName];
 * - API 26/27: reflection into `ActivityThread` (`currentProcessName()` when present, else
 *   `currentActivityThread().getProcessName()`), then `/proc/self/cmdline` as a fallback.
 *
 * Any failure or blank/unknown name fails closed (not the main process): a secondary process
 * must never construct the VPN host/engine or install routing. The main process almost always
 * has a readable `/proc/self/cmdline`, and the reflection path does not need the VPN feature.
 */
object MainProcessDetector {

    private const val ACTIVITY_THREAD_CLASS = "android.app.ActivityThread"
    private const val CMDLINE_PATH = "/proc/self/cmdline"

    /** Convenience overload for an Android [Context]; uses its package name. */
    fun isMainProcess(context: Context): Boolean = isMainProcess(context.packageName)

    /**
     * True only when [packageName] is non-empty and the resolved current process name equals it.
     * A null, blank, throwing or mismatching probe is `false` (fail closed).
     */
    fun isMainProcess(
        packageName: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        processName: () -> String? = { currentProcessName(sdkInt) },
    ): Boolean {
        if (packageName.isBlank()) return false
        val name = runCatching(processName).getOrNull()?.trim()
        if (name.isNullOrEmpty()) return false
        return name == packageName
    }

    /** The current process name, or null when it cannot be determined. */
    fun currentProcessName(sdkInt: Int = Build.VERSION.SDK_INT): String? {
        if (sdkInt >= Build.VERSION_CODES.P) {
            return runCatching { Application.getProcessName() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        }
        return activityThreadProcessName() ?: procCmdlineProcessName()
    }

    private fun activityThreadProcessName(): String? = runCatching {
        val activityThreadClass = Class.forName(ACTIVITY_THREAD_CLASS)
        val staticName = runCatching {
            activityThreadClass.getMethod("currentProcessName").invoke(null) as? String
        }.getOrNull()
        if (!staticName.isNullOrBlank()) return@runCatching staticName
        val current = activityThreadClass.getMethod("currentActivityThread").invoke(null)
        (activityThreadClass.getMethod("getProcessName").invoke(current) as? String)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun procCmdlineProcessName(): String? = runCatching {
        parseCmdline(File(CMDLINE_PATH).readBytes())
    }.getOrNull()

    /** First NUL-delimited token of `/proc/self/cmdline`; null when empty or missing. */
    internal fun parseCmdline(bytes: ByteArray): String? {
        var end = 0
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        if (end == 0) return null
        return String(bytes, 0, end, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
    }
}
