package com.mcarplay.app

import android.os.Bundle
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.mcarplay.app.settings.BtEnhancementPanelFragment
import com.mcarplay.app.settings.DisplayPanelFragment
import com.mcarplay.app.settings.SettingsNavigationHost
import com.mcarplay.app.settings.SettingsToastHost
import com.mcarplay.app.ui.EdgeToEdge

/**
 * 车机设置页：承载 [DisplayPanelFragment] 及其子页面 [BtEnhancementPanelFragment]。
 * 随系统浅/深色切换，颜色全部来自 `ui_*` 令牌。
 */
class SettingsContentActivity :
    AppCompatActivity(),
    SettingsToastHost,
    SettingsNavigationHost {
    private lateinit var titleView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings_content)
        EdgeToEdge.padContent(this)
        titleView = findViewById(R.id.contentTitle)
        findViewById<ImageView>(R.id.btnBack).setOnClickListener { handleBackNavigation() }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = handleBackNavigation()
            },
        )
        supportFragmentManager.addOnBackStackChangedListener { syncHeaderTitle() }

        if (savedInstanceState == null && supportFragmentManager.findFragmentById(R.id.settingsContainer) == null) {
            val initialPanel = intent.getStringExtra(EXTRA_INITIAL_PANEL)
            val fragment =
                if (initialPanel == PANEL_BT_ENHANCEMENT) {
                    BtEnhancementPanelFragment()
                } else {
                    DisplayPanelFragment()
                }
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.settingsContainer, fragment)
                .commit()
        }
        syncHeaderTitle()
    }

    override fun openBtEnhancements() {
        if (supportFragmentManager.findFragmentById(R.id.settingsContainer) is BtEnhancementPanelFragment) return
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.settingsContainer, BtEnhancementPanelFragment())
            .addToBackStack(BACKSTACK_BT_ENHANCEMENTS)
            .commit()
    }

    override fun setHeaderTitle(title: CharSequence) {
        if (::titleView.isInitialized) titleView.text = title
    }

    override fun showToast(text: String) {
        android.widget.Toast
            .makeText(this, text, android.widget.Toast.LENGTH_SHORT)
            .show()
    }

    private fun handleBackNavigation() {
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
        } else {
            finish()
        }
    }

    private fun syncHeaderTitle() {
        val current = supportFragmentManager.findFragmentById(R.id.settingsContainer)
        val initialBt = intent.getStringExtra(EXTRA_INITIAL_PANEL) == PANEL_BT_ENHANCEMENT
        val isBtSubpage =
            current is BtEnhancementPanelFragment ||
                (current == null && initialBt) ||
                supportFragmentManager.backStackEntryCount > 0
        titleView.setText(if (isBtSubpage) R.string.bt_l7_title else R.string.car_settings)
    }

    companion object {
        const val EXTRA_INITIAL_PANEL = "initial_panel"
        const val PANEL_DISPLAY = "display"
        const val PANEL_BT_ENHANCEMENT = "bt_enhancement"
        private const val BACKSTACK_BT_ENHANCEMENTS = "bt_enhancements"
    }
}
