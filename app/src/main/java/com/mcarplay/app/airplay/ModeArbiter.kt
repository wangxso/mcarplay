package com.mcarplay.app.airplay

/**
 * CarPlay 资源仲裁（主屏 resourceID=1、主音频 resourceID=2）的手机侧状态。
 *
 * 协议角色：车机用 `changeModes` 请求资源、用 `requestUI` 表示用户点了 CarPlay 图标；手机是仲裁方，
 * 用 `modesChanged` 报告**当前**归属（entity：1=手机，2=车机）。
 *
 * CarPlay 资源仲裁与状态同步规则：
 * - Take：比较 `transferPriority >= holdingConstraintFor(requestor, isTake = true)`，仅高于等于时移交
 *   `permanent`、更新双约束并清空借用栈；低于时静默拒绝（`status=0`，状态不变）。
 * - Untake：不自动抢回；降级 `ACCESSORY` 的持有约束至 `Anytime(100)`，其中主屏若可拿回则由手机接管。
 * - Borrow / Unborrow：维护借用栈（头插），按 `transferPriority >= holdingConstraintFor(requestor, isTake = false)`
 *   决定 `active`；释放时按 `borrowID` 尾向匹配或回退最近借用，无生效借用时自动提升栈顶。
 * - AppStates：追踪 `speechMode`、`phoneCall`、`turnByTurn`，并在 `MAIN_AUDIO` 有效归属变更时自动清零旧状态。
 */
internal class ModeArbiter {
    /** 用户主动让屏的触发来源：只有 CarWith `0x10021` 才代表用户「返回车机」实验。 */
    enum class UserReturnSource {
        CAR_WITH,
        DASHBOARD,
    }

    enum class Entity(
        val code: Long,
    ) {
        CONTROLLER(1L),
        ACCESSORY(2L),
    }

    private data class BorrowRecord(
        val entity: Entity,
        val borrowId: String?,
        val unborrowConstraint: Int,
        var active: Boolean,
    )

    private class Resource(
        var permanent: Entity = Entity.CONTROLLER,
        var takeConstraint: Int = CONSTRAINT_ANYTIME,
        var borrowConstraint: Int = CONSTRAINT_ANYTIME,
    ) {
        val borrowers: MutableList<BorrowRecord> = mutableListOf()
        val activeBorrow: BorrowRecord? get() = borrowers.firstOrNull { it.active }
        val owner: Entity get() = activeBorrow?.entity ?: permanent
        val borrowed: Boolean get() = activeBorrow != null

        fun holdingConstraintFor(
            requestor: Entity,
            isTake: Boolean,
        ): Int {
            val borrower = activeBorrow
            if (borrower != null && borrower.entity != requestor) return borrower.unborrowConstraint
            if (requestor == permanent) return 0
            return if (isTake) takeConstraint else borrowConstraint
        }
    }

    private val resources =
        linkedMapOf(
            SCREEN to
                Resource(
                    permanent = Entity.CONTROLLER,
                    takeConstraint = CONSTRAINT_USER_INITIATED,
                    borrowConstraint = CONSTRAINT_ANYTIME,
                ),
            MAIN_AUDIO to
                Resource(
                    permanent = Entity.CONTROLLER,
                    takeConstraint = CONSTRAINT_ANYTIME,
                    borrowConstraint = CONSTRAINT_ANYTIME,
                ),
        )
    private var screenRelinquished = false
    private var userReturnedScreenYielded = false
    private var audioClaimPending = false
    private var initialScreenClaimed = false
    private var mainAudioBorrowReturned = false
    private var speechEntity: Long = 0L
    private var speechMode: Long = -1L
    private var phoneCallEntity: Long = 0L
    private var turnByTurnEntity: Long = 0L

    /** 屏幕当前是否归手机（诊断与是否值得补关键帧）。 */
    @get:Synchronized
    val phoneOwnsScreen: Boolean get() = resources.getValue(SCREEN).owner == Entity.CONTROLLER

    @get:Synchronized
    val screenNeedsRebuild: Boolean get() = screenRelinquished

