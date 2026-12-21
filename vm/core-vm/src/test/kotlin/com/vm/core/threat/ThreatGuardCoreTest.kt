package com.vm.core.threat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreatGuardCoreTest {

    private val nonce = "0123456789abcdef01234567"

    @Test
    fun `rule database parses matches exact package names and round trips`() {
        val json = """
            {
              "schema": 1,
              "name": "unit-test-db",
              "version": "2026.12.20",
              "updatedAt": "2026-12-20",
              "rules": [
                {"id":"r1","packageName":"com.example.bad","note":"测试规则","severity":"MEDIUM"},
                {"id":"r2","packageName":"com.example.bad","note":"第二条规则"}
              ]
            }
        """.trimIndent()
        val db = ThreatDatabase.parse(json)
        assertEquals(2, db.ruleCount)
        assertEquals(listOf("r1", "r2"), db.matches("com.example.bad").map { it.id })
        assertTrue(db.matches("com.example.bad.extra").isEmpty())
        assertTrue(db.matches("com.example").isEmpty())
        assertEquals(ThreatSeverity.HIGH, db.matches("com.example.bad")[1].severity)

        val reparsed = ThreatDatabase.parse(db.toJson())
        assertEquals(db, reparsed)
        assertFalse(db.isEmpty)
    }

    @Test
    fun `invalid rule databases are rejected instead of being treated as clean`() {
        fun dbWithRule(rule: String) = """{"schema":1,"name":"x","rules":[$rule]}"""

        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse("""{"schema":2,"rules":[]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(dbWithRule("""{"id":"ok","packageName":"com.bad;rm -rf /"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(
                """{"schema":1,"rules":[
                    {"id":"dup","packageName":"com.a.one"},
                    {"id":"dup","packageName":"com.a.two"}
                ]}"""
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(dbWithRule("""{"id":"ok","packageName":"com.a.one","severity":"CRITICAL"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(dbWithRule("""{"id":"bad id","packageName":"com.a.one"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(dbWithRule("""{"id":"empty-rule","note":"no indicator"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(dbWithRule("""{"id":"bad-sha","sha256":"abc123"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreatDatabase.parse(
                dbWithRule("""{"id":"bad-sha","sha256":"zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"}""")
            )
        }
    }

    @Test
    fun `package rules and sha256 rules combine with and semantics`() {
        val h1 = "ab".repeat(32)
        val h2 = "cd".repeat(32)
        val h3 = "ef".repeat(32)
        val json = """
            {
              "schema": 1,
              "name": "mixed-rules",
              "rules": [
                {"id":"pkg-only","packageName":"com.example.one"},
                {"id":"hash-any","sha256":"${h1.uppercase()}"},
                {"id":"pkg-and-hash","packageName":"com.example.two","sha256":"$h2"},
                {"id":"pkg-and-other-hash","packageName":"com.example.three","sha256":"$h2"}
              ]
            }
        """.trimIndent()
        val db = ThreatDatabase.parse(json)
        assertEquals(h1, db.rules.first { it.id == "hash-any" }.sha256)
        assertTrue(db.rules.first { it.id == "hash-any" }.packageName == null)

        // 没有哈希时只评估纯包名规则；必须由 needsApkHash 指示调用方补算。
        assertTrue(db.needsApkHash("com.example.one"))
        assertTrue(db.needsApkHash("com.example.any"))
        assertEquals(listOf("pkg-only"), db.matches("com.example.one").map { it.id })
        assertTrue(db.matches("com.example.two").isEmpty())

        // 无包名限定的哈希规则命中任意包；带包名的规则要求哈希也一致。
        assertEquals(listOf("pkg-only", "hash-any"), db.matches("com.example.one", h1).map { it.id })
        assertEquals(listOf("hash-any"), db.matches("com.example.two", h1).map { it.id })
        assertEquals(listOf("pkg-and-hash"), db.matches("com.example.two", h2).map { it.id })
        assertEquals(listOf("pkg-and-other-hash"), db.matches("com.example.three", h2).map { it.id })
        assertEquals(listOf("hash-any"), db.matches("com.example.three", h1).map { it.id })
        assertTrue(db.matches("com.example.two", h3).isEmpty())
        assertEquals(db, ThreatDatabase.parse(db.toJson()))
    }

    @Test
    fun `scoped hash rules only request hash for named packages`() {
        val h1 = "a".repeat(64)
        val db = ThreatDatabase.parse(
            """{"schema":1,"name":"scoped","rules":[
                {"id":"scoped-hash","packageName":"com.example.scoped","sha256":"$h1"},
                {"id":"plain-pkg","packageName":"com.example.plain"}
            ]}"""
        )
        assertTrue(db.needsApkHash("com.example.scoped"))
        assertFalse(db.needsApkHash("com.example.plain"))
        assertFalse(db.needsApkHash("com.example.other"))
        assertEquals(listOf("plain-pkg"), db.matches("com.example.plain").map { it.id })
        assertEquals(listOf("scoped-hash"), db.matches("com.example.scoped", h1).map { it.id })
        assertTrue(db.matches("com.example.other", h1).isEmpty())
    }

    @Test
    fun `shell quoting and sha256sum output parsing are conservative`() {
        assertEquals("'/data/app/a b/base.apk'", GuestShell.quote("/data/app/a b/base.apk"))
        assertEquals("'/data/app/a'\\''b/base.apk'", GuestShell.quote("/data/app/a'b/base.apk"))
        assertThrows(IllegalArgumentException::class.java) { GuestShell.quote("/data/app/a\nb") }
        assertTrue(GuestShell.isSafeApkPath("/data/app/~~x==/com.foo-y==/base.apk"))
        assertFalse(GuestShell.isSafeApkPath("relative/base.apk"))
        assertFalse(GuestShell.isSafeApkPath("/data/app/a\rb"))
        assertFalse(GuestShell.isSafeApkPath("/" + "a".repeat(4096)))

        val hash = "ab".repeat(32)
        assertEquals(hash, GuestShell.parseSha256SumOutput("$hash  /data/app/x/base.apk\n"))
        assertEquals(hash, GuestShell.parseSha256SumOutput("stderr noise\n${hash.uppercase()}\t/data/app/x/base.apk\n"))
        assertNull(GuestShell.parseSha256SumOutput("abc123  /data/app/x/base.apk"))
        assertNull(GuestShell.parseSha256SumOutput("sha256sum: not found"))
    }

    @Test
    fun `pm list parser keeps only valid package lines and extracts apk path`() {
        val output = listOf(
            "[    0.000000] init: boot noise",
            "package:com.example.one\r",
            "package:/data/app/~~abc==/com.example.two-xyz==/base.apk=com.example.two",
            "package:/data/app/com.example.two-1/base.apk=com.example.two",
            "package:com.bad\$inject;rm -rf /",
            "package:com.example.one",
            "console:/ \$ "
        ).joinToString("\n")

        val packages = GuestPackageListParser.parse(output)
        assertEquals(listOf("com.example.one", "com.example.two"), packages.map { it.packageName })
        assertNull(packages[0].apkPath)
        assertEquals(
            "/data/app/~~abc==/com.example.two-xyz==/base.apk",
            packages[1].apkPath
        )
    }

    @Test
    fun `serial protocol ignores echoed command and extracts output plus exit code`() {
        val command = GuestConsoleProtocol.build("pm list packages -3", nonce)
        assertTrue(command.contains("echo __YL_GUARD_B_${nonce}__"))
        assertTrue(command.endsWith("\n"))

        val echoed = command.trimEnd('\n')
        val transcript = buildString {
            append("console:/ \$ ").append(echoed).append("\r\n")
            append("__YL_GUARD_B_").append(nonce).append("__\r\n")
            append("package:com.foo\r\npackage:com.bar\r\n")
            append("__YL_GUARD_E_").append(nonce).append("__0\r\n")
            append("console:/ \$ ")
        }
        val reply = GuestConsoleProtocol.parse(transcript, nonce)
        assertNotNull(reply)
        assertEquals(listOf("package:com.foo", "package:com.bar"), reply!!.output.lines())
        assertEquals(0, reply.exitCode)
    }

    @Test
    fun `serial protocol returns null for incomplete or mismatched replies`() {
        val start = "__YL_GUARD_B_${nonce}__"
        val end = "__YL_GUARD_E_${nonce}__"
        assertNull(GuestConsoleProtocol.parse("$start\npackage:com.foo\n", nonce))
        assertNull(GuestConsoleProtocol.parse("$start\nx\n__YL_GUARD_E_deadbeef__0\n", nonce))
        val failed = GuestConsoleProtocol.parse("noise\r\n$start\r\nam: bad\r\n${end}1\r\n", nonce)
        assertEquals("am: bad", failed!!.output)
        assertEquals(1, failed.exitCode)
    }

    @Test
    fun `scan report survives json round trip including null error`() {
        val report = ThreatScanReport(
            vmId = 2,
            scannedAt = 1797772800000L,
            ruleCount = 9,
            ruleSource = "unit-test",
            scannedPackages = 4,
            findings = listOf(
                ThreatFinding(
                    packageName = "com.example.bad",
                    ruleIds = listOf("r1", "r2"),
                    severity = ThreatSeverity.HIGH,
                    note = "测试",
                    stopAttempted = true,
                    stopped = false
                )
            )
        )
        val restored = ThreatScanReport.fromJson(report.toJson())
        assertEquals(report, restored)
        assertNull(restored!!.error)
        assertTrue(restored.successful)

        val failed = report.copy(findings = emptyList(), error = "规则库为空")
        val restoredFailed = ThreatScanReport.fromJson(failed.toJson())
        assertEquals(failed, restoredFailed)
        assertFalse(restoredFailed!!.successful)
    }

    @Test
    fun `guard backoff stays stable on success and grows exponentially on failures`() {
        val backoff = GuardBackoff()
        assertEquals(60_000L, backoff.delayAfter(success = true, consecutiveFailures = 0))
        assertEquals(60_000L, backoff.delayAfter(success = true, consecutiveFailures = 7))
        assertEquals(30_000L, backoff.delayAfter(success = false, consecutiveFailures = 0))
        assertEquals(30_000L, backoff.delayAfter(success = false, consecutiveFailures = 1))
        assertEquals(60_000L, backoff.delayAfter(success = false, consecutiveFailures = 2))
        assertEquals(120_000L, backoff.delayAfter(success = false, consecutiveFailures = 3))
        assertEquals(240_000L, backoff.delayAfter(success = false, consecutiveFailures = 4))
        assertEquals(300_000L, backoff.delayAfter(success = false, consecutiveFailures = 5))
        assertEquals(300_000L, backoff.delayAfter(success = false, consecutiveFailures = 8))
        // 一次成功后重新从 60s 稳定周期开始；失败计数清零由调用方负责。
        assertEquals(60_000L, backoff.delayAfter(success = true, consecutiveFailures = 8))
        assertEquals(30_000L, backoff.delayAfter(success = false, consecutiveFailures = 1))
    }
}
