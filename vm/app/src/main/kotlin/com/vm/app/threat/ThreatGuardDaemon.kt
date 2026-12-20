package com.vm.app.threat

import android.content.Context
import android.util.Log

/**
 * 跟随实例前台服务存活的主动防护循环。
 *
 * 实例运行时每 [INTERVAL_MS] 检查一次开关与规则库；有非空规则时才连访客串口。
 * 访客冷启动需要数分钟，首次延迟 [STARTUP_DELAY_MS] 再试，未开机成功则下个周期重试。
 */
class ThreatGuardDaemon(context: Context, private val vmId: Int) {

    private val appContext = context.applicationContext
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
            while (!Thread.currentThread().isInterrupted) {
                try {
                    if (ThreatGuard.isEnabled(appContext)) {
                        val loaded = ThreatRuleStore.load(appContext)
                        val db = loaded.database
                        if (db != null && !db.isEmpty) {
                            val report = ThreatGuard.scan(appContext, vmId, "auto")
                            if (!report.successful) {
                                Log.d(TAG, "vm=$vmId 自动查杀暂未完成：${report.error}")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "vm=$vmId 自动查杀循环异常", t)
                }
                Thread.sleep(INTERVAL_MS)
            }
        } catch (_: InterruptedException) {
            // 实例服务销毁时正常退出。
        }
    }

    companion object {
        private const val TAG = "VmThreatGuardDaemon"
        const val STARTUP_DELAY_MS = 20_000L
        const val INTERVAL_MS = 60_000L
    }
}
