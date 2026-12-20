package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InternetNetworkUiContractTest {
    private val repo = SourceTree.repoRoot
    private val activity by lazy { SourceTree.mainKotlinFiles.getValue("MainActivity.kt").readText() }
    private val layout by lazy { File(repo, "app/src/main/res/layout/activity_main.xml").readText() }
    private val zh by lazy { File(repo, "app/src/main/res/values/strings_main.xml").readText() }
    private val en by lazy { File(repo, "app/src/main/res/values-en/strings_main.xml").readText() }

    @Test
    fun phoneModeCarHotspotDefaultOffersWlanEntryWithoutDeletingSavedNetworks() {
        // issue #312：手机流量优先但系统仍用车机热点上网时，首页给出原因与「去 WLAN 设置」入口。
        assertTrue("activity_main 必须有 heroWlanEntry 入口", layout.contains("""android:id="@+id/heroWlanEntry""""))
        assertTrue(
            "入口文案必须是「去 WLAN 设置」",
            layout.contains("""android:text="@string/main_internet_open_wlan""""),
        )
        assertTrue(
            "入口初始必须隐藏，避免非 PHONE 模式下出现",
            Regex("""<TextView\s+android:id="@\+id/heroWlanEntry"(?s).*?/>""")
                .find(layout)
                ?.value
                ?.contains("""android:visibility="gone"""") == true,
        )
        assertTrue("入口点击必须打开系统 WLAN 设置", activity.contains("Settings.ACTION_WIFI_SETTINGS"))
        assertTrue("显示状态必须由 ProjectionInternetStatus 判定", activity.contains("status.phoneModeCarHotspotDefault"))
        assertTrue("离开连接态必须收起入口", activity.contains("updateInternetWlanAction(false)"))
        listOf(
            "main_internet_phone_car_default",
            "main_internet_phone_car_default_offline",
            "main_internet_open_wlan",
            "ma_wlan_settings_failed",
        ).forEach { key ->
            assertTrue("中文缺少 $key", string(zh, key).isNotBlank())
            assertTrue("English missing $key", string(en, key).isNotBlank())
        }
        assertTrue("中文提示必须说明热点被系统 WLAN 保存", string(zh, "main_internet_phone_car_default").contains("系统 WLAN 里保存"))
        assertTrue("中文提示必须给出忘记入口", string(zh, "main_internet_phone_car_default").contains("忘记"))
        assertTrue(
            "English hint must name the saved system WLAN",
            string(en, "main_internet_phone_car_default").contains("saved in Android WLAN"),
        )
        assertTrue("English hint must offer forgetting", string(en, "main_internet_phone_car_default").contains("Forget"))
    }

    @Test
    fun internetNetworkUsesThreeStatePickerInsteadOfTwoStateSwitch() {
        assertTrue(layout.contains("""android:id="@+id/rowInternetNetwork""""))
        assertTrue(layout.contains("""android:id="@+id/networkPrefDesc""""))
        assertTrue(
            "activity_main 初始文案必须是默认 PHONE 描述，而不是 AUTO 描述",
            layout.contains("""android:text="@string/main_internet_network_phone_desc""""),
        )
        assertFalse("不得残留未使用的实验区 id", layout.contains("experimentalTemporaryWifiSection"))
        assertTrue("三态行必须暴露无障碍 stateDescription", activity.contains("row.stateDescription"))
        assertTrue("三态行必须暴露当前选择 contentDescription", activity.contains("row.contentDescription"))
        assertFalse("旧 2-state 开关必须移除", layout.contains("switchCarNetwork"))
        assertFalse(activity.contains("switchCarNetwork"))
        assertTrue(activity.contains("showInternetNetworkPicker()"))
        assertTrue(activity.contains("updateInternetNetworkRow()"))
        assertTrue(activity.contains("InternetNetwork.AUTO -> R.string.main_internet_network_auto"))
        assertTrue(activity.contains("InternetNetwork.PHONE -> R.string.main_internet_network_phone"))
        assertTrue(activity.contains("InternetNetwork.CAR -> R.string.main_internet_network_car"))
    }

    @Test
    fun threeStateLabelsAndDescriptionsExistInBothLanguages() {
        val keys =
            listOf(
                "main_internet_network_auto",
                "main_internet_network_auto_desc",
                "main_internet_network_phone",
                "main_internet_network_phone_desc",
                "main_internet_network_car",
                "main_internet_network_car_desc",
                "main_internet_network_needs_shizuku",
                "main_internet_network_selected",
                "main_internet_network_not_selected",
            )
        keys.forEach { key ->
            assertTrue("中文缺少 $key", string(zh, key).isNotBlank())
            assertTrue("English missing $key", string(en, key).isNotBlank())
        }
        assertTrue(string(zh, "main_internet_network_auto").contains("自动"))
        assertTrue(string(zh, "main_internet_network_auto").contains("按 Shizuku"))
        assertFalse(string(zh, "main_internet_network_auto").contains("推荐"))
        assertTrue(string(en, "main_internet_network_auto").contains("Automatic"))
        assertTrue(string(en, "main_internet_network_auto").contains("by Shizuku"))
        assertFalse(string(en, "main_internet_network_auto").contains("recommended"))
        assertTrue(string(zh, "main_internet_network_phone").contains("手机流量"))
        assertTrue(string(zh, "main_internet_network_phone").contains("默认"))
        assertTrue(string(en, "main_internet_network_phone").contains("phone data", ignoreCase = true))
        assertTrue(string(en, "main_internet_network_phone").contains("default"))
        assertTrue(string(zh, "main_internet_network_car").contains("车机"))
        assertTrue(string(en, "main_internet_network_car").contains("car Wi-Fi"))
        assertTrue(string(zh, "main_internet_network_auto_desc").contains("Shizuku"))
        assertTrue(string(en, "main_internet_network_auto_desc").contains("Shizuku"))
        assertTrue("AUTO 描述必须说明会话开始冻结", string(zh, "main_internet_network_auto_desc").contains("冻结"))
        assertTrue(
            "AUTO description must mention session-start freeze",
            string(en, "main_internet_network_auto_desc").contains("frozen", ignoreCase = true),
        )
        assertFalse("选择器按钮不得再用 ✓ 文本前缀代替选中语义", activity.contains("if (option == current) \"✓ "))
        assertTrue("选择器必须传递 selected 语义", activity.contains("selected = option == current"))
        assertTrue("选择器必须传递未选中 radio 文案", activity.contains("main_internet_network_not_selected"))
        val dialogCode = File(repo, "app/src/main/java/com/mcarplay/app/ui/DarkMessageDialog.kt").readText()
        assertTrue("DarkMessageDialog 必须应用 Action.selected", dialogCode.contains("isSelected = selected"))
        assertTrue("DarkMessageDialog 必须暴露 stateDescription", dialogCode.contains("stateDescription = it"))
        assertTrue(string(zh, "lay_temporary_wifi_join_desc").contains("自动"))
        assertTrue(string(zh, "lay_temporary_wifi_join_desc").contains("Shizuku"))
        assertTrue(string(en, "lay_temporary_wifi_join_desc").contains("Automatic"))
        assertTrue(string(en, "lay_temporary_wifi_join_desc").contains("Shizuku"))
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
