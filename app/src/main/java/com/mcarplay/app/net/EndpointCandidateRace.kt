package com.mcarplay.app.net

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 单个候选的探测结果；只有 [Verified] 才可能被选为胜者。 */
internal sealed interface EndpointCandidateOutcome {
    val candidate: EndpointCandidate

    data class Verified(
        override val candidate: EndpointCandidate,
        val observedIdentity: String?,
        val address: java.net.InetAddress,
    ) : EndpointCandidateOutcome

    data class Rejected(
        override val candidate: EndpointCandidate,
        val observedIdentity: String?,
        val reason: String,
    ) : EndpointCandidateOutcome

    data class Failed(
        override val candidate: EndpointCandidate,
        val reason: String,
    ) : EndpointCandidateOutcome
}

/** 候选工作组持有的资源句柄；settle 前由运行时统一回收未采用者。 */
internal interface EndpointCandidateRaceHandle {
    fun cancelAndRelease()

    /** 只有胜者的句柄允许交出已关闭 probe socket 后留下的地址。 */
    fun takeVerifiedEndpoint(): EndpointCandidateVerifiedEndpoint?
}

internal data class EndpointCandidateVerifiedEndpoint(
    val candidate: EndpointCandidate,
    val address: java.net.InetAddress,
)

/** 候选 `/info` 探测报告入口；竞速结束后迟到的报告会被丢弃。 */
internal fun interface EndpointCandidateReport {
    fun report(outcome: EndpointCandidateOutcome)
}

internal fun interface EndpointCandidateStarter {
    fun start(
        candidate: EndpointCandidate,
        report: EndpointCandidateReport,
    ): EndpointCandidateRaceHandle
}

internal sealed interface EndpointCandidateRaceResult {
    val attempts: List<EndpointCandidateOutcome>

    /** 只有可核对的 Wi-Fi 身份明确失败的 host 才允许从回退中排除。 */
    fun confirmedWrongHosts(): Set<String> =
        attempts
            .filterIsInstance<EndpointCandidateOutcome.Rejected>()
            .filter { it.candidate.identitySource == EndpointCandidateIdentitySource.WIFI }
            .map { it.candidate.host }
            .toSet()

    data class Won(
        val candidate: EndpointCandidate,
        val endpoint: EndpointCandidateVerifiedEndpoint?,
        val elapsedMillis: Long,
        override val attempts: List<EndpointCandidateOutcome>,
    ) : EndpointCandidateRaceResult

    data class NoWinner(
        val reason: String,
        override val attempts: List<EndpointCandidateOutcome>,
    ) : EndpointCandidateRaceResult

    data class Cancelled(
        val reason: String,
        override val attempts: List<EndpointCandidateOutcome>,
    ) : EndpointCandidateRaceResult
}

internal sealed interface EndpointCandidateRaceAction {
    data class Launch(
        val candidates: List<EndpointCandidate>,
    ) : EndpointCandidateRaceAction

    data class Settle(
        val result: EndpointCandidateRaceResult,
        val release: List<EndpointCandidate>,
    ) : EndpointCandidateRaceAction

    data object Wait : EndpointCandidateRaceAction

    data object Ignore : EndpointCandidateRaceAction
}

/**
 * 纯状态机：不创建线程、不碰 socket，按事件推进「启动哪些候选 / 谁胜出 / 回收谁」。
 *
 * 首轮最多并行 [maxConcurrent] 个候选；任一候选返回 [EndpointCandidateOutcome.Verified]
 * 且当时绑定仍有效时立即结算。其余候选、失败、取消和到期都由 [EndpointCandidateRaceAction.Settle]
 * 的 release 列表交给运行时统一关闭。
 */
