package com.vm.app.threat

import android.content.Context
import android.util.Log
import com.vm.core.VmDiskStore
import com.vm.core.VmLogLevel
import com.vm.core.VmLogStore
import com.vm.core.threat.GuestPackageListParser
import com.vm.core.threat.ThreatFinding
import com.vm.core.threat.ThreatScanReport
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 主动查杀执行器：经访客 console shell 枚举第三方应用，按本地规则库精确匹配
 * 包名，命中的包逐个执行 `am force-stop`（只强停，不卸载、不改包状态）。
 *
 * 规则库为空、访客未开机、串口超时等都会返回带 [ThreatScanReport.error] 的
 * 报告，绝不把「没查成」当成「没发现」。
 */
object ThreatGuard {

    private const val TAG = "VmThreatGuard"
    private const val PREFS = "vm_threat_guard"
    private const val KEY_ENABLED = "auto_enabled"
    private const val KEY_LAST_PREFIX = "last_report_"

    private const val BOOT_TIMEOUT_MS = 8_000
    private const val LIST_TIMEOUT_MS = 15_000
    private const val STOP_TIMEOUT_MS = 8_000

    private val locks = ConcurrentHashMap<Int, Any>()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun recentReport(context: Context, vmId: Int): ThreatScanReport? =
        prefs(context).getString(KEY_LAST_PREFIX + vmId, null)?.let { ThreatScanReport.fromJson(it) }

    /**
     * 同步执行一次查杀；调用方负责放在后台线程。
     * @param trigger "manual" 或 "auto"（用于日志与持久化策略）。
     */
    fun scan(context: Context, vmId: Int, trigger: String = "manual"): ThreatScanReport {
        val app = context.applicationContext
        val lock = locks.computeIfAbsent(vmId) { Any() }
        synchronized(lock) {
            val startedAt = System.currentTimeMillis()
            val loaded = ThreatRuleStore.load(app)
            val db = loaded.database

            fun failed(message: String): ThreatScanReport {
                Log.w(TAG, "vm=$vmId 主动查杀未完成：$message")
                if (trigger == "manual") {
                    VmLogStore.from(app).record(
                        vmId, VmLogLevel.WARN, "ThreatGuard", "主动查杀未完成：$message"
                    )
                }
                return ThreatScanReport(
                    vmId = vmId,
                    scannedAt = startedAt,
                    ruleCount = db?.ruleCount ?: 0,
                    ruleSource = loaded.source,
                    scannedPackages = 0,
                    findings = emptyList(),
                    error = message
                )
            }

            if (db == null) {
                return failed("规则库加载失败：${loaded.error ?: "未知错误"}")
            }
            if (db.isEmpty) {
                return failed("规则库为空（0 条），请配置 threat_rules.json 后再执行")
            }
            val socketFile = File(VmDiskStore(app).logDir(vmId), "console.sock")
            if (!socketFile.exists()) {
                return failed("访客控制台尚未就绪，请确认实例已启动并进入系统")
            }

            try {
                GuestConsoleClient(socketFile).use { client ->
                    try {
                        client.connect()
                    } catch (t: Throwable) {
                        return failed("连接访客控制台失败：${t.message ?: t.javaClass.simpleName}")
                    }

                    val boot = client.execute("getprop sys.boot_completed", BOOT_TIMEOUT_MS)
                        ?: return failed("访客控制台无响应（等待开机状态超时）")
                    val bootState = boot.output.trim()
                    if (bootState != "1") {
                        return failed("访客尚未开机完成（sys.boot_completed=${bootState.ifBlank { "?" }}）")
                    }

                    val listing = client.execute("pm list packages -3", LIST_TIMEOUT_MS)
                        ?: return failed("枚举访客第三方应用超时")
                    if (listing.exitCode != 0) {
                        return failed(
                            "枚举访客第三方应用失败（exit=${listing.exitCode}）：${listing.output.take(120)}"
                        )
                    }

                    val packages = GuestPackageListParser.parse(listing.output)
                    val findings = ArrayList<ThreatFinding>()
                    for (pkg in packages) {
                        val matches = db.match(pkg.packageName)
                        if (matches.isEmpty()) continue
                        // 包名已经通过规则库与列表解析器的双重合法性校验，不含 shell 元字符。
                        val stopping = client.execute("am force-stop ${pkg.packageName}", STOP_TIMEOUT_MS)
                        val stopped = stopping?.exitCode == 0
                        val mostSevere = matches.maxByOrNull { it.severity.ordinal }!!
                        findings += ThreatFinding(
                            packageName = pkg.packageName,
                            ruleIds = matches.map { it.id },
                            severity = mostSevere.severity,
                            note = matches.map { it.note }.filter { it.isNotBlank() }
                                .distinct().joinToString("；"),
                            stopAttempted = true,
                            stopped = stopped
                        )
                    }

                    val report = ThreatScanReport(
                        vmId = vmId,
                        scannedAt = startedAt,
                        ruleCount = db.ruleCount,
                        ruleSource = loaded.source,
                        scannedPackages = packages.size,
                        findings = findings.sortedBy { it.packageName }
                    )
                    persist(app, report)
                    logSummary(app, report, trigger)
                    return report
                }
            } catch (t: Throwable) {
                return failed("主动查杀异常：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun persist(context: Context, report: ThreatScanReport) {
        prefs(context).edit().putString(KEY_LAST_PREFIX + report.vmId, report.toJson()).apply()
    }

    private fun logSummary(context: Context, report: ThreatScanReport, trigger: String) {
        val hitText = if (report.findings.isEmpty()) {
            "未命中规则库"
        } else {
            val stopped = report.findings.count { it.stopped }
            val names = report.findings.take(5).joinToString("、") { it.packageName }
            val more = if (report.findings.size > 5) " 等" else ""
            "命中 ${report.findings.size} 个应用，已强停 $stopped 个：$names$more"
        }
        val channel = if (trigger == "auto") "自动" else "手动"
        val message = "主动查杀完成（$channel）：扫描 ${report.scannedPackages} 个第三方应用，$hitText"
        Log.i(TAG, "vm=${report.vmId} $message")
        VmLogStore.from(context).record(
            report.vmId,
            if (report.findings.isEmpty()) VmLogLevel.INFO else VmLogLevel.WARN,
            "ThreatGuard",
            message
        )
    }
}
