package com.mcarplay.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateActivityThreadingContractTest {
    @Test
    fun updateSourceLookupRunsInsideTheBackgroundTask() {
        val source = activitySource()
        val requestCheckStart = source.indexOf("private fun requestCheck()")
        val requestCheckEnd = source.indexOf("private fun relation(", requestCheckStart)
        val requestCheck = source.substring(requestCheckStart, requestCheckEnd)
        assertTrue(requestCheck.contains("task({ job ->"))
        assertTrue(requestCheck.contains("UpdatePreferences.fetchConfigured(preferences, includePreviews, job)"))
        assertFalse(requestCheck.contains("GitHubHttp.open("))
        assertFalse(requestCheck.contains("GiteeHttp.open("))
        assertTrue(source.contains("Bg.run(\"update-check\")"))
        assertTrue(source.contains("work(job).also { job.check() }"))
    }

    private fun activitySource(): String {
        val candidates =
            listOf(
                File("src/main/java/com/mcarplay/app/update/UpdateActivity.kt"),
                File("app/src/main/java/com/mcarplay/app/update/UpdateActivity.kt"),
            )
        return requireNotNull(candidates.firstOrNull(File::isFile)).readText()
    }
}