internal class EndpointCandidateRaceState(
    candidates: List<EndpointCandidate>,
    private val maxConcurrent: Int,
) {
    private val pending = ArrayDeque(candidates)
    private val running = LinkedHashSet<EndpointCandidate>()
    private val verified = LinkedHashSet<EndpointCandidate>()
    private val terminal = LinkedHashSet<EndpointCandidate>()
    private val attempts = ArrayList<EndpointCandidateOutcome>()
    private var settled: EndpointCandidateRaceResult? = null

    fun begin(): EndpointCandidateRaceAction {
        val launch = launchPending()
        return if (launch.isNotEmpty()) {
            EndpointCandidateRaceAction.Launch(launch)
        } else {
            settle(
                EndpointCandidateRaceResult.NoWinner(
                    reason = "no-candidate",
                    attempts = attempts.toList(),
                ),
            )
        }
    }

    fun onOutcome(outcome: EndpointCandidateOutcome): EndpointCandidateRaceAction {
        if (settled != null) return EndpointCandidateRaceAction.Ignore
        val candidate = outcome.candidate
        if (candidate !in running) return EndpointCandidateRaceAction.Ignore
        running -= candidate
        attempts += outcome
        when (outcome) {
            is EndpointCandidateOutcome.Verified -> {
                verified += candidate
                return settle(
                    EndpointCandidateRaceResult.Won(
                        candidate = candidate,
                        endpoint = null,
                        elapsedMillis = 0L,
                        attempts = attempts.toList(),
                    ),
                    release = running + verified - candidate,
                )
            }

            is EndpointCandidateOutcome.Rejected,
            is EndpointCandidateOutcome.Failed,
            -> {
                terminal += candidate
            }
        }
        val launch = launchPending()
        if (launch.isNotEmpty()) return EndpointCandidateRaceAction.Launch(launch)
        if (pending.isEmpty() && running.isEmpty()) {
            return settle(
                EndpointCandidateRaceResult.NoWinner(
                    reason = "all-candidates-failed",
                    attempts = attempts.toList(),
                ),
            )
        }
        return EndpointCandidateRaceAction.Wait
    }

    fun onDeadline(): EndpointCandidateRaceAction =
        settle(
            EndpointCandidateRaceResult.NoWinner(
                reason = "deadline",
                attempts = attempts.toList(),
            ),
        )

    fun onCancelled(reason: String): EndpointCandidateRaceAction =
        settle(
            EndpointCandidateRaceResult.Cancelled(
                reason = reason,
                attempts = attempts.toList(),
            ),
        )

    fun onBindingLost(): EndpointCandidateRaceAction =
        settle(
            EndpointCandidateRaceResult.NoWinner(
                reason = "binding-lost",
                attempts = attempts.toList(),
            ),
        )

    fun withWinnerEndpoint(
        endpoint: EndpointCandidateVerifiedEndpoint?,
        rejections: List<EndpointCandidateOutcome.Rejected> = emptyList(),
    ): EndpointCandidateRaceResult {
        val result = settled ?: error("候选竞速尚未结算")
        val outcomes = result.attempts + rejections
        return when (result) {
            is EndpointCandidateRaceResult.Won -> result.copy(endpoint = endpoint, attempts = outcomes)
            is EndpointCandidateRaceResult.NoWinner -> result.copy(attempts = outcomes)
            is EndpointCandidateRaceResult.Cancelled -> result.copy(attempts = outcomes)
        }
    }

    private fun settle(
        result: EndpointCandidateRaceResult,
        release: Collection<EndpointCandidate> = running + verified,
    ): EndpointCandidateRaceAction {
        if (settled != null) return EndpointCandidateRaceAction.Ignore
        settled = result
        return EndpointCandidateRaceAction.Settle(
            result = result,
            release = release.toList(),
        )
    }

    private fun launchPending(): List<EndpointCandidate> {
        val launch = ArrayList<EndpointCandidate>()
        while (running.size + verified.size < maxConcurrent && pending.isNotEmpty()) {
            val candidate = pending.removeFirst()
            if (candidate in terminal) continue
            running += candidate
            launch += candidate
        }
        return launch
    }
}

/**
 * 有界候选竞速运行时：按状态机启动候选工作，把结果排成胜者或明确失败，
 * 并在取消、到期、绑定丢失和结算时关闭所有未采用的 socket。
 *
 * 生产路径使用守护线程并行探测；单测可注入同步 [starter] 与可控时钟。
 */
