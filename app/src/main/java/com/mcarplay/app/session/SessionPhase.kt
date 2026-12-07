package com.mcarplay.app.session

/** Read-only projection of the cross-round phases already represented by SessionController fields. */
internal enum class SessionPhase {
    IDLE,
    LISTENING,
    AWAITING_ENDPOINT,
    ESTABLISHING,
    STREAMING,
    STOPPING,
}
