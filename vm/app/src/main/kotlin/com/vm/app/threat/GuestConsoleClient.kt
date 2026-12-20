package com.vm.app.threat

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import com.vm.core.threat.ConsoleReply
import com.vm.core.threat.GuestConsoleProtocol
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * 通过引擎已经提供的 `console.sock` 与访客 userdebug console shell 通信。
 *
 * 只面向同一 APK 私有目录里的 Unix socket（与引擎 `:vmN` 进程同 UID）。
 * 连接和读写都在调用方的工作线程执行，绝不能放主线程。
 */
class GuestConsoleClient(
    private val socketFile: File,
    private val readTimeoutMs: Int = 500
) : Closeable {

    private var socket: LocalSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    fun connect() {
        val s = LocalSocket()
        s.connect(
            LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
        )
        s.soTimeout = readTimeoutMs
        socket = s
        input = s.inputStream
        output = s.outputStream
    }

    /**
     * 执行一条固定命令并等待带 nonce 的完整回复。
     * 返回 null 表示超时、连接断开或回复格式不完整；调用方必须按失败处理。
     */
    fun execute(command: String, timeoutMs: Int): ConsoleReply? {
        val out = output ?: return null
        val inp = input ?: return null
        val nonce = newNonce()
        val payload = GuestConsoleProtocol.build(command, nonce)
        return try {
            out.write(payload.toByteArray(Charsets.UTF_8))
            out.flush()
            val transcript = StringBuilder()
            val buf = ByteArray(4096)
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                val n = try {
                    inp.read(buf)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    return null
                }
                if (n < 0) return null
                if (n > 0) {
                    transcript.append(String(buf, 0, n, Charsets.UTF_8))
                    // 开机阶段串口可能持续吐日志；只保留尾部，避免无限增长。
                    if (transcript.length > MAX_TRANSCRIPT_CHARS) {
                        transcript.delete(0, transcript.length - MAX_TRANSCRIPT_CHARS / 2)
                    }
                    GuestConsoleProtocol.parse(transcript.toString(), nonce)?.let { return it }
                }
            }
            null
        } catch (_: IOException) {
            null
        }
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private fun newNonce(): String {
        val bytes = ByteArray(12)
        random.nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private companion object {
        const val MAX_TRANSCRIPT_CHARS = 256 * 1024
        val random = SecureRandom()
    }
}