internal class EndpointCandidateRace(
    private val clock: () -> Long,
    private val log: (String) -> Unit,
    private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
) {
    fun run(
        candidates: List<EndpointCandidate>,
        budgetMillis: Long,
        isCancelled: () -> Boolean,
        isBindingValid: () -> Boolean,
        starter: EndpointCandidateStarter,
    ): EndpointCandidateRaceResult {
        val startedAt = clock()
        val deadline = startedAt + budgetMillis.coerceAtLeast(1L)
        val state = EndpointCandidateRaceState(candidates, maxConcurrent)
        val inbox = LinkedBlockingQueue<EndpointCandidateOutcome>()
        val handles = LinkedHashMap<EndpointCandidate, EndpointCandidateRaceHandle>()
        val launchQueue = ArrayDeque<EndpointCandidate>()
        val reported = HashSet<EndpointCandidate>()
        var accepting = true
        var action = state.begin()
        while (true) {
            when (val next = action) {
                is EndpointCandidateRaceAction.Launch -> {
                    launchQueue.addAll(next.candidates)
                    action = EndpointCandidateRaceAction.Wait
                }

                is EndpointCandidateRaceAction.Settle -> {
                    val rejections =
                        synchronized(inbox) {
                            accepting = false
                            inbox
                                .filterIsInstance<EndpointCandidateOutcome.Rejected>()
                                .filter { it.candidate.identitySource == EndpointCandidateIdentitySource.WIFI }
                        }
                    val winner = (next.result as? EndpointCandidateRaceResult.Won)?.candidate
                    val endpoint = winner?.let { handles[it]?.takeVerifiedEndpoint() }
                    handles.values.forEach { handle -> handle.cancelAndRelease() }
                    val result = state.withWinnerEndpoint(endpoint, rejections)
                    logResult(result, clock() - startedAt)
                    return result
                }

                EndpointCandidateRaceAction.Wait -> {
                    var settledAction: EndpointCandidateRaceAction? = null
                    while (launchQueue.isNotEmpty()) {
                        val candidate = launchQueue.removeFirst()
                        val handle =
                            runCatching {
                                starter.start(candidate) { outcome ->
                                    synchronized(inbox) {
                                        if (accepting && outcome.candidate == candidate && reported.add(candidate)) inbox.offer(outcome)
                                    }
                                }
                            }.getOrNull()
                        if (handle != null) {
                            handles[candidate] = handle
                            continue
                        }
                        if (!synchronized(inbox) { reported.add(candidate) }) continue
                        when (val failedAction = state.onOutcome(EndpointCandidateOutcome.Failed(candidate, "worker-start-failed"))) {
                            is EndpointCandidateRaceAction.Launch -> launchQueue.addAll(failedAction.candidates)
                            is EndpointCandidateRaceAction.Settle -> {
                                settledAction = failedAction
                                break
                            }
                            EndpointCandidateRaceAction.Wait,
                            EndpointCandidateRaceAction.Ignore,
                            -> Unit
                        }
                    }
                    if (settledAction != null) {
                        action = settledAction
                        continue
                    }
                    if (isCancelled()) {
                        action = state.onCancelled("cancelled")
                        continue
                    }
                    val now = clock()
                    if (now >= deadline) {
                        action = state.onDeadline()
                        continue
                    }
                    val event =
                        try {
                            inbox.poll((deadline - now).coerceIn(1L, POLL_MILLIS), TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            action = state.onCancelled("interrupted")
                            continue
                        }
                    if (event == null) {
                        action = EndpointCandidateRaceAction.Wait
                        continue
                    }
                    action =
                        if (event is EndpointCandidateOutcome.Verified && !isBindingValid()) {
                            state.onBindingLost()
                        } else {
                            state.onOutcome(event)
                        }
                }

                EndpointCandidateRaceAction.Ignore -> action = EndpointCandidateRaceAction.Wait
            }
        }
    }

    private fun logResult(
        result: EndpointCandidateRaceResult,
        elapsedMillis: Long,
    ) {
        val summary =
            result.attempts.joinToString("；") { attempt ->
                when (attempt) {
                    is EndpointCandidateOutcome.Verified -> "${attempt.candidate.label}=身份通过"
                    is EndpointCandidateOutcome.Rejected -> "${attempt.candidate.label}=拒绝(${attempt.reason})"
                    is EndpointCandidateOutcome.Failed -> "${attempt.candidate.label}=失败(${attempt.reason})"
                }
            }
        when (result) {
            is EndpointCandidateRaceResult.Won -> log("AIRPLAY: 候选竞速胜出 ${result.candidate.label}（${elapsedMillis}ms）$summary")
            is EndpointCandidateRaceResult.NoWinner ->
                log("AIRPLAY: 候选竞速未选出通道（${result.reason}，${elapsedMillis}ms）$summary")
            is EndpointCandidateRaceResult.Cancelled ->
                log("AIRPLAY: 候选竞速已取消（${result.reason}，${elapsedMillis}ms）$summary")
        }
    }

    internal companion object {
        const val DEFAULT_MAX_CONCURRENT = 3
        private const val POLL_MILLIS = 50L
    }
}
