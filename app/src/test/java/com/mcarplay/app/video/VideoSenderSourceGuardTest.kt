package com.mcarplay.app.video

import com.mcarplay.app.architecture.SourceTree
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PR #78 复审 P1：CarWith 视频读取线程不得因网络写入被阻塞。
 *
 * 回归背景：`setVideoDimensions()` 由 CarWith 视频读取线程调用。若它去取 `lifecycleLock`，
 * 就会排到「转码发布者持有 lifecycleLock 等 `writeLock`」这条链后面；而 `writeLock` 可能正被
 * 阻塞的车机 socket 写占用（源码注释：满窗口时链路不发 RST，写会阻塞）。结果就是视频读取
 * 停摆——比画布尺寸错误严重得多。
 *
 * 这类约束无法用并发测试证明（阻塞点是真实 socket），所以在源码层钉住：
 * 该函数必须只依赖画布短锁，不得出现任何 `synchronized(...)`。
 */
class VideoSenderSourceGuardTest {
    private val sender = "video/VideoSender.kt"

    private fun bodyOf(
        code: String,
        signature: String,
    ): String {
        val start = code.indexOf(signature)
        assertTrue("源码中找不到 $signature", start >= 0)
        var index = code.indexOf('{', start + signature.length)
        assertTrue("$signature 没有函数体", index >= 0)
        var depth = 0
        while (index < code.length) {
            when (code[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return code.substring(start, index + 1)
                }
            }
            index++
        }
        throw AssertionError("$signature 的函数体没有闭合")
    }

    @Test
    fun setVideoDimensionsNeverTakesALockThatCanWaitOnSocketWrites() {
        val code = SourceTree.scan(sender).code
        val body = bodyOf(code, "fun setVideoDimensions(")
        assertFalse(
            "setVideoDimensions() 不得取 synchronized 锁（会被阻塞的 socket 写拖住）：\n$body",
            body.contains("synchronized"),
        )
        // 必须仍然通过画布状态做原子更新，而不是直接写字段。
        assertTrue("应调用 canvas.applySourceSize(...)", body.contains("applySourceSize"))
    }

    /**
     * 反向保护：转码发布路径**必须**在发布画布时仍持有 lifecycleLock，
     * 否则与 stop() 的互斥会失效（stop 之后才初始化完的编码器由初始化方释放）。
     */
    @Test
    fun transcodePublicationStillHoldsTheLifecycleLock() {
        val code = SourceTree.scan(sender).code
        assertTrue("转码发布必须仍持有 lifecycleLock", code.contains("synchronized(lifecycleLock)"))
        assertTrue("转码发布必须在锁内发布画布", code.contains("publishEncodedCanvas"))
    }

    @Test
    fun firstFrameTranscodeFailureReturnsTheFrameToPassthrough() {
        val code = SourceTree.scan(sender).code
        val start = bodyOf(code, "private fun startTranscoding(")
        assertTrue("startTranscoding 必须返回是否发布成功", start.contains("): Boolean"))
        assertTrue("首帧只能在转码发布后提交", start.contains("val started = pipeline ?: return false"))
        assertTrue(
            "暂停时首帧必须标记断流而不是静默丢弃",
            start.contains("if (initialDiscontinuity || paused) started.notifyDiscontinuity()"),
        )
        val drain = bodyOf(code, "private fun drainExternalVideo()")
        val failedStartFallsThrough = drain.indexOf("if (started)") in 0 until drain.indexOf("var nalUnits")
        assertTrue("首帧转码失败后必须带着原 entry 继续透传", failedStartFallsThrough)
    }

    @Test
    fun pausedTranscodeFeedStillNotifiesDiscontinuity() {
        val drain = bodyOf(SourceTree.scan(sender).code, "private fun drainExternalVideo()")
        assertTrue(
            "转码路径暂停喂帧时必须通知断流，恢复后等新 IDR",
            drain.contains("if (screenFeedPaused()) {") && drain.contains("pipeline.notifyDiscontinuity()"),
        )
    }

