package com.mcarplay.app.diagnostics

import org.json.JSONObject

/** 自动连接从蓝牙广播到会话启动的固定阶段。 */
internal enum class AutoConnectTraceStage(
    val value: String,
) {
    ACL_TRIGGER("ACL_TRIGGER"),
    FOREGROUND_SERVICE("FOREGROUND_SERVICE"),
    SESSION_START("SESSION_START"),
    CANCEL("CANCEL"),
}

/** 自动连接诊断事件的结果；只使用固定词，避免把异常文本当成已确认原因。 */
internal enum class AutoConnectTraceResult(
    val value: String,
) {
    ACCEPTED("ACCEPTED"),
    DUPLICATE("DUPLICATE"),
    REQUESTED("REQUESTED"),
    STARTED("STARTED"),
    REJECTED("REJECTED"),
    CANCELLED("CANCELLED"),
    FAILED("FAILED"),
}

/**
 * 构造 `AUTO_CONNECT` JSONL 记录。
 *
 * 该记录早于 [ConnectionTimeline.begin]，因此单独采用 `requestId`；进入会话后再用
 * `attempt` 关联后续 WiFi/RECORD/CarWith 里程碑。地址、SSID 和异常消息都不进入此记录。
 */
internal fun autoConnectTraceRecord(
    stage: AutoConnectTraceStage,
    result: AutoConnectTraceResult,
    requestId: Long?,
    attempt: String? = null,
    detail: String = "",
    wallTimeMs: Long,
    elapsedRealtimeMs: Long,
): JSONObject =
    JSONObject()
        .put("event", "AUTO_CONNECT")
        .put("timeMs", wallTimeMs)
        .put("elapsedRealtimeMs", elapsedRealtimeMs)
        .put("stage", stage.value)
        .put("result", result.value)
        .apply {
            requestId?.takeIf { it > 0L }?.let { put("requestId", it) }
            attempt?.takeIf { it.isNotBlank() }?.let { put("attempt", it) }
            detail.takeIf { it.isNotBlank() }?.let { put("detail", it) }
        }
