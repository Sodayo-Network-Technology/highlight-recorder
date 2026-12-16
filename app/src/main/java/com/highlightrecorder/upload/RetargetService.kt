package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 「重试」一条任务的结果。 */
sealed interface RetryResult {
    object NotFound : RetryResult

    /** 上传中/已完成:不动。 */
    object Ignored : RetryResult

    /** 已重新排队(服务端幂等键不变)。 */
    object Requeued : RetryResult

    /** 认证暂停:受限探测通过,恢复了多少条同目标的暂停任务。没有在这里上传。 */
    data class AuthResumed(val released: Int) : RetryResult

    /** 认证暂停:探测通过,但这一条的目标与当前绑定不同,仍保持暂停(需用户逐项确认改投)。 */
    object AuthTargetDiffers : RetryResult

    /** 认证暂停:探测没有通过,任务保持暂停。 */
    data class AuthStillPaused(val outcome: AuthProbeOutcome) : RetryResult

    /** 认证暂停:队列里已没有暂停任务。 */
    object AuthNothing : RetryResult
}

/** 逐项改投的结果。 */
sealed interface RetargetResult {
    object NotFound : RetargetResult

    object UploadingOrDone : RetargetResult

    /** 任务或绑定与用户确认时不一致:未改投。 */
    object Changed : RetargetResult

    /** 新目标就是原目标:未产生新任务。 */
    sealed interface SameTarget : RetargetResult {
        object Requeued : SameTarget
        data class AuthResumed(val released: Int) : SameTarget
        object AuthTargetDiffers : SameTarget
        data class AuthStillPaused(val outcome: AuthProbeOutcome) : SameTarget
        object AuthNothing : SameTarget
    }

    /** 结果不明的任务:在原目标核实到已落件,已标记为已上传,未改投、未重复上传。 */
    data class LandedMarkedDone(val fileId: String) : RetargetResult

    /** 结果不明且无法核实:未改投(避免重复上传)。 */
    data class CannotVerify(val reason: String) : RetargetResult

    /** 已改投到用户确认的新目标并重新入队。[verifiedNotLanded]=改投前在原目标确认过未落件。 */
    data class Retargeted(val verifiedNotLanded: Boolean) : RetargetResult
}

/**
 * 队列页的逐项操作(重试 / 确认改投)。只依赖 [UploadRuntime] 与上传锁,不含 Android
 * 类型,生产由 UploadViewModel 调用,测试用合成仓库与协议客户端驱动。
 *
 * 不变量:
 *  - 每次只针对一条任务;没有整队改投;
 *  - 上传中/已完成不改写;
 *  - 新目标等于原目标:不改写目标快照、不新建任务,按原任务继续;
 *  - 结果不明的任务:先在原目标核实是否已落件,查不到结论就不改投;
 *  - 认证暂停的任务:「重试」=受限鉴权探测,凭据被接受才恢复,这里不上传。
 */
class RetargetService(private val rt: UploadRuntime, private val lock: Mutex) {

    private suspend fun wifiOnly(): Boolean = rt.settings().wifiOnly

    private fun currentTarget(): UploadTarget? = rt.binding()?.target

    suspend fun retry(id: String): RetryResult = lock.withLock {
        val task = rt.repo.byId(id) ?: return@withLock RetryResult.NotFound
        if (isFrozen(task)) return@withLock RetryResult.Ignored
        if (waitKindOf(task) == UploadWaitKind.AUTH_SUSPECT) return@withLock recoverAuth()
        rt.repo.resetForRetry(id)
        rt.scheduler.enqueue(id, wifiOnly())
        RetryResult.Requeued
    }

    /** 受限探测后恢复(调用方已持有上传锁,这里不再加锁)。 */
    private suspend fun recoverAuth(): RetryResult {
        val recovery = QueueCoordinator(rt).recoverAuthByProbe()
        return when (recovery.outcome) {
            null -> RetryResult.AuthNothing
            AuthProbeOutcome.ACCEPTED ->
                if (recovery.released > 0) RetryResult.AuthResumed(recovery.released) else RetryResult.AuthTargetDiffers
            else -> RetryResult.AuthStillPaused(recovery.outcome)
        }
    }

