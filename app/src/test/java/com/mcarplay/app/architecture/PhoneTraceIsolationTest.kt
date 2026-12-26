package com.mcarplay.app.architecture

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhoneTraceIsolationTest {
    @Test
    fun phoneTraceBenchControlSurfaceStaysRemoteOnlyAndWhitelisted() {
        val repo = SourceTree.repoRoot
        SourceTree.mainKotlinFiles.keys.forEach { path ->
            val code = SourceTree.scan(path).code
            assertFalse(
                "bench_* must not appear in main sources: $path",
                code.contains("\"bench_open\"") || code.contains("\"bench_poll\"") || code.contains("\"bench_close\""),
            )
        }
        val remoteRoot = File(repo, "app/src/remote/java")
        val remoteText =
            remoteRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertTrue("remote bridge exposes bench_open", remoteText.contains("\"bench_open\""))
        assertTrue("remote bridge exposes bench_poll", remoteText.contains("\"bench_poll\""))
        assertTrue("remote bridge exposes bench_close", remoteText.contains("\"bench_close\""))
        // No new listener ports or arbitrary command execution in the phone-trace contract.
        val bridge = File(remoteRoot, "com/mcarplay/app/bridge/BridgeCommands.kt").readText()
        assertTrue(!bridge.contains("ServerSocket") && !bridge.contains("Runtime.getRuntime"))
        val schema = File(repo, "docs/phone-trace/v1/phone-trace.schema.json").readText()
        assertTrue(schema.contains("\"const\": \"phone-trace/v1\""))
        val fixturesDir = File(repo, "docs/phone-trace/v1/fixtures")
        val fixtures = fixturesDir.listFiles().orEmpty().filter { it.extension == "ndjson" }
        assertTrue("fixtures present", fixtures.size >= 7)
        var traceFixtures = 0
        fixtures.forEach { file ->
            file.readLines().filter { it.isNotBlank() }.forEach { line ->
                val record = JSONObject(line)
                val schema = record.getString("schema")
                assertTrue(schema == "phone-trace/v1" || schema == "phone-trace-bench/v1")
                if (schema == "phone-trace/v1") traceFixtures++
            }
        }
        assertTrue("phone-trace records present", traceFixtures >= 60)
    }
}
