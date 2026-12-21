package com.vm.app.threat

import android.content.Context
import android.util.Log
import com.vm.core.threat.GuardBackoff

/**
 * 跟随实例前台服务存活的主动防护循环。
 *
 * 实例运行时检查开关与规则库；有非空规则时才连访客串口。稳定状态每 60s 扫描一次；
 * 访客冷启动阶段尚未就绪或串口超时则按 [GuardBackoff] 指数退避（30s、60s、120s、
 * 240s、最多 300s），成功扫描后重新回到 60s，避免在 TCG 启动期反复打扰访客。
 */
class ThreatGuardDaemon(context: Context, private val vmId: Int) {

    private val appContext = context.applicationContext
    private val backoff = GuardBackoff()
    @Volatile
    private var worker: Thread? = null

    fun start() {
        if (worker != null) return
        worker = Thread({ loop() }, "yl-threat-guard-$vmId").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        worker?.interrupt()
        worker = null
    }

    private fun loop() {
        try {
            Thread.sleep(STARTUP_DELAY_MS)
            var consecutiveFailures = 0
            while (!Thread.currentThread().isInterrupted) {
                var success = true
                try {
                    if (ThreatGuard.isEnabled(appContext)) {
                        val loaded = ThreatRuleStore.load(appContext)
                        val db = loaded.database
                        if (db != null && !db.isEmpty) {
                            val report = ThreatGuard.scan(appContext, vmId, "auto")
                            success = report.successful
                            if (!report.successful) {
                                Log.d(TAG, "vm=$vmId 自动查杀暂未完成：${report.error}")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    success = false
                    Log.w(TAG, "vm=$vmId 自动查杀循环异常", t)
                }
                consecutiveFailures = if (success) 0 else (consecutiveFailures + 1).coerceAtMost(MAX_BACKOFF_STEPS)
                Thread.sleep(backoff.delayAfter(success, consecutiveFailures))
            }
        } catch (_: InterruptedException) {
            // 实例服务销毁时正常退出。
        }
    }

    companion object {
        private const val TAG = "VmThreatGuardDaemon"
        const val STARTUP_DELAY_MS = 20_000L
        private const val MAX_BACKOFF_STEPS = 8
    }
}
