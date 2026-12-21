package com.vm.core.threat

/**
 * 主动防护的周期调度策略（纯 JVM，可单测）。
 *
 * 稳定状态每 [stableIntervalMs] 检查一次；访客尚未开机、串口超时或扫描失败时，
 * 从 [firstRetryMs] 开始指数退避，避免在 TCG 冷启动阶段反复连接串口、占用访客 CPU。
 * 一次成功扫描会重置退避并在下一次调度回到稳定间隔。
 */
class GuardBackoff(
    private val firstRetryMs: Long = 30_000L,
    private val stableIntervalMs: Long = 60_000L,
    private val maxRetryMs: Long = 300_000L
) {

    init {
        require(firstRetryMs > 0L) { "firstRetryMs must be positive" }
        require(stableIntervalMs > 0L) { "stableIntervalMs must be positive" }
        require(maxRetryMs >= firstRetryMs) { "maxRetryMs must be >= firstRetryMs" }
    }

    /**
     * @param success 本轮扫描是否成功完成（关闭防护/无规则时也按稳定间隔轮询）
     * @param consecutiveFailures 连续失败次数；成功时忽略
     */
    fun delayAfter(success: Boolean, consecutiveFailures: Int): Long {
        if (success) return stableIntervalMs
        val exponent = (consecutiveFailures.coerceAtLeast(1) - 1).coerceAtMost(MAX_EXPONENT)
        val backoff = firstRetryMs * (1L shl exponent)
        return minOf(maxRetryMs, backoff)
    }

    private companion object {
        const val MAX_EXPONENT = 8
    }
}
