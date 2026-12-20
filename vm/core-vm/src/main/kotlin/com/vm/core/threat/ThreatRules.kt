package com.vm.core.threat

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class ThreatSeverity {
    LOW,
    MEDIUM,
    HIGH
}

/**
 * 一条主动查杀规则，支持两种精确指标（可单独使用，也可同时使用）：
 * - [packageName]：访客第三方应用包名；
 * - [sha256]：访客 `base.apk` 整文件 SHA-256（小写十六进制）。
 *
 * 只有包名时按元数据匹配；只有 SHA-256 时按内容匹配任意第三方包；两者都有时
 * 必须同时成立（AND），既能把哈希计算限定在指定包，也能降低误报。
 * 当前不读取签名证书、DEX 或行为特征，核心层不内置真实恶意软件特征数据。
 */
data class ThreatRule(
    val id: String,
    val packageName: String? = null,
    val sha256: String? = null,
    val note: String = "",
    val severity: ThreatSeverity = ThreatSeverity.HIGH
)

/**
 * 可在宿主 JVM 上解析和测试的本地威胁规则库。
 *
 * JSON 结构：
 * `{"schema":1,"name":"...","version":"...","updatedAt":"...",
 *   "rules":[{"id":"...","packageName":"com.example.app",
 *             "sha256":"<64 hex>","note":"...","severity":"HIGH"}]}`
 * `packageName` 与 `sha256` 至少提供一个。
 */
data class ThreatDatabase(
    val schema: Int,
    val name: String,
    val version: String,
    val updatedAt: String,
    val rules: List<ThreatRule>
) {

    private val byPackage: Map<String, List<ThreatRule>> =
        rules.filter { it.packageName != null }.groupBy { it.packageName!! }
    private val bySha256: Map<String, List<ThreatRule>> =
        rules.filter { it.sha256 != null }.groupBy { it.sha256!! }
    private val hasUnscopedHashRule: Boolean =
        rules.any { it.sha256 != null && it.packageName == null }

    val ruleCount: Int get() = rules.size

    /**
     * 返回与该包命中的全部规则（按规则库声明顺序、id 去重）。
     *
     * [apkSha256] 为 null 表示尚未/无需计算 APK 哈希：此时只评估纯包名规则，
     * 含 SHA-256 的规则一律不命中。调用方可通过 [needsApkHash] 判断是否必须先补哈希，
     * 以免把「没算哈希」误当成未命中。
     */
    fun matches(packageName: String, apkSha256: String? = null): List<ThreatRule> {
        val hitIds = LinkedHashSet<String>()
        val out = ArrayList<ThreatRule>()
        for (r in byPackage[packageName].orEmpty()) {
            if (r.sha256 == null || r.sha256 == apkSha256) {
                if (hitIds.add(r.id)) out.add(r)
            }
        }
        if (apkSha256 != null) {
            for (r in bySha256[apkSha256].orEmpty()) {
                if (r.packageName == null || r.packageName == packageName) {
                    if (hitIds.add(r.id)) out.add(r)
                }
            }
        }
        return out
    }

    /**
     * 扫描 [packageName] 前是否需要计算其 base.apk SHA-256：
     * 规则库含无包名限定的哈希规则时每个第三方包都要算；否则只有被
     * 「包名 + SHA-256」规则点名的包需要算。
     */
    fun needsApkHash(packageName: String): Boolean =
        hasUnscopedHashRule || byPackage[packageName].orEmpty().any { it.sha256 != null }

    /** 一条规则都没有的规则库不能用于判清白。 */
    val isEmpty: Boolean get() = rules.isEmpty()

    fun toJson(): String {
        val arr = JSONArray()
        rules.forEach { rule ->
            arr.put(
                JSONObject()
                    .put("id", rule.id)
                    .put("packageName", rule.packageName)
                    .put("sha256", rule.sha256)
                    .put("note", rule.note)
                    .put("severity", rule.severity.name)
            )
        }
        return JSONObject()
            .put("schema", schema)
            .put("name", name)
            .put("version", version)
            .put("updatedAt", updatedAt)
            .put("rules", arr)
            .toString()
    }

    companion object {
        const val SCHEMA = 1
        const val MAX_RULES = 10_000
        const val MAX_NOTE_LENGTH = 240
        private val SKU_ID = Regex("^[A-Za-z0-9._-]{1,80}$")
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        fun isValidPackageName(value: String): Boolean = PACKAGE_NAME.matches(value)
        fun isValidSha256(value: String): Boolean = SHA256_HEX.matches(value)

        /**
         * 严格解析规则库。结构错误、重复 id、非法包名或未知级别都会抛出
         * [IllegalArgumentException]，避免半损坏的规则库被误当成「查杀通过」。
         */
        fun parse(text: String): ThreatDatabase {
            val root = JSONObject(text)
            val schema = root.optInt("schema", -1)
            require(schema == SCHEMA) { "不支持的规则库 schema=$schema" }
            val name = root.optString("name").trim().ifEmpty { "未命名规则库" }
            val version = root.optString("version").trim()
            val updatedAt = root.optString("updatedAt").trim()
            val arr = root.optJSONArray("rules") ?: JSONArray()
            require(arr.length() <= MAX_RULES) { "规则数超过上限 $MAX_RULES" }

            val seenIds = HashSet<String>()
            val rules = ArrayList<ThreatRule>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id").trim()
                require(SKU_ID.matches(id)) { "第 ${i + 1} 条规则 id 非法" }
                require(seenIds.add(id)) { "规则 id 重复：$id" }
                val pkg = o.optString("packageName").trim().ifEmpty { null }
                val sha = o.optString("sha256").trim().lowercase(Locale.ROOT).ifEmpty { null }
                require(pkg != null || sha != null) { "规则 $id 必须至少提供 packageName 或 sha256" }
                if (pkg != null) require(isValidPackageName(pkg)) { "规则 $id 的 packageName 非法" }
                if (sha != null) require(isValidSha256(sha)) { "规则 $id 的 sha256 必须是 64 位十六进制" }
                val note = o.optString("note").trim().take(MAX_NOTE_LENGTH)
                val severityName = o.optString("severity", "HIGH").trim().uppercase(Locale.ROOT)
                val severity = ThreatSeverity.values().firstOrNull { it.name == severityName }
                    ?: throw IllegalArgumentException("规则 $id 的 severity 非法：$severityName")
                rules += ThreatRule(id = id, packageName = pkg, sha256 = sha, note = note, severity = severity)
            }
            return ThreatDatabase(schema, name, version, updatedAt, rules)
        }
    }
}

