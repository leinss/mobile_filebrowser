package data.remote.adb

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import model.ThumbnailKind
import model.thumbnailKindFor
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneThumbnailsTest {

    private val device = AdbDevice("SERIAL1", AdbWifiState.WIFI_UNAVAILABLE)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, '\n'.code.toByte(), 4)

    @Test
    fun `request is tab separated with the kind name`() {
        assertEquals("7\tVIDEO\t256\t/sdcard/a b.mp4\n", ThumbProtocol.request("7", ThumbnailKind.VIDEO, 256, "/sdcard/a b.mp4"))
    }

    @Test
    fun `paths with a tab or line break cannot be requested`() {
        assertFalse(ThumbProtocol.canRequest("/sdcard/a\tb.jpg"))
        assertFalse(ThumbProtocol.canRequest("/sdcard/a\nb.jpg"))
        assertTrue(ThumbProtocol.canRequest("/sdcard/ä ö.jpg"))
    }

    @Test
    fun `reads an OK reply whose body holds a newline byte`() {
        val reply = ThumbProtocol.readReply(ByteArrayInputStream(frame("3", "OK", jpeg)))
        assertIs<ThumbReply.Jpeg>(reply)
        assertEquals("3", reply.id)
        assertContentEquals(jpeg, reply.bytes)
    }

    @Test
    fun `reads an ERR reply as text`() {
        val reply = ThumbProtocol.readReply(ByteArrayInputStream(frame("4", "ERR", "no image".toByteArray())))
        assertIs<ThumbReply.Failed>(reply)
        assertEquals("no image", reply.message)
    }

    @Test
    fun `a body shorter than its header says is an error`() {
        val cut = frame("1", "OK", jpeg).dropLast(2).toByteArray()
        assertFailsWith<EOFException> { ThumbProtocol.readReply(ByteArrayInputStream(cut)) }
    }

    @Test
    fun `a malformed header is an error`() {
        assertFailsWith<IOException> { ThumbProtocol.readReply(ByteArrayInputStream("1\tOK\n".toByteArray())) }
        assertFailsWith<IOException> { ThumbProtocol.readReply(ByteArrayInputStream("1\tMAYBE\t0\n".toByteArray())) }
        assertFailsWith<IOException> { ThumbProtocol.readReply(ByteArrayInputStream("1\tOK\t-5\n".toByteArray())) }
    }

    @Test
    fun `readLine returns null only at a clean end of stream`() {
        assertNull(ThumbProtocol.readLine(ByteArrayInputStream(ByteArray(0))))
        assertFailsWith<EOFException> { ThumbProtocol.readLine(ByteArrayInputStream("READY".toByteArray())) }
    }

    @Test
    fun `thumbnail kinds follow the file extension`() {
        assertEquals(ThumbnailKind.IMAGE, thumbnailKindFor("IMG_1.HEIC"))
        assertEquals(ThumbnailKind.VIDEO, thumbnailKindFor("clip.mp4"))
        assertEquals(ThumbnailKind.PDF, thumbnailKindFor("doc.PDF"))
        assertEquals(ThumbnailKind.AUDIO, thumbnailKindFor("song.mp3"))
        assertNull(thumbnailKindFor("notes.txt"))
        assertNull(thumbnailKindFor("README"))
    }

    @Test
    fun `client pushes the helper once and reuses one helper process`() = runBlocking {
        val adb = FakeAdb { FakeHelper { _, _, _ -> "OK" to jpeg } }
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1, 2, 3) })

        assertContentEquals(jpeg, client.thumbnail(device, "/sdcard/a.jpg", ThumbnailKind.IMAGE, 256))
        assertContentEquals(jpeg, client.thumbnail(device, "/sdcard/b.jpg", ThumbnailKind.IMAGE, 256))

        assertEquals(1, adb.pushes.size)
        assertTrue(adb.pushes.single().startsWith("/data/local/tmp/mobile-file-browser-thumbs-"))
        assertEquals(1, adb.started.size)
        assertEquals(
            listOf("/sdcard/a.jpg", "/sdcard/b.jpg"),
            adb.started.single().requests.map { it.split('\t')[3] }
        )
        client.close()
    }

    @Test
    fun `client skips the push when the helper is already on the phone`() = runBlocking {
        val adb = FakeAdb { FakeHelper { _, _, _ -> "OK" to jpeg } }
        adb.dexAlreadyPresent = true
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1, 2, 3) })

        assertContentEquals(jpeg, client.thumbnail(device, "/sdcard/a.jpg", ThumbnailKind.IMAGE, 256))
        assertTrue(adb.pushes.isEmpty())
        client.close()
    }

    @Test
    fun `an ERR reply gives null and keeps the helper running`() = runBlocking {
        val adb = FakeAdb { FakeHelper { _, _, path -> if (path.endsWith("bad.jpg")) "ERR" to "broken".toByteArray() else "OK" to jpeg } }
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1) })

        assertNull(client.thumbnail(device, "/sdcard/bad.jpg", ThumbnailKind.IMAGE, 256))
        assertContentEquals(jpeg, client.thumbnail(device, "/sdcard/good.jpg", ThumbnailKind.IMAGE, 256))
        assertEquals(1, adb.started.size)
        client.close()
    }

    @Test
    fun `a helper that exited is started again for the same request`() = runBlocking {
        var count = 0
        val adb = FakeAdb { FakeHelper(exitAfterRequests = if (count++ == 0) 1 else Int.MAX_VALUE) { _, _, _ -> "OK" to jpeg } }
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1) })

        assertContentEquals(jpeg, client.thumbnail(device, "/sdcard/a.jpg", ThumbnailKind.IMAGE, 256))
        // The first helper exited after one reply, so this request runs on a new one.
        assertContentEquals(jpeg, client.thumbnail(device, "/sdcard/b.jpg", ThumbnailKind.IMAGE, 256))
        assertEquals(2, adb.started.size)
        client.close()
    }

    @Test
    fun `no shell process means no thumbnails and few start attempts`() = runBlocking {
        val adb = FakeAdb { null }
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1) })

        repeat(5) { assertNull(client.thumbnail(device, "/sdcard/a.jpg", ThumbnailKind.IMAGE, 256)) }
        assertEquals(2, adb.openAttempts)
    }

    @Test
    fun `a helper that never says READY is given up on`() = runBlocking {
        val adb = FakeAdb { FakeHelper(sayReady = false) { _, _, _ -> "OK" to jpeg } }
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1) }, startupTimeoutMs = 200)

        assertNull(client.thumbnail(device, "/sdcard/a.jpg", ThumbnailKind.IMAGE, 256))
        assertTrue(adb.started.all { !it.isAlive })
    }

    @Test
    fun `a path with a line break is never sent`() = runBlocking {
        val adb = FakeAdb { FakeHelper { _, _, _ -> "OK" to jpeg } }
        val client = PhoneThumbnailClient(adb, loadHelperDex = { byteArrayOf(1) })

        assertNull(client.thumbnail(device, "/sdcard/a\nb.jpg", ThumbnailKind.IMAGE, 256))
        assertEquals(0, adb.openAttempts)
    }

    private fun frame(id: String, status: String, body: ByteArray): ByteArray =
        "$id\t$status\t${body.size}\n".toByteArray() + body

    /** Acts like ThumbHelper.java: reads request lines on stdin, answers on stdout. */
    private class FakeHelper(
        sayReady: Boolean = true,
        exitAfterRequests: Int = Int.MAX_VALUE,
        answer: (kind: String, px: Int, path: String) -> Pair<String, ByteArray>
    ) : Process() {
        private val toHelper = PipedOutputStream()
        private val helperIn = PipedInputStream(toHelper, 1 shl 16)
        private val helperOut = PipedOutputStream()
        private val fromHelper = PipedInputStream(helperOut, 1 shl 16)
        @Volatile private var alive = true
        val requests = mutableListOf<String>()

        init {
            thread(isDaemon = true) {
                try {
                    if (sayReady) helperOut.write("READY\t1\n".toByteArray())
                    helperOut.flush()
                    val reader = helperIn.bufferedReader()
                    var served = 0
                    while (alive && served < exitAfterRequests) {
                        val line = reader.readLine() ?: break
                        requests += line
                        val (id, kind, px, path) = line.split('\t', limit = 4)
                        val (status, body) = answer(kind, px.toInt(), path)
                        helperOut.write("$id\t$status\t${body.size}\n".toByteArray() + body)
                        helperOut.flush()
                        served++
                    }
                } catch (_: IOException) {
                } finally {
                    alive = false
                    runCatching { helperOut.close() }
                }
            }
        }

        override fun getOutputStream(): OutputStream = toHelper
        override fun getInputStream(): InputStream = fromHelper
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun isAlive(): Boolean = alive
        override fun destroy() {
            alive = false
            runCatching { helperOut.close() }
            runCatching { fromHelper.close() }
        }
        override fun destroyForcibly(): Process = apply { destroy() }
    }

    private class FakeAdb(private val newHelper: () -> FakeHelper?) : Adb {
        val pushes = mutableListOf<String>()
        val started = mutableListOf<FakeHelper>()
        var openAttempts = 0
        var dexAlreadyPresent = false

        override fun openShellProcess(adbDevice: AdbDevice, vararg args: String): Process? {
            openAttempts++
            return newHelper()?.also { started += it }
        }

        override suspend fun shell(adbDevice: AdbDevice, vararg args: String, throwOnError: Boolean): List<String> =
            if (args.firstOrNull() == "ls" && dexAlreadyPresent) listOf(args[1]) else emptyList()

        override suspend fun push(adbDevice: AdbDevice, localPath: String, remotePath: String, throwOnError: Boolean): List<String> {
            pushes += remotePath
            return emptyList()
        }

        override fun getAdbPath(): String = "adb"
        override suspend fun devices(): List<String> = emptyList()
        override suspend fun wifiState(deviceId: String): AdbWifiState = AdbWifiState.WIFI_UNAVAILABLE
        override suspend fun connect(ipAddress: String, port: String): AdbWifiState = AdbWifiState.WIFI_UNAVAILABLE
        override suspend fun pair(ipAddress: String, port: String, code: String): List<String> = emptyList()
        override suspend fun pairAndConnectWithQrCode(pairing: WirelessQrPairing, onStage: (WirelessQrStage) -> Unit) = Unit
        override suspend fun listAvds(): List<AndroidVirtualDevice> = emptyList()
        override suspend fun pull(adbDevice: AdbDevice, remotePath: String, localPath: String, throwOnError: Boolean): List<String> = emptyList()
        override fun pushWithProgress(adbDevice: AdbDevice, localPath: String, remotePath: String, progressCallback: AdbTransferProgress): Flow<String> = emptyFlow()
        override fun pullWithProgress(adbDevice: AdbDevice, remotePath: String, localPath: String, progressCallback: AdbTransferProgress): Flow<String> = emptyFlow()
    }
}