    /**
     * 本次主屏让出是否由 CarWith `0x10021`（用户主动「返回车机」）产生。
     *
     * 只由 [onUserReturnedToCar] 以 [UserReturnSource.CAR_WITH] 置位；自绘桌面返回
     * （[UserReturnSource.DASHBOARD]）与车机 `changeModes` TAKE/BORROW 借屏都不置位，
     * [onScreenStreamRestored] 在手机重新持有主屏后清除。供默认关闭的实验开关区分来源。
     */
    @get:Synchronized
    val screenYieldedByUserReturn: Boolean get() = userReturnedScreenYielded

    /** 主音频资源当前是否归手机；车机占用/借用时音频 SETUP 拒绝不是格式不兼容。 */
    @get:Synchronized
    val phoneOwnsAudio: Boolean get() = resources.getValue(MAIN_AUDIO).owner == Entity.CONTROLLER

    /** 音频 claim 曾因约束被拒、仍在等车机归还：调用方不应把本次未启动记成音频故障。 */
    @get:Synchronized
    val audioClaimAwaitingReturn: Boolean get() = audioClaimPending

    /** `/info` 的 `modes`：车机开场的资源请求。返回一行说明。 */
    @Synchronized
    fun applyInitial(modes: Map<*, *>?): String = applyRequests(modes, initial = true)

    /** 车机 `changeModes` 的 params。返回一行说明。 */
    @Synchronized
    fun onChangeModes(params: Map<*, *>?): String = applyRequests(params, initial = false)

    @Synchronized
    fun applyChangeAndSnapshot(params: Map<*, *>): Map<String, Any?> {
        onChangeModes(params)
        return statePayload()
    }

    /** 校验 `changeModes` 资源请求中的 `transferType`；非法返回 `-16731L`，合法返回 `0L`。 */
    @Synchronized
    fun validateChangeModes(params: Map<*, *>): Long {
        val requests = params["resources"] as? List<*> ?: return 0L
        for (entry in requests) {
            val request = entry as? Map<*, *> ?: continue
            val id = (request["resourceID"] as? Number)?.toLong() ?: continue
            if (id != SCREEN && id != MAIN_AUDIO) continue
            val type = (request["transferType"] as? Number)?.toInt() ?: continue
            if (type !in TRANSFER_TAKE..TRANSFER_UNBORROW) return -16731L
        }
        return 0L
    }

    @Synchronized
    fun statePayload(resources: List<Map<String, Any?>> = resourcesPayload()): Map<String, Any?> =
        linkedMapOf(
            "appStates" to
                listOf(
                    linkedMapOf("appStateID" to 2L, "entity" to phoneCallEntity),
                    linkedMapOf("appStateID" to 3L, "entity" to turnByTurnEntity),
                    linkedMapOf(
                        "appStateID" to 1L,
                        "entity" to speechEntity,
                        "speechMode" to if (speechEntity == 0L) -1L else speechMode,
                    ),
                ),
            "resources" to resources,
        )

    /** [onUserRequestedUi] 的结果：[retake] = 主屏本就归手机，需先报让出再报拿回。 */
    class UiRequest(
        val note: String,
        val retake: Boolean,
        val rebuildStream: Boolean = false,
        val allowed: Boolean = true,
    )

    /**
     * 用户在车机上点了 CarPlay 图标：用户发起的拿回主屏。
     *
     * 与 [onUserReturnedToCar] 对称：返回车机时主屏与主音频一起交还，重新进入时也必须
     * 一起拿回。只拿回主屏会让 `modesChanged` 继续报「主音频=车机」，车机不会播放
     * CarPlay 声音（艾瑞泽 8，2026-11-06：0x10021 返回车机后点图标重进无声）。
     */
    @Synchronized
    fun onUserRequestedUi(takeAudio: Boolean = true): UiRequest {
        val screen = resources.getValue(SCREEN)
        if (screen.owner == Entity.CONTROLLER) {
            val audioNote = if (takeAudio) retakeMainAudioForUserRequest() else ""
            syncAppStatesWithMainAudio()
            return UiRequest("主屏本就归手机，先报让出再拿回$audioNote", retake = true, rebuildStream = screenRelinquished)
        }
        val constraint = screen.holdingConstraintFor(Entity.CONTROLLER, isTake = true)
        if (constraint > PRIORITY_USER_INITIATED) {
            return UiRequest("车机持有主屏的约束高于 userInitiated，不抢", retake = false, allowed = false)
        }
        val audioNote = if (takeAudio) retakeMainAudioForUserRequest() else ""
        screen.permanent = Entity.CONTROLLER
        screen.takeConstraint = CONSTRAINT_USER_INITIATED
        screen.borrowConstraint = CONSTRAINT_ANYTIME
        screen.borrowers.clear()
        syncAppStatesWithMainAudio()
        val rebuild = screenRelinquished
        return UiRequest("用户点图标，拿回主屏（车机约束 $constraint ≤ userInitiated）$audioNote", retake = false, rebuildStream = rebuild)
    }

