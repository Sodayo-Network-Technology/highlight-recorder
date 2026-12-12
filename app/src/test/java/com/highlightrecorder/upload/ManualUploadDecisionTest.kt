package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 片库手动上传的决策：显式用户操作、必须有可信绑定、同一内容不重复入队、
 * 已完成的片段不再上传；自动上传开关与它无关。
 */
class ManualUploadDecisionTest {

    @Test
    fun unpairedIsRejected() {
        assertEquals(
            ManualUploadDecision.NOT_PAIRED,
            decideManualUpload(paired = false, targetValid = true, existingState = null),
        )
    }

    @Test
    fun pairedWithoutTrustedTargetIsRejected() {
        assertEquals(
            ManualUploadDecision.INVALID_TARGET,
            decideManualUpload(paired = true, targetValid = false, existingState = null),
        )
    }

    @Test
    fun newClipEnqueues() {
        assertEquals(
            ManualUploadDecision.ENQUEUE,
            decideManualUpload(paired = true, targetValid = true, existingState = null),
        )
    }

    @Test
    fun completedClipIsNotUploadedAgain() {
        assertEquals(
            ManualUploadDecision.ALREADY_DONE,
            decideManualUpload(true, true, UploadTaskEntity.STATE_DONE),
        )
    }

    @Test
    fun anyIncompleteTaskBlocksDuplicate() {
        listOf(
            UploadTaskEntity.STATE_QUEUED,
            UploadTaskEntity.STATE_UPLOADING,
            UploadTaskEntity.STATE_RETRY_WAIT,
            UploadTaskEntity.STATE_UNRESOLVED,
            UploadTaskEntity.STATE_FAILED,
        ).forEach { state ->
            assertEquals(
                "state=$state 不应重复入队",
                ManualUploadDecision.ALREADY_TRACKED,
                decideManualUpload(true, true, state),
            )
        }
    }
}
