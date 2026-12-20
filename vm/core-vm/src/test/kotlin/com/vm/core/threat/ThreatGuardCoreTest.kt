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
        assertEquals(listOf("r1", "r2"), db.match("com.example.bad").map { it.id })
        assertTrue(db.match("com.example.bad.extra").isEmpty())
        assertTrue(db.match("com.example").isEmpty())
        assertEquals(ThreatSeverity.HIGH, db.match("com.example.bad")[1].severity)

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
}