    /** 用户发起重进 CarPlay 时顺带拿回主音频；约束高于 userInitiated（如倒车提示音）时不抢。 */
    private fun retakeMainAudioForUserRequest(): String {
        val audio = resources.getValue(MAIN_AUDIO)
        if (audio.owner == Entity.CONTROLLER) return ""
        val constraint = audio.holdingConstraintFor(Entity.CONTROLLER, isTake = true)
        if (constraint > PRIORITY_USER_INITIATED) {
            return "；主音频约束 $constraint 高于 userInitiated，不抢"
        }
        audio.permanent = Entity.CONTROLLER
        audio.takeConstraint = CONSTRAINT_ANYTIME
        audio.borrowConstraint = CONSTRAINT_ANYTIME
        audio.borrowers.clear()
        return "；同时拿回主音频（约束 $constraint）"
    }

    /** [claimed] = 是否真的改成手机持有；车机约束高于 userInitiated 时保持原归属。 */
    class AudioClaim(
        val note: String,
        val claimed: Boolean,
    )

    /**
     * 建立主音频流前由手机接管主音频。
     *
     * 真 iPhone 的顺序是先报 `mainAudio controller`，约 2.5 s 后才 `Main audio setting up`。
     * 若 `/info` 里主音频仍归车机（take）或被车机借用（borrow），直接发音频 `SETUP` 时
     * VW4131 会以 `400 Bad Request` 拒绝三档候选；先报归手机可避免把资源仲裁失败误判成编码或格式问题。
     * 但车机以高于 userInitiated 的约束持有或借用（例如倒车提示音）时不能抢占，如实保持原归属。
     */
    @Synchronized
    fun onAudioStreamStarting(): AudioClaim {
        val audio = resources.getValue(MAIN_AUDIO)
        if (audio.owner == Entity.CONTROLLER) {
            audioClaimPending = false
            return AudioClaim("主音频本就归手机", claimed = true)
        }
        val constraint = audio.holdingConstraintFor(Entity.CONTROLLER, isTake = true)
        if (constraint > PRIORITY_USER_INITIATED) {
            audioClaimPending = true
            return AudioClaim("车机持有主音频的约束 $constraint 高于 userInitiated，不抢占", claimed = false)
        }
        audio.permanent = Entity.CONTROLLER
        audio.takeConstraint = CONSTRAINT_ANYTIME
        audio.borrowConstraint = CONSTRAINT_ANYTIME
        audio.borrowers.clear()
        syncAppStatesWithMainAudio()
        audioClaimPending = false
        return AudioClaim("音频流建立前接管主音频（车机约束 $constraint ≤ userInitiated）", claimed = true)
    }

    /**
     * claim 因约束被拒后，约束已解除或主音频已归还时返回 true，调用方应重试建立音频流。
     * 只消费一次；主音频仍被高约束占用时保持待重试状态。
     */
    @Synchronized
    fun consumeAudioClaimRetry(): Boolean {
        if (!audioClaimPending) return false
        val audio = resources.getValue(MAIN_AUDIO)
        val constraint = audio.holdingConstraintFor(Entity.CONTROLLER, isTake = true)
        // 归还（owner=phone）或约束降到 userInitiated 及以下都值得重试；两者都不满足时
        // 继续等待，避免每次 changeModes 都白跑一次 SETUP。
        if (audio.owner != Entity.CONTROLLER && constraint > PRIORITY_USER_INITIATED) return false
        audioClaimPending = false
        return true
    }

