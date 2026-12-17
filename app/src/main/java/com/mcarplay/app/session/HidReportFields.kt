package com.mcarplay.app.session

internal fun hidReportFields(command: Map<*, *>): Map<*, *> {
    if (command["hidReport"] is ByteArray) return command
    return command["params"] as? Map<*, *> ?: command
}
