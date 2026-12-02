package data.remote.adb

import kotlinx.coroutines.runBlocking
import model.ThumbnailKind
import model.thumbnailKindFor
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Runs the bundled helper on a real phone. Skipped unless MFB_THUMB_DEVICE holds an adb serial.
 * Asks for thumbnails of up to 100 files in /sdcard/DCIM/Camera and prints timing and size.
 */
class PhoneThumbnailDeviceTest {

    @Test
    fun `phone builds thumbnails for the camera folder`() = runBlocking {
        val serial = System.getenv("MFB_THUMB_DEVICE")
        assumeTrue("MFB_THUMB_DEVICE not set", !serial.isNullOrBlank())
        val adb = AdbImpl(model.AppSettings.systemAdbPath(), Terminal())
        val device = AdbDevice(serial!!, AdbWifiState.WIFI_UNAVAILABLE)
        val names = adb.shell(device, "ls", "/sdcard/DCIM/Camera").map { it.trim() }
            .filter { thumbnailKindFor(it) != null }
            .take(100)
        assumeTrue("no media in /sdcard/DCIM/Camera", names.isNotEmpty())

        PhoneThumbnailClient(adb).use { client ->
            val started = System.nanoTime()
            var firstMs = 0L
            var bytes = 0L
            var made = 0
            names.forEachIndexed { i, name ->
                val kind = thumbnailKindFor(name) ?: ThumbnailKind.IMAGE
                val jpeg = client.thumbnail(device, "/sdcard/DCIM/Camera/$name", kind, 256)
                if (i == 0) firstMs = (System.nanoTime() - started) / 1_000_000
                if (jpeg != null) {
                    assertTrue(jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte(), "not a JPEG: $name")
                    bytes += jpeg.size
                    made++
                }
            }
            val totalMs = (System.nanoTime() - started) / 1_000_000
            println("device $serial: first ${firstMs} ms (includes helper start), $made of ${names.size} in $totalMs ms, ${bytes / 1024} KiB")
            assertTrue(made >= names.size * 9 / 10, "only $made of ${names.size} thumbnails")
        }
    }
}
