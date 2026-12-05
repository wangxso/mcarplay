package com.mcarplay.app.airplay

import java.util.Locale

/**
 * AirPlay 日夜模式信号的统一解析。
 *
 * `/info nightMode` 与车载事件 `setNightMode` 都可能把布尔值编码成 Boolean 或 0/1，
 * 两者都接受，其他值保持未知，避免把畸形信号当成日间模式。
 */
internal object AirPlayNightMode {
    fun parse(value: Any?): Boolean? =
        when (value) {
            is Boolean -> value
            is Number ->
                when (value.toInt()) {
                    0 -> false
                    1 -> true
                    else -> null
                }

            is String ->
                when (value.trim().lowercase(Locale.ROOT)) {
                    "false", "0" -> false
                    "true", "1" -> true
                    else -> null
                }

            else -> null
        }

    fun label(night: Boolean): String = if (night) "夜间" else "日间"
}
