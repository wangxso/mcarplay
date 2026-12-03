package com.mcarplay.app.session

import android.content.Context
import android.net.Network
import com.mcarplay.app.airplay.ExplicitStartScreenClaim
import com.mcarplay.app.iap2.Iap2SenderSession

/** 一次获准端点交接的不可变输入；不复制作用域或 client 身份判断。 */
internal data class AttemptInput(
    val context: Context,
    val endpoint: Iap2SenderSession.CarPlayEndpoint,
    val source: String,
    val peerAddress: String?,
    val verifiedCurrentNetwork: Network?,
    val requireCurrentBinding: Boolean,
    val claimLease: ExplicitStartScreenClaim.Lease?,
)

/**
 * 一轮「端点 → 绑网 → 配对 → SETUP → 推流」的编排上下文。
 *
 * [realScope] 仍是唯一的轮次生命周期与取消真相源；本对象只组合输入和它，不拥有资源、
 * 不增加 activeAttempt 槽，也不在结束时关闭任何东西。
 */
internal class Attempt(
    val input: AttemptInput,
    val realScope: RealAttemptScope,
) {
    val scope: AttemptScope
        get() = realScope

    val diagnosticAttempt: String
        get() = realScope.id
}
