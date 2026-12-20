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
 * 一条主动查杀规则：精确匹配访客内第三方应用的包名。
 *
 * 当前只做包名级匹配，不读取 APK 内容、签名或证书；规则库由调用方提供，
 * 核心层不内置任何真实恶意软件特征数据。
 */
data class ThreatRule(
    val id: String,
    val packageName: String,
    val note: String = "",
    val severity: ThreatSeverity = ThreatSeverity.HIGH
)

/**
 * 可在宿主 JVM 上解析和测试的本地威胁规则库。
 *
 * JSON 结构：
 * `{"schema":1,"name":"...","version":"...","updatedAt":"...",
 *   "rules":[{"id":"...","packageName":"com.example.app","note":"...","severity":"HIGH"}]}`
 */
data class ThreatDatabase(
    val schema: Int,
    val name: String,
    val version: String,
    val updatedAt: String,
    val rules: List<ThreatRule>
) {

    private val byPackage: Map<String, List<ThreatRule>> = rules.groupBy { it.packageName }

    val ruleCount: Int get() = rules.size

    /** 返回命中的全部规则；未命中返回空列表。 */
    fun match(packageName: String): List<ThreatRule> = byPackage[packageName].orEmpty()

    /** 一条规则都没有的规则库不能用于判清白。 */
    val isEmpty: Boolean get() = rules.isEmpty()

    fun toJson(): String {
        val arr = JSONArray()
        rules.forEach { rule ->
            arr.put(
                JSONObject()
                    .put("id", rule.id)
                    .put("packageName", rule.packageName)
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

        fun isValidPackageName(value: String): Boolean = PACKAGE_NAME.matches(value)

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
                val pkg = o.optString("packageName").trim()
                require(isValidPackageName(pkg)) { "规则 $id 的 packageName 非法" }
                val note = o.optString("note").trim().take(MAX_NOTE_LENGTH)
                val severityName = o.optString("severity", "HIGH").trim().uppercase(Locale.ROOT)
                val severity = ThreatSeverity.values().firstOrNull { it.name == severityName }
                    ?: throw IllegalArgumentException("规则 $id 的 severity 非法：$severityName")
                rules += ThreatRule(id = id, packageName = pkg, note = note, severity = severity)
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
