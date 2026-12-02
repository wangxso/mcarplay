package com.mcarplay.app.ui.car

import android.content.Intent
import java.util.UUID

/** A new projection gets its own dashboard task and launch identity, never another session's Activity. */
internal class DashboardActivityLaunch(
    token: UUID = UUID.randomUUID(),
) {
    private val sessionId = token.toString()

    fun matches(token: String?): Boolean = token == sessionId

    fun command(
        component: String,
        displayId: Int,
    ): String {
        require(component.matches(Regex("[a-zA-Z0-9_.$/]+"))) { "Invalid Android component" }
        require(displayId > 0) { "Expected a dashboard virtual display" }
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        return "am start --display $displayId -f 0x${flags.toString(16)} -n '$component' --es $EXTRA_SESSION $sessionId"
    }

    companion object {
        const val EXTRA_SESSION = "mcarplay_dashboard_session"
    }
}
