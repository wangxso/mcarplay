package com.mcarplay.app.bridge

import android.content.Context
import android.content.Intent
import com.mcarplay.app.SessionController
import com.mcarplay.app.carlife.CarLifeDiagnostics
import com.mcarplay.app.diagnostics.PhoneTraceRecorder
import org.json.JSONObject

/**
 * 调试命令白名单（**绝不放开任意 shell/反射**——远程通道被劫持时的爆炸半径
 * 限定在这几个动作）。全部走既有公开 API，遵守「UI 线程禁 shell」约定。
 *
 * 远程发起/断开连接时必须「悬浮窗提示 + 自动跳主界面」：用户此刻多半停在
 * 调试设置页（地址输入页），不跳走就看不到连接进度（2026-10-21 用户实测反馈）。
 */
object BridgeCommands {
    private const val INVALID_LONG = Long.MIN_VALUE

    fun handle(
        context: Context?,
        name: String,
        args: JSONObject,
    ): JSONObject {
        val ctx =
            context?.applicationContext
                ?: return fail("应用上下文未就绪")
        return when (name) {
            "ping" -> JSONObject().put("ok", true).put("detail", "pong ${System.currentTimeMillis()}")

            "get_state" -> {
                val snapshot = SessionController.refreshSessionSnapshot()
                JSONObject()
                    .put("ok", true)
                    .put("detail", snapshot.bridgeStateDetail(SessionController.statusLine()))
            }

            "get_bluetooth_diagnostics" ->
                JSONObject()
                    .put("ok", true)
                    .put("detail", SessionController.bluetoothDiagnosticSummary())

            "get_carlife_diagnostics" ->
                JSONObject()
                    .put("ok", true)
                    .put("detail", CarLifeDiagnostics.reportSummary())

            "export_carwith_system_logs" -> {
                val result = CarWithSystemLogExporter.export(ctx)
                // Only the local file status leaves the phone; system log content is shared by the user.
                JSONObject().put("ok", result.ok).put("detail", result.detail)
            }

            "start_connection" -> {
                // 与手机上点「启动连接」等价：前置（Shizuku/蓝牙）不满足时日志会说明
                SessionController.ensure(ctx)
                SessionController.startConnection(ctx)
                BridgeOverlay.show(ctx, "开发者发起连接——正在进入主界面，进度见英雄卡")
                openMainUi(ctx)
                JSONObject().put("ok", true).put("detail", "已发起连接（已跳转主界面）")
            }

            "stop_connection" -> {
                SessionController.disconnect(ctx)
                BridgeOverlay.show(ctx, "开发者已断开车机连接")
                JSONObject().put("ok", true).put("detail", "已断开")
            }

            "bench_open" -> benchResult(PhoneTraceRecorder.open(requireString(args, "runId")))
            "bench_poll" -> pollBench(args)
            "bench_close" -> benchResult(PhoneTraceRecorder.close(requireString(args, "runId")))

            else -> fail("未知命令：$name")
        }
    }

    /**
     * `bench_*` 只返回手机侧已经过白名单校验的观测：游标、最早可读 seq、dropped 与手机单调钟采样。
     * 数据放在 `data` 结构字段（协议 v2），`detail` 另附一行等价摘要兼容只读文本的旧客户端。
     */
    private fun benchResult(result: PhoneTraceRecorder.Result): JSONObject {
        val data = result.data
        val summary =
            if (data != null) {
                "schema=${data.optString("schema")} runId=${data.optString("runId")} " +
                    "cursor=${data.optLong("cursor")} earliestReadableSeq=${data.optLong("earliestReadableSeq")} " +
                    "latestSeq=${data.optLong("latestSeq")} dropped=${data.optLong("dropped")} monoMs=${data.optLong("monoMs")}"
            } else {
                result.detail
            }
        return JSONObject()
            .put("ok", result.ok)
            .put("detail", summary)
            .apply {
                result.code?.let { put("code", it) }
                data?.let { put("data", it) }
            }
    }

    private fun pollBench(args: JSONObject): JSONObject {
        val cursor = optionalLongArg(args, "cursor")
        if (cursor != null && cursor == INVALID_LONG) return benchFail("INVALID_ARGUMENT", "cursor 必须为非负整数")
        val limit = optionalLongArg(args, "limit")
        if (limit != null && limit == INVALID_LONG) return benchFail("INVALID_ARGUMENT", "limit 必须为整数")
        val process =
            if (args.has("process") && !args.isNull("process")) {
                (args.opt("process") as? String)?.trim().orEmpty()
            } else {
                null
            }
        return benchResult(
            PhoneTraceRecorder.poll(
                runId = requireString(args, "runId"),
                cursor = cursor,
                limit = limit?.let { if (it > Int.MAX_VALUE) Int.MAX_VALUE else it.toInt() },
                process = process,
            ),
        )
    }

    private fun benchFail(
        code: String,
        detail: String,
    ): JSONObject = JSONObject().put("ok", false).put("code", code).put("detail", detail)

    private fun optionalLongArg(
        args: JSONObject,
        key: String,
    ): Long? {
        if (!args.has(key) || args.isNull(key)) return null
        val raw = args.opt(key)
        val number = raw as? Number ?: return INVALID_LONG
        val asLong = number.toLong()
        if (number.toDouble() != asLong.toDouble()) return INVALID_LONG
        return asLong
    }

    private fun requireString(
        args: JSONObject,
        key: String,
    ): String {
        if (!args.has(key) || args.isNull(key)) return ""
        return (args.opt(key) as? String)?.trim().orEmpty()
    }

    /** 协议 v2 的结构化命令结果（`ok/detail` 之外可选带 `code/data`）；旧客户端仍只读 `ok/detail`。 */
    internal fun cmdResult(
        id: String,
        result: JSONObject,
    ): JSONObject =
        JSONObject()
            .put("t", "cmd.result")
            .put("id", id)
            .put("ok", result.optBoolean("ok"))
            .put("detail", result.optString("detail"))
            .apply {
                result.optString("code").takeIf { it.isNotEmpty() }?.let { put("code", it) }
                result.optJSONObject("data")?.let { put("data", it) }
            }

    /** 把主界面带到前台（用户可能在调试设置页，看不到连接进度）。
     *  后台启动 Activity 的限制对本应用豁免：悬浮窗权限（SYSTEM_ALERT_WINDOW）
     *  持有者不受后台启动限制，而调试包必然申请该权限。 */
    private fun openMainUi(ctx: Context) {
        val intent =
            Intent()
                .setClassName(ctx.packageName, "com.mcarplay.app.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { ctx.startActivity(intent) }
    }

    private fun fail(detail: String): JSONObject = JSONObject().put("ok", false).put("detail", detail)
}
