package com.mcarplay.app.update

import android.content.SharedPreferences
import java.util.concurrent.Executor

/** Pure policy and session state for automatic update prompts. */
object UpdateNotificationPolicy {
    const val CHECK_INTERVAL_MILLIS = 24 * 60 * 60 * 1_000L
    const val FAILURE_RETRY_INTERVAL_MILLIS = 60 * 60 * 1_000L

    fun shouldCheck(
        enabled: Boolean,
        foreground: Boolean,
        connectionBusy: Boolean,
        checkInProgress: Boolean,
        lastAttemptAtMillis: Long,
        lastSuccessAtMillis: Long,
        nowMillis: Long,
    ): Boolean =
        if (!enabled || !foreground || connectionBusy || checkInProgress) {
            false
        } else if (lastAttemptAtMillis == 0L) {
            true
        } else if (lastAttemptAtMillis > lastSuccessAtMillis) {
            nowMillis - lastAttemptAtMillis >= FAILURE_RETRY_INTERVAL_MILLIS
        } else {
            lastSuccessAtMillis == 0L || nowMillis - lastSuccessAtMillis >= CHECK_INTERVAL_MILLIS
        }

    fun isNewer(
        release: UpdateRelease,
        installedBase: ReleaseVersion,
        installedTag: String,
    ): Boolean = compareRelease(release.version, installedBase, installedTag) == UpdateRelation.NEWER
}

/** Keeps one automatic candidate pending until the main screen is idle and the user responds. */
class UpdateNotificationSession {
    private var pendingRelease: UpdateRelease? = null
    private var activeRelease: UpdateRelease? = null
    private var dismissedTag: String? = null

    fun setCandidate(release: UpdateRelease?) {
        pendingRelease = release?.takeUnless { it.version.tag == dismissedTag }
    }

    fun takeForDisplay(
        enabled: Boolean,
        foreground: Boolean,
        connectionBusy: Boolean,
        anotherDialogShowing: Boolean,
    ): UpdateRelease? {
        if (!enabled) {
            clear()
            return null
        }
        if (!foreground || connectionBusy || anotherDialogShowing || activeRelease != null) return null
        val candidate = pendingRelease ?: return null
        pendingRelease = null
        if (candidate.version.tag == dismissedTag) return null
        activeRelease = candidate
        return candidate
    }

    /** A dialog closed by Later, Back, or outside tap is snoozed for this version this session. */
    fun dismissActive() {
        activeRelease?.let { dismissedTag = it.version.tag }
        activeRelease = null
    }

    /** Defer a visible prompt if CarWith/CarPlay becomes active before the user chooses. */
    fun deferActive() {
        activeRelease?.let { pendingRelease = it }
        activeRelease = null
    }

    fun clear() {
        pendingRelease = null
        activeRelease = null
    }

    internal fun resetForTests() {
        clear()
        dismissedTag = null
    }
}

/** Process-scoped throttle and prompt state survives MainActivity recreation. */
object UpdateNotificationProcessState {
    val session = UpdateNotificationSession()

    var lastAttemptAtMillis: Long = 0L
        private set

    var lastSuccessAtMillis: Long = 0L
        private set

    fun recordAttempt(nowMillis: Long) {
        lastAttemptAtMillis = nowMillis.coerceAtLeast(1L)
    }

    fun recordSuccess(nowMillis: Long) {
        val completedAt = nowMillis.coerceAtLeast(1L)
        lastAttemptAtMillis = completedAt
        lastSuccessAtMillis = completedAt
    }

    fun requestCheckNow() {
        lastAttemptAtMillis = 0L
    }

    internal fun resetForTests() {
        session.resetForTests()
        lastAttemptAtMillis = 0L
        lastSuccessAtMillis = 0L
    }
}

/** Runs the existing release query off the caller thread and returns only newer releases. */
class UpdateNotificationChecker(
    private val preferences: SharedPreferences,
    private val selector: ReleaseSourceSelector,
    private val backgroundExecutor: Executor,
    private val callbackExecutor: Executor,
) {
    fun check(
        job: UpdateJob,
        installedBase: ReleaseVersion,
        installedTag: String,
        onComplete: (Result<UpdateRelease?>) -> Unit,
    ) {
        backgroundExecutor.execute {
            val result =
                runCatching {
                    job.check()
                    UpdatePreferences
                        .fetchForPrompt(preferences, job, selector)
                        ?.takeIf { UpdateNotificationPolicy.isNewer(it, installedBase, installedTag) }
                        .also { job.check() }
                }
            callbackExecutor.execute { onComplete(result) }
        }
    }
}
