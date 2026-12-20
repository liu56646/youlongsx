package com.vm.app.threat

import android.content.Context
import com.vm.core.threat.ThreatDatabase
import java.io.File

/**
 * 读取主动查杀规则库。
 *
 * 优先级：
 * 1. 应用外部文件目录下的 `threat_rules.json`（方便通过 adb push 更新真实规则库）；
 * 2. APK 内置 assets 的 `threat_rules.json`（仓库默认只带一条自检占位规则）。
 *
 * 外部规则库一旦存在就严格使用；解析失败会显式报错，不会静默回落，
 * 否则误以为在运行真实规则库反而更危险。
 */
object ThreatRuleStore {

    const val ASSET_NAME = "threat_rules.json"
    const val OVERRIDE_NAME = "threat_rules.json"

    data class Loaded(
        val database: ThreatDatabase?,
        val source: String,
        val error: String? = null
    )

    fun overrideFile(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, OVERRIDE_NAME)

    fun load(context: Context): Loaded {
        val override = overrideFile(context)
        if (override.isFile) {
            return try {
                Loaded(ThreatDatabase.parse(override.readText(Charsets.UTF_8)), override.absolutePath)
            } catch (t: Throwable) {
                Loaded(null, override.absolutePath, t.message ?: t.javaClass.simpleName)
            }
        }
        return try {
            val text = context.assets.open(ASSET_NAME)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            Loaded(ThreatDatabase.parse(text), "内置规则")
        } catch (t: Throwable) {
            Loaded(null, "内置规则", t.message ?: t.javaClass.simpleName)
        }
    }
}
