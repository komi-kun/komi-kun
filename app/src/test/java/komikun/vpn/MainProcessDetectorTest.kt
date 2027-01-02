// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Tests the process-identity decision used to gate VPN routing installation in `App.onCreate`.
 *
 * The P8a regression was the API < 28 fallback returning `true`, which let the `:error_handler`
 * crash process build the VPN host/engine and install routing. These cases pin that a secondary
 * process name, or an unknown/blank/undetectable name, is rejected.
 */
class MainProcessDetectorTest {

    private val pkg = "app.komikun.dev"

    @Test
    fun `the app package name is the main process`() {
        assertTrue(MainProcessDetector.isMainProcess(pkg, sdkInt = 28) { pkg })
        assertTrue(MainProcessDetector.isMainProcess(pkg, sdkInt = 26) { pkg })
    }

    @Test
    fun `the crash handler process is not the main process on API 26 and 27`() {
        assertFalse(MainProcessDetector.isMainProcess(pkg, sdkInt = 26) { "$pkg:error_handler" })
        assertFalse(MainProcessDetector.isMainProcess(pkg, sdkInt = 27) { "$pkg:error_handler" })
        assertFalse(MainProcessDetector.isMainProcess(pkg, sdkInt = 28) { "$pkg:error_handler" })
    }

    @Test
    fun `unknown blank or throwing process names fail closed`() {
        assertFalse(MainProcessDetector.isMainProcess(pkg, sdkInt = 26) { null })
        assertFalse(MainProcessDetector.isMainProcess(pkg, sdkInt = 26) { "" })
        assertFalse(MainProcessDetector.isMainProcess(pkg, sdkInt = 26) { "   " })
        assertFalse(
            MainProcessDetector.isMainProcess(pkg, sdkInt = 26) {
                throw IllegalStateException("process name unavailable")
            },
        )
    }

    @Test
    fun `blank package name is never the main process`() {
        assertFalse(MainProcessDetector.isMainProcess("", sdkInt = 26) { "" })
        assertFalse(MainProcessDetector.isMainProcess("   ", sdkInt = 26) { "   " })
    }

    @Test
    fun `process name is trimmed before comparison`() {
        assertTrue(MainProcessDetector.isMainProcess(pkg, sdkInt = 26) { " $pkg\n" })
    }

    @Test
    fun `parseCmdline returns the first NUL delimited token`() {
        assertEquals(pkg, MainProcessDetector.parseCmdline("$pkg\u0000extra\u0000".toByteArray()))
        assertEquals(pkg, MainProcessDetector.parseCmdline(pkg.toByteArray()))
    }

    @Test
    fun `parseCmdline returns null for empty or NUL leading cmdline`() {
        assertNull(MainProcessDetector.parseCmdline(ByteArray(0)))
        assertNull(MainProcessDetector.parseCmdline(byteArrayOf(0)))
        assertNull(MainProcessDetector.parseCmdline("  \u0000".toByteArray()))
    }
}