    suspend fun retarget(id: String, expectedOld: UploadTarget?, confirmedNew: UploadTarget): RetargetResult {
        val decision = lock.withLock {
            val task = rt.repo.byId(id) ?: return@withLock null
            decideRetarget(task, expectedOld, confirmedNew, currentTarget())
        } ?: return RetargetResult.NotFound

        return when (decision) {
            RetargetDecision.UploadingOrDone -> RetargetResult.UploadingOrDone
            RetargetDecision.ExpectationMismatch, RetargetDecision.BindingChanged -> RetargetResult.Changed
            RetargetDecision.SameTarget -> lock.withLock {
                // 目标没变:不产生新任务。认证暂停走受限探测;其余按原任务重新排队
                val task = rt.repo.byId(id) ?: return@withLock RetargetResult.NotFound
                if (waitKindOf(task) == UploadWaitKind.AUTH_SUSPECT) {
                    when (val r = recoverAuth()) {
                        is RetryResult.AuthResumed -> RetargetResult.SameTarget.AuthResumed(r.released)
                        RetryResult.AuthTargetDiffers -> RetargetResult.SameTarget.AuthTargetDiffers
                        is RetryResult.AuthStillPaused -> RetargetResult.SameTarget.AuthStillPaused(r.outcome)
                        else -> RetargetResult.SameTarget.AuthNothing
                    }
                } else {
                    rt.repo.resetForRetry(id)
                    rt.scheduler.enqueue(id, wifiOnly())
                    RetargetResult.SameTarget.Requeued
                }
            }
            RetargetDecision.NeedsLandedCheck -> {
                // 结果不明:改投前先在原目标核实(网络请求,放在锁外)
                val task = rt.repo.byId(id) ?: return RetargetResult.NotFound
                when (val landed = checkLanded(rt, task)) {
                    is LandedCheck.Landed -> lock.withLock {
                        val current = rt.repo.byId(id) ?: return@withLock RetargetResult.NotFound
                        if (isFrozen(current)) return@withLock RetargetResult.UploadingOrDone
                        rt.repo.markDone(id, landed.fileId)
                        RetargetResult.LandedMarkedDone(landed.fileId)
                    }
                    is LandedCheck.CannotVerify -> RetargetResult.CannotVerify(landed.reason)
                    LandedCheck.NotLanded -> applyRetarget(id, expectedOld, confirmedNew, verifiedNotLanded = true)
                }
            }
            RetargetDecision.Allow -> applyRetarget(id, expectedOld, confirmedNew, verifiedNotLanded = false)
        }
    }

    /** 执行时重验后 CAS 改投;成功才入队。 */
    private suspend fun applyRetarget(
        id: String,
        expectedOld: UploadTarget?,
        confirmedNew: UploadTarget,
        verifiedNotLanded: Boolean,
    ): RetargetResult {
        val ok = lock.withLock {
            // 判定与写入之间任务或绑定可能已变:重新判定
            val current = rt.repo.byId(id) ?: return@withLock null
            if (isFrozen(current)) return@withLock false
            val again = decideRetarget(current, expectedOld, confirmedNew, currentTarget())
            if (again != RetargetDecision.Allow && again != RetargetDecision.NeedsLandedCheck) return@withLock false
            rt.repo.retarget(id, confirmedNew)
        } ?: return RetargetResult.NotFound
        if (!ok) return RetargetResult.Changed
        rt.scheduler.enqueue(id, wifiOnly())
        return RetargetResult.Retargeted(verifiedNotLanded)
    }

    private fun isFrozen(task: UploadTaskEntity): Boolean =
        task.state == UploadTaskEntity.STATE_UPLOADING || task.state == UploadTaskEntity.STATE_DONE
}
