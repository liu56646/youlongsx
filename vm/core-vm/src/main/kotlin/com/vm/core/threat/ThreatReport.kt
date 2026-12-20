package com.vm.core.threat

/** 单个命中应用的处置结果。 */
data class ThreatFinding(
    val packageName: String,
    val ruleIds: List<String>,
    val severity: ThreatSeverity,
    val note: String,
    val stopAttempted: Boolean,
    val stopped: Boolean
)

/**
 * 一次主动查杀的完整结果。
 *
 * [error] 非空表示这次没有完成有效扫描（规则库错误、访客未开机、串口超时等），
 * 此时不能把「没有发现」当成「安全」。成功扫描但没有命中时 findings 为空。
 */
data class ThreatScanReport(
    val vmId: Int,
    val scannedAt: Long,
    val ruleCount: Int,
    val ruleSource: String,
    val scannedPackages: Int,
    val findings: List<ThreatFinding>,
    val error: String? = null
) {
    val successful: Boolean get() = error == null

    fun toJson(): String {
        val arr = org.json.JSONArray()
        findings.forEach { f ->
            arr.put(
                org.json.JSONObject()
                    .put("packageName", f.packageName)
                    .put("ruleIds", org.json.JSONArray(f.ruleIds))
                    .put("severity", f.severity.name)
                    .put("note", f.note)
                    .put("stopAttempted", f.stopAttempted)
                    .put("stopped", f.stopped)
            )
        }
        return org.json.JSONObject()
            .put("vmId", vmId)
            .put("scannedAt", scannedAt)
            .put("ruleCount", ruleCount)
            .put("ruleSource", ruleSource)
            .put("scannedPackages", scannedPackages)
            .put("error", error)
            .put("findings", arr)
            .toString()
    }

    companion object {
        fun fromJson(text: String): ThreatScanReport? = runCatching {
            val o = org.json.JSONObject(text)
            val arr = o.optJSONArray("findings") ?: org.json.JSONArray()
            val findings = ArrayList<ThreatFinding>(arr.length())
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val ids = f.optJSONArray("ruleIds") ?: org.json.JSONArray()
                val ruleIds = ArrayList<String>(ids.length())
                for (j in 0 until ids.length()) ruleIds += ids.getString(j)
                val severity = ThreatSeverity.values()
                    .firstOrNull { it.name == f.optString("severity") } ?: ThreatSeverity.HIGH
                findings += ThreatFinding(
                    packageName = f.optString("packageName"),
                    ruleIds = ruleIds,
                    severity = severity,
                    note = f.optString("note"),
                    stopAttempted = f.optBoolean("stopAttempted"),
                    stopped = f.optBoolean("stopped")
                )
            }
            ThreatScanReport(
                vmId = o.optInt("vmId"),
                scannedAt = o.optLong("scannedAt"),
                ruleCount = o.optInt("ruleCount"),
                ruleSource = o.optString("ruleSource"),
                scannedPackages = o.optInt("scannedPackages"),
                findings = findings,
                error = if (o.isNull("error")) null else o.optString("error")
            )
        }.getOrNull()
    }
}
