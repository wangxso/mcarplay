package com.mcarplay.app

/**
 * 全局未捕获异常处理器：先记录诊断日志并触发有界优雅断开，
 * 再在 `finally` 中无条件链式回调原默认处理器，绝不吞掉崩溃。
 */
internal class GracefulCrashHandler(
    private val previousHandler: Thread.UncaughtExceptionHandler?,
    private val onUncaught: (Thread, Throwable) -> Unit,
    private val teardown: () -> Unit,
) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(
        thread: Thread,
        throwable: Throwable,
    ) {
        try {
            runCatching { onUncaught(thread, throwable) }
            runCatching { teardown() }
        } finally {
            previousHandler?.uncaughtException(thread, throwable)
        }
    }
}