    @Test
    fun encoderReportsSuccessfulFramesWithoutRequiringAnExternalSource() {
        val body = bodyOf(SourceTree.scan(sender).code, "private fun drainEncoder()")
        val write = body.indexOf("sendVideoFrame(")
        val notify = body.indexOf("if (sent > 0) runCatching { onVideoFrameSent?.invoke(sent) }")
        val externalOnlyStats = body.indexOf("if (sent > 0 && externalVideoSource != null)")
        assertTrue("编码帧成功写出后才回调，且不受外部源统计分支限制", write >= 0 && notify > write && externalOnlyStats > notify)
    }

    @Test
    fun leasedStartPublicationAndReadyLogAreGuardedWithoutReverseLocks() {
        val scan = SourceTree.scan(sender)
        val code = scan.code
        val raw = SourceTree.mainKotlinFiles.getValue(sender).readText()

        fun compact(text: String): String = text.replace(Regex("\\s+"), " ")

        fun withoutComments(text: String): String {
            val noLineComments =
                text.lineSequence().joinToString("\n") { line ->
                    val commentAt = line.indexOf("//")
                    if (commentAt >= 0) line.substring(0, commentAt) else line
                }
            return noLineComments.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        }

        fun assertInOrder(
            label: String,
            text: String,
            needles: List<String>,
        ) {
            var cursor = -1
            for (needle in needles) {
                val next = text.indexOf(needle, cursor + 1)
                assertTrue("$label: missing or out of order: $needle", next > cursor)
                cursor = next
            }
        }

        val start = compact(withoutComments(bodyOf(code, "fun start(")))
        assertFalse("start must not publish directly under lifecycleLock", start.contains("synchronized(lifecycleLock)"))
        assertTrue("external and encoded publication must use one lease transaction", start.split("publishStartState {").size - 1 == 2)
        assertTrue("canceled encoded start must release its resources", start.contains("resources.release()"))
        assertTrue("canceled leased start must stop and close its own socket", start.contains("if (lease != null) stop()"))
        assertTrue(
            "leased encoder startup log must be deferred until after publication",
            start.contains("logEncoderStartupAfterPublish(lease, size.width, size.height, targetFps)"),
        )
        assertTrue(
            "null lease keeps the original createEncoder startup log",
            start.contains("createStartEncoder(size.width, size.height, targetFps, logStartup = lease == null)"),
        )
        assertTrue(
            "lease cancellation must suppress startup failure pseudo-log",
            start.contains("if (lease == null || !leasedStartCancelled(lease)) { log("),
        )
        assertTrue(
            "failed start must call stop outside any lease/lifecycle lock",
            start.contains("if (!logExternalStartup(lease)) { if (lease != null) stop() return false }"),
        )
        assertTrue(
            "post-publication external steps must be guarded in order",
            start.contains("afterStartPublishForTest?.invoke()"),
        )

        val externalStart = start.substringAfter("if (externalVideoSource != null) {").substringBefore("val size = canvasSize()")
        assertInOrder(
            "external post-publish cancellation guards",
            externalStart,
            listOf(
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "afterStartPublishForTest?.invoke()",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "startHealthMonitor()",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "overflowKeyFrameRecovery.start()",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "drainExternalVideo()",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "reportScreenSuspended(false, force = true)",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "logExternalStartup(lease)",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "return true",
            ),
        )

        val encodedStart = start.substringAfter("val size = canvasSize()")
        assertInOrder(
            "encoded post-publish cancellation guards",
            encodedStart,
            listOf(
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "afterStartPublishForTest?.invoke()",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "logEncoderStartupAfterPublish(lease, size.width, size.height, targetFps)",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "val surface = resources.surface",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "startHealthMonitor()",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "onSurfaceReady(surface)",
                "if (abortLeasedStartIfCancelled(lease)) return false",
                "drainEncoder()",
                "if (abortLeasedStartIfCancelled(lease)) return false true",
            ),
        )
        assertTrue(
            "every post-publication step boundary needs an explicit cancellation recheck",
            start.split("abortLeasedStartIfCancelled(lease)").size - 1 >= 14,
        )

        val publish = compact(bodyOf(code, "private fun publishStartState("))
        assertTrue("publish must hold synchronized(lifecycleLock)", publish.contains("synchronized(lifecycleLock)"))
        assertTrue(
            "lease publication must take lease.ifOpen before lifecycleLock",
            publish.contains("if (lease == null) commit() else lease.ifOpen { commit() } ?: false"),
        )
        assertFalse("publication transaction must not call stop while holding lease lock", publish.contains("stop()"))
        assertTrue(
            "lock order and test constraint must stay documented",
            raw.contains("禁止在持有 `lifecycleLock` 时") &&
                raw.contains("测试/回调不得伪造持锁调用租约"),
        )
        assertTrue("external drain thread name must remain in source", scan.strings.contains("video-external-drain"))
        assertTrue("encoder drain thread name must remain in source", scan.strings.contains("video-drain"))

        val cancelled = compact(withoutComments(bodyOf(code, "private fun leasedStartCancelled(")))
        assertFalse("post-publish check must not take a lock", cancelled.contains("synchronized"))
        assertTrue("post-publish check must include lease, socket and stop flags", cancelled.contains("lease.isClosed()"))
        assertTrue("post-publish check must verify final socket state", cancelled.contains("client == null || client.isClosed"))
        val clientStateAt = cancelled.indexOf("client == null || client.isClosed")
        val leaseStateAt = cancelled.indexOf("lease.isClosed()")
        assertTrue(
            "post-publish check must read final socket state before lease state: $cancelled",
            clientStateAt >= 0 && leaseStateAt > clientStateAt,
        )
        assertFalse(
            "post-publish check must stay lock-free (SocketLease.close publishes closed before closing sockets)",
            cancelled.contains("ifOpen") || cancelled.contains("synchronized"),
        )

        val abort =
            compact(withoutComments(bodyOf(code, "private fun abortLeasedStartIfCancelled(")))
        assertFalse("abort must not hold a lock while stopping", abort.contains("synchronized"))
        assertFalse(
            "abort must not call lease methods while stopping",
            abort.contains("lease.isClosed()") || abort.contains("lease.close()"),
        )
        assertTrue("abort must stop outside locks", abort.contains("stop()"))

        val extLog = compact(withoutComments(bodyOf(code, "private fun logExternalStartup(")))
        assertTrue("null lease keeps immediate external startup log", extLog.contains("if (lease == null) { log(message) return true }"))
        assertTrue("leased external startup log must run inside lease.ifOpen", extLog.contains("lease.ifOpen {"))
        assertTrue(
            "leased external startup log must recheck cancellation after the log callback",
            extLog.contains("return logged && !leasedStartCancelled(lease)"),
        )
        assertFalse("external startup log must not stop under lease lock", extLog.contains("stop()"))

        val encoderLog =
            compact(withoutComments(bodyOf(code, "private fun logEncoderStartupAfterPublish(")))
        assertTrue("leased encoder startup log must run inside lease.ifOpen", encoderLog.contains("lease.ifOpen {"))
        assertTrue(
            "leased encoder startup log keeps the original log line",
            encoderLog.contains("logEncoderStartup(encodeWidth, encodeHeight, fps)"),
        )
        assertTrue(
            "leased encoder startup log must recheck cancellation after the log callback",
            encoderLog.contains("return logged && !leasedStartCancelled(lease)"),
        )
        assertFalse("encoder startup log must not stop under lease lock", encoderLog.contains("stop()"))
        assertFalse("encoder startup log must not call onSurfaceReady", encoderLog.contains("onSurfaceReady"))

        val ready = compact(bodyOf(code, "private fun logDataPortReady("))
        val messageAt = ready.indexOf("val message =")
        val leaseAt = ready.indexOf("lease.ifOpen")
        assertTrue("ready log message must be built before taking the lease guard", messageAt >= 0 && leaseAt > messageAt)
        assertTrue("null lease ready log path must stay direct", ready.contains("if (lease == null) { log(message) return true }"))
        assertTrue(
            "leased ready log must only emit inside lease.ifOpen",
            ready.contains(
                "lease.ifOpen { if (stopped.get() || quiescing.get()) { false } else { log(message) true } } == true",
            ),
        )

        val create = compact(bodyOf(code, "private fun createEncoder("))
        assertTrue(
            "createEncoder must keep immediate log only when requested",
            create.contains("if (logStartup) logEncoderStartup(encodeWidth, encodeHeight, fps, bitrate)"),
        )
        assertFalse(
            "VideoSender must never close the shared SocketLease",
            code.contains("lease.close()") || code.contains("lease?.close()"),
        )
    }
}
