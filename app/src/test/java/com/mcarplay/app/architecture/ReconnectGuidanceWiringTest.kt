package com.mcarplay.app.architecture

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReconnectGuidanceWiringTest {
    private val repo = SourceTree.repoRoot
    private val activity = SourceTree.mainKotlinFiles.getValue("MainActivity.kt").readText()
    private val layout = File(repo, "app/src/main/res/layout/activity_main.xml").readText()
    private val zh = File(repo, "app/src/main/res/values/strings_main.xml").readText()
    private val en = File(repo, "app/src/main/res/values-en/strings_main.xml").readText()

    @Test
    fun activeCircuitBreakerShowsGuidanceOnTheMainScreen() {
        val guidanceView =
            layout
                .substringAfter("""android:id="@+id/reconnectGuidance"""")
                .substringBefore("/>")
        assertTrue("引导卡必须默认隐藏", guidanceView.contains("""android:visibility="gone""""))
        assertTrue("引导卡必须使用专门的文案", guidanceView.contains("""android:text="@string/main_reconnect_guidance""""))

        assertTrue(
            "MainActivity 必须绑定引导卡",
            activity.contains("reconnectGuidance = findViewById(R.id.reconnectGuidance)"),
        )
    }

    @Test
    fun guidanceCoversPairingRemovalAndCompetingConnectionsInBothLanguages() {
        val zhGuidance = string(zh, "main_reconnect_guidance")
        val enGuidance = string(en, "main_reconnect_guidance")

        listOf("手机", "车机", "删除", "重新配对", "mcarplay", "CarPlay", "蓝牙").forEach {
            assertTrue("中文引导缺少「$it」", zhGuidance.contains(it))
        }
        listOf("phone", "head unit", "Remove", "pair again", "mcarplay", "CarPlay", "Bluetooth").forEach {
            assertTrue("English guidance is missing \"$it\"", enGuidance.contains(it))
        }
    }

    private fun string(
        xml: String,
        key: String,
    ): String =
        Regex("""<string name="$key">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)
            ?.groupValues
            ?.get(1)
            ?: error("missing string resource $key")
}