    /**
     * 主音频曾被车机占用或借用、随后归还给手机时返回 true（只消费一次）。
     *
     * 音频流建立后车机借用主音频（例如通话把主音频借走，`unborrowConstraint=1000`），
     * 借用期间可能暂停消费；UNBORROW 归还后旧流的编码器/RTP 状态未必还能继续发声。
     * 调用方据此结束旧流并重新协商 `SETUP`，只在发送端仍在运行时重建。
     */
    @Synchronized
    fun consumeMainAudioBorrowReturned(): Boolean {
        if (!mainAudioBorrowReturned) return false
        mainAudioBorrowReturned = false
        return true
    }

    /**
     * 首帧就绪后的一次性 `InitialCarPlayConnection` 主屏接管（对应 iOS `_central_TakeScreen`）。
     *
     * 每轮最多成功/消费一次；若车机在手机接管后再次以 `userInitiated(500)` 拿走主屏，
     * 手机绝不再自动反抢（防乒乓死循环）。
     */
    @Synchronized
    fun claimScreenForInitialConnection(): Boolean {
        if (initialScreenClaimed) return false
        val screen = resources.getValue(SCREEN)
        if (screen.owner == Entity.CONTROLLER) {
            initialScreenClaimed = true
            return false
        }
        val constraint = screen.holdingConstraintFor(Entity.CONTROLLER, isTake = true)
        if (constraint > PRIORITY_USER_INITIATED) return false
        initialScreenClaimed = true
        screen.permanent = Entity.CONTROLLER
        screen.takeConstraint = CONSTRAINT_USER_INITIATED
        screen.borrowConstraint = CONSTRAINT_ANYTIME
        screen.borrowers.clear()
        return true
    }

    /**
     * 用户在 CarWith 点了「返回车机」（`0x10021`）或自绘桌面点了「返回车机」：
     * 主屏与主音频都报归车机，与真 iPhone 点车机原生图标回到车机界面一致。
     * takeConstraint 放宽到 anytime，用户之后再点 CarPlay 图标（requestUI）仍可拿回。
     *
     * [source] 决定本次让出是否属于 CarWith 用户返回实验；自绘桌面返回沿用原让屏/重进路径。
     */
    @Synchronized
    fun onUserReturnedToCar(source: UserReturnSource = UserReturnSource.CAR_WITH): String {
        for (resource in resources.values) {
            resource.permanent = Entity.ACCESSORY
            resource.takeConstraint = CONSTRAINT_ANYTIME
            resource.borrowConstraint = CONSTRAINT_ANYTIME
            resource.borrowers.clear()
        }
        screenRelinquished = true
        userReturnedScreenYielded = source == UserReturnSource.CAR_WITH
        syncAppStatesWithMainAudio()
        return describe()
    }

    @Synchronized
    fun onScreenStreamRestored() {
        if (phoneOwnsScreen) {
            screenRelinquished = false
            userReturnedScreenYielded = false
        }
    }

    /** modesChanged 的 resources 段；[releaseScreen] = 本条报主屏归车机（拿回前的让出），不改记录的归属。 */
    @Synchronized
    fun resourcesPayload(releaseScreen: Boolean = false): List<Map<String, Any?>> =
        resources.map { (id, resource) ->
            val released = releaseScreen && id == SCREEN
            linkedMapOf<String, Any?>(
                "resourceID" to id,
                "entity" to (if (released) Entity.ACCESSORY else resource.owner).code,
                "permanentEntity" to (if (released) Entity.ACCESSORY else resource.permanent).code,
            )
        }

    @Synchronized
    fun describe(): String =
        resources.entries.joinToString(" ") { (id, resource) ->
            val name = if (id == SCREEN) "主屏" else "主音频"
            val owner =
                when {
                    resource.owner == Entity.CONTROLLER -> "手机"
                    resource.borrowed -> "车机借用"
                    else -> "车机"
                }
            // 借用期间真正约束 requestUI / 音频 claim 的是当前生效借用记录的 unborrowConstraint。
            val constraint = resource.activeBorrow?.unborrowConstraint ?: resource.takeConstraint
            "$name=$owner(约束 $constraint)"
        }

