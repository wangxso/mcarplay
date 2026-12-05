package com.mcarplay.app.ui.car

import com.mcarplay.app.media.PlayerResumeStatus

/** A single dashboard Play request. Its callbacks and retries are serialized on the UI thread. */
internal class DashboardPlayerResume(
    private val tryPlay: (String, () -> Boolean, (PlayerResumeStatus) -> Unit) -> Unit,
    private val launch: (String, () -> Boolean, (Boolean) -> Unit) -> Unit,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val onFinished: (Result) -> Unit,
) {
    enum class Result { PLAY_SENT, LAUNCH_FAILED, TIMED_OUT, NO_ACCESS }

    private class Request(
        val packageName: String,
    ) {
        @Volatile
        var active = true
        var launchAttempted = false
        var retries = 0
    }

    private var pending: Request? = null

    fun play(packageName: String) {
        if (pending?.packageName == packageName) return
        cancel()
        val request = Request(packageName)
        pending = request
        probe(request)
    }

    fun cancel() {
        pending?.active = false
        pending = null
    }

    private fun probe(request: Request) {
        if (!request.active) return
        tryPlay(request.packageName, { request.active }) { status ->
            if (!request.active) return@tryPlay
            when (status) {
                PlayerResumeStatus.PLAY_SENT -> finish(request, Result.PLAY_SENT)
                PlayerResumeStatus.NO_ACCESS -> finish(request, Result.NO_ACCESS)
                PlayerResumeStatus.NO_SESSION -> {
                    if (request.launchAttempted) {
                        retry(request)
                    } else {
                        request.launchAttempted = true
                        launch(request.packageName, { request.active }) { ok ->
                            if (!request.active) return@launch
                            if (ok) retry(request) else finish(request, Result.LAUNCH_FAILED)
                        }
                    }
                }

                PlayerResumeStatus.NOT_READY -> retry(request)
            }
        }
    }

    private fun retry(request: Request) {
        if (request.retries >= MAX_RETRIES) {
            finish(request, Result.TIMED_OUT)
            return
        }
        request.retries++
        schedule(RETRY_DELAY_MS) { probe(request) }
    }

    private fun finish(
        request: Request,
        result: Result,
    ) {
        if (pending !== request) return
        cancel()
        onFinished(result)
    }

    private companion object {
        const val MAX_RETRIES = 12
        const val RETRY_DELAY_MS = 500L
    }
}
