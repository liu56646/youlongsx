package com.vm.core.threat

/** 访客串口 shell 上一条命令的回复。 */
data class ConsoleReply(
    val output: String,
    val exitCode: Int?
)

/**
 * 宿主主动查杀与访客 console shell 之间的文本协议。
 *
 * 串口是原始字节流：开机日志、shell 提示符、命令回显都会混在一起。每条命令
 * 用随机 nonce 派生的起止标记包住，并且**只承认独占一行的标记**，避免把
 * tty 回显出来的 `echo __YL_GUARD_E_...` 误当成真正的结束行。
 */
object GuestConsoleProtocol {

    private const val PREFIX = "__YL_GUARD_"
    private const val NONCE_RE = "^[0-9a-f]{16,64}$"
    private val ANSI_ESCAPE = Regex("\\u001B\\[[0-9;]*[A-Za-z]")

    fun build(command: String, nonce: String): String {
        require(nonce.matches(Regex(NONCE_RE))) { "nonce 必须是 16~64 位小写十六进制" }
        require('\n' !in command && '\r' !in command) { "命令必须是单行" }
        val start = marker("B", nonce)
        val end = marker("E", nonce)
        return "echo $start; { $command; } 2>&1; echo $end$?\n"
    }

    /**
     * 从累积的串口输出中提取一条完整回复；结束标记尚未到齐时返回 null。
     * 调用方应把尚未成形的末尾片段保留到下一次读取。
     */
    fun parse(transcript: String, nonce: String): ConsoleReply? {
        require(nonce.matches(Regex(NONCE_RE))) { "nonce 必须是 16~64 位小写十六进制" }
        val clean = ANSI_ESCAPE.replace(transcript, "")
        val start = marker("B", nonce)
        val end = marker("E", nonce)
        val sm = Regex("(?m)^" + Regex.escape(start) + "\\r?$").find(clean) ?: return null
        val em = Regex("(?m)^" + Regex.escape(end) + "(\\d+)\\r?$")
            .find(clean, sm.range.last + 1) ?: return null
        val body = clean.substring(sm.range.last + 1, em.range.first)
            .trim('\r', '\n')
        return ConsoleReply(output = body.trimEnd(), exitCode = em.groupValues[1].toIntOrNull())
    }

    private fun marker(kind: String, nonce: String): String = "$PREFIX${kind}_${nonce}__"
}