/** 访客内已安装的第三方应用（可带 base.apk 路径）。 */
data class GuestPackage(
    val packageName: String,
    val apkPath: String? = null
)

/** 解析 `pm list packages -3` / `pm list packages -3 -f` 的串口输出。 */
object GuestPackageListParser {

    private val ANSI_ESCAPE = Regex("\\u001B\\[[0-9;]*[A-Za-z]")

    fun parse(output: String): List<GuestPackage> {
        val result = LinkedHashMap<String, GuestPackage>()
        ANSI_ESCAPE.replace(output, "")
            .split('\n')
            .asSequence()
            .map { it.trim().trim('\r') }
            .filter { it.startsWith("package:") }
            .forEach { raw ->
                var value = raw.removePrefix("package:").trim()
                var apkPath: String? = null
                val eq = value.lastIndexOf('=')
                if (eq > 0) {
                    val left = value.substring(0, eq)
                    val right = value.substring(eq + 1)
                    if (left.endsWith(".apk") && ThreatDatabase.isValidPackageName(right)) {
                        apkPath = left.ifBlank { null }
                        value = right
                    }
                }
                if (!ThreatDatabase.isValidPackageName(value)) return@forEach
                val existing = result[value]
                if (existing == null) {
                    result[value] = GuestPackage(value, apkPath)
                } else if (existing.apkPath == null && apkPath != null) {
                    result[value] = existing.copy(apkPath = apkPath)
                }
            }
        return result.values.toList()
    }
}
