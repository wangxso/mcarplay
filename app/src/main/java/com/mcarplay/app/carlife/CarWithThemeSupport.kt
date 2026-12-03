package com.mcarplay.app.carlife

import android.content.Context

/**
 * CarWith 是否包含 CarLife `carlife_change_theme` 广播接收端。
 *
 * 静态核对 2.0.0/3.3.2/3.4.0/3.4.1 APK 均无该常量，3.5.0 起存在；版本未知时不阻断尝试，
 * 只在失败后由实际发送结果和画面验证决定，绝不预先把命令当成已生效。
 */
internal object CarWithThemeSupport {
    const val FIRST_SUPPORTED_VERSION_CODE = 103_005_000L

    data class Installed(
        val versionCode: Long?,
        val versionName: String?,
    )

    fun inspect(context: Context): Installed =
        runCatching {
            val packageInfo = context.packageManager.getPackageInfo(CarLifeLauncher.CARWITH_PACKAGE, 0)
            Installed(versionCode = packageInfo.longVersionCode, versionName = packageInfo.versionName)
        }.getOrElse {
            Installed(versionCode = null, versionName = null)
        }

    fun supports(versionCode: Long?): Boolean? = versionCode?.let { it >= FIRST_SUPPORTED_VERSION_CODE }
}
