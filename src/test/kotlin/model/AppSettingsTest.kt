package model

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppSettingsTest {

    @Test
    fun `getEffectiveAdbPath resolves bundled adb path by default`() {
        AppSettings.adbMode = AdbMode.BUNDLED
        val bundledPath = "C:\\path\\to\\bundled\\adb.exe"
        val effective = AppSettings.getEffectiveAdbPath(bundledPath)
        assertEquals(bundledPath, effective)
    }

    @Test
    fun `getEffectiveAdbPath resolves system adb path when system mode is selected`() {
        AppSettings.adbMode = AdbMode.SYSTEM
        val bundledPath = "C:\\path\\to\\bundled\\adb.exe"
        val effective = AppSettings.getEffectiveAdbPath(bundledPath)
        assertEquals(AppSettings.systemAdbPath(), effective)
        assertTrue(File(effective).name == "adb.exe" || File(effective).name == "adb")
    }

    @Test
    fun `findSystemAdb finds Homebrew adb when PATH is the bare launchd PATH`() {
        val found = AppSettings.findSystemAdb(
            pathEnv = listOf("/usr/bin", "/bin", "/usr/sbin", "/sbin").joinToString(File.pathSeparator),
            androidHome = null,
            userHome = "/Users/someone",
            isWindows = false,
            isExecutable = { it.path == "/opt/homebrew/bin/adb" }
        )
        assertEquals("/opt/homebrew/bin/adb", found)
    }

    @Test
    fun `findSystemAdb prefers PATH over the fixed locations`() {
        val found = AppSettings.findSystemAdb(
            pathEnv = "/custom/tools",
            androidHome = "/sdk",
            userHome = "/Users/someone",
            isWindows = false,
            isExecutable = { it.path == "/custom/tools/adb" || it.path == "/opt/homebrew/bin/adb" }
        )
        assertEquals("/custom/tools/adb", found)
    }

    @Test
    fun `findSystemAdb checks ANDROID_HOME platform-tools`() {
        val found = AppSettings.findSystemAdb(
            pathEnv = null,
            androidHome = "/sdk",
            userHome = "/Users/someone",
            isWindows = false,
            isExecutable = { it.path == File("/sdk/platform-tools", "adb").path }
        )
        assertEquals(File("/sdk/platform-tools", "adb").path, found)
    }

    @Test
    fun `findSystemAdb returns null when no adb exists`() {
        val found = AppSettings.findSystemAdb(
            pathEnv = "/usr/bin",
            androidHome = null,
            userHome = "/Users/someone",
            isWindows = false,
            isExecutable = { false }
        )
        assertNull(found)
    }

    @Test
    fun `resetToDefaults resets all configuration values`() {
        AppSettings.adbMode = AdbMode.CUSTOM
        AppSettings.customAdbPath = "/custom/path/adb"
        AppSettings.showHiddenFiles = false

        AppSettings.resetToDefaults()

        assertEquals(AppSettings.defaultAdbMode(), AppSettings.adbMode)
        assertEquals("", AppSettings.customAdbPath)
        assertTrue(AppSettings.showHiddenFiles)
        assertEquals(SortType.TYPE_ASC, AppSettings.defaultSortType)
        assertEquals(0.5f, AppSettings.localPaneRatio)
    }

    @Test
    fun `clamps localPaneRatio and persists deviceAlias and terminal snippets`() {
        val prevRatio = AppSettings.localPaneRatio
        val prevSnippets = AppSettings.customTerminalSnippets
        val testId = "test-device-alias-spec"
        try {
            AppSettings.localPaneRatio = 0.05f
            assertEquals(0.25f, AppSettings.localPaneRatio)
            AppSettings.localPaneRatio = 0.95f
            assertEquals(0.75f, AppSettings.localPaneRatio)
            AppSettings.localPaneRatio = 0.6f
            assertEquals(0.6f, AppSettings.localPaneRatio)

            AppSettings.setDeviceAlias(testId, "Pixel 测试机")
            assertEquals("Pixel 测试机", AppSettings.deviceAlias(testId))
            val dev = data.remote.adb.AdbDevice(testId, data.remote.adb.AdbWifiState(false, "", ""), "Pixel 8")
            assertEquals("Pixel 测试机 ($testId)", dev.displayName(AppSettings.deviceAlias(testId)))
            AppSettings.setDeviceAlias(testId, "   ")
            assertEquals("Pixel 8 ($testId)", dev.displayName(AppSettings.deviceAlias(testId)))

            AppSettings.customTerminalSnippets = listOf("dumpsys battery", "getprop", "dumpsys battery")
            assertEquals(listOf("dumpsys battery", "getprop"), AppSettings.customTerminalSnippets)
        } finally {
            AppSettings.localPaneRatio = prevRatio
            AppSettings.setDeviceAlias(testId, "")
            AppSettings.customTerminalSnippets = prevSnippets
        }
    }
}
