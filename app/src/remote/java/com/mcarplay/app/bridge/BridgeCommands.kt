package com.mcarplay.app.bridge

import android.content.Context
import android.content.Intent
import com.mcarplay.app.SessionController
import com.mcarplay.app.carlife.CarLifeDiagnostics
import org.json.JSONObject

/**
 * 调试命令白名单（**绝不放开任意 shell/反射**——远程通道被劫持时的爆炸半径
 * 限定在这几个动作）。全部走既有公开 API，遵守「UI 线程禁 shell」约定。
 *
 * 远程发起/断开连接时必须「悬浮窗提示 + 自动跳主界面」：用户此刻多半停在
 * 调试设置页（地址输入页），不跳走就看不到连接进度（2026-10-21 用户实测反馈）。
 */
object BridgeCommands {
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

            else -> fail("未知命令：$name")
        }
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
