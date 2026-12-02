package data.remote.adb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import model.ThumbnailKind
import org.jetbrains.compose.resources.ExperimentalResourceApi
import top.wkbin.filemanager.generated.resources.Res
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** One reply from the phone thumbnail helper. */
internal sealed interface ThumbReply {
    val id: String

    class Jpeg(override val id: String, val bytes: ByteArray) : ThumbReply
    class Failed(override val id: String, val message: String) : ThumbReply
}

/** Line format of tools/thumb-helper: see the comment on ThumbHelper.java. */
internal object ThumbProtocol {
    const val READY_LINE = "READY\t1"
    private const val MAX_REPLY_BYTES = 8 * 1024 * 1024

    fun canRequest(path: String): Boolean = '\t' !in path && '\n' !in path && '\r' !in path

    fun request(id: String, kind: ThumbnailKind, px: Int, path: String): String {
        require(canRequest(path)) { "path holds a tab or line break: $path" }
        return "$id\t${kind.name}\t$px\t$path\n"
    }

    /** Reads up to the next '\n'. Returns null at end of stream before any byte. */
    fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (buf.size() == 0) return null
                throw EOFException("stream ended inside a line")
            }
            if (b == '\n'.code) return buf.toString(Charsets.UTF_8)
            buf.write(b)
            if (buf.size() > 64 * 1024) throw IOException("header line too long")
        }
    }

    fun readReply(input: InputStream): ThumbReply {
        val header = readLine(input) ?: throw EOFException("helper closed its output")
        val parts = header.split('\t')
        if (parts.size != 3) throw IOException("bad reply header: $header")
        val length = parts[2].toIntOrNull()
        if (length == null || length < 0 || length > MAX_REPLY_BYTES) throw IOException("bad reply length: $header")
        val body = input.readNBytes(length)
        if (body.size != length) throw EOFException("reply cut short: ${body.size} of $length bytes")
        return when (parts[1]) {
            "OK" -> ThumbReply.Jpeg(parts[0], body)
            "ERR" -> ThumbReply.Failed(parts[0], body.toString(Charsets.UTF_8))
            else -> throw IOException("bad reply status: $header")
        }
    }
}

/**
 * Gets thumbnails built on the phone, so the grid never pulls whole files to draw a tile.
 *
 * The helper in tools/thumb-helper runs with app_process as the adb shell user and talks over
 * the stdin and stdout of `adb shell -T`. One helper runs per device and takes one request at a
 * time. A request whose caller is cancelled while it waits for the lock is never sent, so tiles
 * that scrolled away cost nothing.
 */
class PhoneThumbnailClient(
    private val adb: Adb,
    private val loadHelperDex: suspend () -> ByteArray = ::loadBundledHelperDex,
    private val startupTimeoutMs: Long = 10_000L,
    private val replyTimeoutMs: Long = 20_000L
) : AutoCloseable {

    private class Session(val process: Process, val input: InputStream, val output: OutputStream)

    private val lock = Mutex()
    private val sessions = HashMap<String, Session>()
    private val failedStarts = HashMap<String, Int>()
    private var nextId = 0L

    /**
     * JPEG bytes no larger than [px] on the longest edge, or null when the helper cannot draw
     * this file or cannot run on this device. [remotePath] must be absolute.
     */
    suspend fun thumbnail(device: AdbDevice, remotePath: String, kind: ThumbnailKind, px: Int): ByteArray? {
        if (!ThumbProtocol.canRequest(remotePath)) return null
        return lock.withLock {
            currentCoroutineContext().ensureActive()
            // A helper that exited after its idle timeout fails on first use: start one more.
            repeat(2) {
                val session = sessionFor(device) ?: return@withLock null
                val reply = withContext(NonCancellable + Dispatchers.IO) { exchange(session, kind, px, remotePath) }
                if (reply != null) return@withLock (reply as? ThumbReply.Jpeg)?.bytes
                endSession(device.deviceId)
            }
            null
        }
    }

    /** Sends one request and reads its reply. Null means the session is unusable. */
    private suspend fun exchange(session: Session, kind: ThumbnailKind, px: Int, path: String): ThumbReply? {
        val id = (nextId++).toString()
        return try {
            session.output.write(ThumbProtocol.request(id, kind, px, path).toByteArray(Charsets.UTF_8))
            session.output.flush()
            val reply = killIfSlow(session.process, replyTimeoutMs) { ThumbProtocol.readReply(session.input) }
            reply.takeIf { it.id == id }
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun sessionFor(device: AdbDevice): Session? {
        val key = device.deviceId
        sessions[key]?.let { if (it.process.isAlive) return it else endSession(key) }
        if ((failedStarts[key] ?: 0) >= MAX_FAILED_STARTS) return null
        val started = try {
            withContext(Dispatchers.IO) { start(device) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (started == null) failedStarts[key] = (failedStarts[key] ?: 0) + 1 else sessions[key] = started
        return started
    }

    private suspend fun start(device: AdbDevice): Session? {
        val dex = loadHelperDex()
        val remote = "$REMOTE_DIR/$REMOTE_PREFIX${sha256Hex(dex).take(12)}.dex"
        val present = adb.shellQuiet(device, "ls", remote).any { it.trim() == remote }
        if (!present) {
            // Remove helpers left by older app versions; the shell expands the pattern.
            adb.shellQuiet(device, "rm", "-f", "$REMOTE_DIR/$REMOTE_PREFIX*.dex")
            val local = File.createTempFile("mfb-thumb-helper-", ".dex")
            try {
                local.writeBytes(dex)
                adb.push(device, local.absolutePath, remote, throwOnError = true)
            } finally {
                local.delete()
            }
        }
        val process = adb.openShellProcess(device, "CLASSPATH=$remote", "app_process", "/system/bin", HELPER_CLASS)
            ?: return null
        val session = Session(process, BufferedInputStream(process.inputStream), BufferedOutputStream(process.outputStream))
        val ready = try {
            killIfSlow(process, startupTimeoutMs) { ThumbProtocol.readLine(session.input) }
        } catch (_: IOException) {
            null
        }
        if (ready != ThumbProtocol.READY_LINE) {
            process.destroyForcibly()
            return null
        }
        return session
    }

    /** Runs a blocking read; ends the process when it takes longer than [timeoutMs], which ends the read. */
    private suspend fun <T> killIfSlow(process: Process, timeoutMs: Long, read: () -> T): T = coroutineScope {
        val killer = launch {
            delay(timeoutMs)
            process.destroyForcibly()
        }
        try {
            read()
        } finally {
            killer.cancel()
        }
    }

    private fun endSession(deviceId: String) {
        sessions.remove(deviceId)?.let { session ->
            runCatching { session.output.close() }
            session.process.destroyForcibly()
        }
    }

    override fun close() {
        sessions.keys.toList().forEach(::endSession)
    }

    companion object {
        const val HELPER_CLASS = "xyz.leinss.mobilefilebrowser.thumbs.ThumbHelper"
        private const val REMOTE_DIR = "/data/local/tmp"
        private const val REMOTE_PREFIX = "mobile-file-browser-thumbs-"
        private const val MAX_FAILED_STARTS = 2

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        @OptIn(ExperimentalResourceApi::class)
        private suspend fun loadBundledHelperDex(): ByteArray =
            Base64.getMimeDecoder().decode(Res.readBytes("files/android/thumb-helper.dex.b64"))
    }
}