    private fun applyRequests(
        container: Map<*, *>?,
        initial: Boolean,
    ): String {
        val requests = container?.get("resources") as? List<*>
        val appStates = container?.get("appStates") as? List<*>
        if (requests == null && appStates == null) return "无资源请求，保持 ${describe()}"
        val mainAudioOwnerBefore = resources.getValue(MAIN_AUDIO).owner

        requests?.forEach { entry ->
            val request = entry as? Map<*, *> ?: return@forEach
            val id = (request["resourceID"] as? Number)?.toLong() ?: return@forEach
            val resource = resources[id] ?: return@forEach
            val previousOwner = resource.owner
            val type = (request["transferType"] as? Number)?.toInt() ?: return@forEach
            val priority =
                (request["transferPriority"] as? Number)?.toInt()?.takeIf { it > 0 } ?: PRIORITY_NICE_TO_HAVE
            val rawTake = (request["takeConstraint"] as? Number)?.toInt()?.takeIf { it > 0 } ?: CONSTRAINT_ANYTIME
            val rawBorrow = (request["borrowConstraint"] as? Number)?.toInt()?.takeIf { it > 0 } ?: CONSTRAINT_ANYTIME
            val normalizeInitialNiceToHave =
                initial && type == TRANSFER_TAKE && priority == PRIORITY_NICE_TO_HAVE
            val takeConstraint = if (normalizeInitialNiceToHave) CONSTRAINT_ANYTIME else rawTake
            val borrowConstraint = if (normalizeInitialNiceToHave) CONSTRAINT_ANYTIME else rawBorrow

            when (type) {
                TRANSFER_TAKE ->
                    // 开场 niceToHave 的 take = 「没人要就先放车机」：手机要，就归手机（VW4211 22:46 实测）
                    if (initial && priority < PRIORITY_USER_INITIATED) {
                        resource.permanent = Entity.CONTROLLER
                        resource.takeConstraint =
                            if (id == SCREEN) CONSTRAINT_USER_INITIATED else CONSTRAINT_ANYTIME
                        resource.borrowConstraint = CONSTRAINT_ANYTIME
                        resource.borrowers.clear()
                    } else if (initial || priority >= resource.holdingConstraintFor(Entity.ACCESSORY, isTake = true)) {
                        resource.permanent = Entity.ACCESSORY
                        resource.takeConstraint = takeConstraint
                        resource.borrowConstraint = borrowConstraint
                        resource.borrowers.clear()
                    }
                TRANSFER_UNTAKE ->
                    if (initial) {
                        resource.permanent = Entity.CONTROLLER
                        resource.takeConstraint =
                            if (id == SCREEN) CONSTRAINT_USER_INITIATED else CONSTRAINT_ANYTIME
                        resource.borrowConstraint = CONSTRAINT_ANYTIME
                        resource.borrowers.clear()
                    } else {
                        if (resource.permanent == Entity.ACCESSORY) {
                            resource.takeConstraint = CONSTRAINT_ANYTIME
                            resource.borrowConstraint = CONSTRAINT_ANYTIME
                        }
                        if (id == SCREEN &&
                            resource.holdingConstraintFor(Entity.CONTROLLER, isTake = true) <= PRIORITY_USER_INITIATED
                        ) {
                            resource.permanent = Entity.CONTROLLER
                            resource.takeConstraint = CONSTRAINT_USER_INITIATED
                            resource.borrowConstraint = CONSTRAINT_ANYTIME
                            resource.borrowers.clear()
                        }
                    }
                TRANSFER_BORROW -> {
                    val unborrowConstraint =
                        (request["unborrowConstraint"] as? Number)?.toInt()?.takeIf { it > 0 } ?: borrowConstraint
                    val borrowId = request["borrowID"]?.toString()
                    val succeeded = initial || priority >= resource.holdingConstraintFor(Entity.ACCESSORY, isTake = false)
                    resource.borrowers.add(0, BorrowRecord(Entity.ACCESSORY, borrowId, unborrowConstraint, active = succeeded))
                }
                TRANSFER_UNBORROW -> {
                    val borrowId = request["borrowID"]?.toString()
                    val matchedById =
                        if (borrowId != null) {
                            (resource.borrowers.lastIndex downTo 0).firstOrNull { index ->
                                val record = resource.borrowers[index]
                                record.entity == Entity.ACCESSORY && record.borrowId == borrowId
                            }
                        } else {
                            null
                        }
                    val targetIndex =
                        matchedById
                            ?: (resource.borrowers.lastIndex downTo 0).firstOrNull { index ->
                                resource.borrowers[index].entity == Entity.ACCESSORY
                            }
                    if (targetIndex != null) {
                        resource.borrowers.removeAt(targetIndex)
                    }
                    if (resource.borrowers.isNotEmpty() && resource.borrowers.none { it.active }) {
                        resource.borrowers[0].active = true
                    }
                }
            }
            if (!initial &&
                id == SCREEN &&
                previousOwner == Entity.CONTROLLER &&
                resource.owner == Entity.ACCESSORY
            ) {
                screenRelinquished = true
            }
        }
        if (!initial &&
            mainAudioOwnerBefore == Entity.ACCESSORY &&
            resources.getValue(MAIN_AUDIO).owner == Entity.CONTROLLER
        ) {
            mainAudioBorrowReturned = true
        }
        syncAppStatesWithMainAudio()
        applyAppStates(appStates, initial)
        return describe()
    }

    private fun syncAppStatesWithMainAudio() {
        val audioEntity = resources.getValue(MAIN_AUDIO).owner.code
        if (speechEntity != 0L && speechEntity != audioEntity) {
            speechEntity = 0L
            speechMode = -1L
        }
        if (phoneCallEntity != 0L && phoneCallEntity != audioEntity) {
            phoneCallEntity = 0L
        }
    }

    private fun applyAppStates(
        entries: List<*>?,
        initial: Boolean,
    ) {
        if (entries == null) return
        val audioOwner = resources.getValue(MAIN_AUDIO).owner
        for (entry in entries) {
            val map = entry as? Map<*, *> ?: continue
            when ((map["appStateID"] as? Number)?.toLong()) {
                1L -> {
                    val mode = (map["speechMode"] as? Number)?.toLong() ?: 0L
                    if (mode == -1L && (initial || speechEntity == Entity.ACCESSORY.code)) {
                        speechEntity = 0L
                        speechMode = -1L
                    } else if ((mode == 1L || mode == 2L) && audioOwner == Entity.ACCESSORY) {
                        speechEntity = Entity.ACCESSORY.code
                        speechMode = mode
                    }
                }
                2L -> {
                    val state = map["state"] as? Boolean ?: continue
                    if (state && audioOwner == Entity.ACCESSORY) {
                        phoneCallEntity = Entity.ACCESSORY.code
                    } else if (!state && (initial || phoneCallEntity == Entity.ACCESSORY.code)) {
                        phoneCallEntity = 0L
                    }
                }
                3L -> {
                    val state = map["state"] as? Boolean ?: continue
                    if (state) {
                        turnByTurnEntity = Entity.ACCESSORY.code
                    } else if (!state && (initial || turnByTurnEntity == Entity.ACCESSORY.code)) {
                        turnByTurnEntity = 0L
                    }
                }
            }
        }
    }

    companion object {
        const val SCREEN = 1L
        const val MAIN_AUDIO = 2L
        const val TRANSFER_TAKE = 1
        const val TRANSFER_UNTAKE = 2
        const val TRANSFER_BORROW = 3
        const val TRANSFER_UNBORROW = 4
        const val PRIORITY_NICE_TO_HAVE = 100
        const val PRIORITY_USER_INITIATED = 500
        const val CONSTRAINT_ANYTIME = 100
        const val CONSTRAINT_USER_INITIATED = 500
        const val CONSTRAINT_NEVER = 1000
    }
}
