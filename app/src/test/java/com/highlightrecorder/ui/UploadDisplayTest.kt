package com.highlightrecorder.ui

import com.highlightrecorder.R
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.db.UploadTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * D-105：上传记录显示层的文案映射与档名选择。
 * 只测纯函数，不依赖 Android/Compose；strings.xml 的逐字文案另做静态核对。
 */
class UploadDisplayTest {

    private fun task(
        state: String,
        hold: String? = null,
        fileName: String = "巡查 记录 2026-12-14.mp4",
        nextRetryAt: Long? = null,
        lastError: String? = null,
    ) = UploadTaskEntity(
        clientUploadId = "id-$state-$hold",
        contentUri = "content://media/external/video/media/1",
        fileName = fileName,
        mimeType = "video/mp4",
        sizeBytes = 1024,
        recordedAt = 1_700_000_000_000L,
        state = state,
        hold = hold,
        nextRetryAt = nextRetryAt,
        lastError = lastError,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_000_000L,
    )

    // ---- 状态 → 文案
    @Test
    fun `every persisted state maps to its exact copy resource`() {
        val cases = listOf(
            task(UploadTaskEntity.STATE_QUEUED) to R.string.upload_status_queued,
            task(UploadTaskEntity.STATE_UPLOADING) to R.string.upload_status_uploading,
            task(UploadTaskEntity.STATE_DONE) to R.string.upload_status_done,
            task(UploadTaskEntity.STATE_RETRY_WAIT, nextRetryAt = 123L) to R.string.upload_status_retry_wait,
            task(UploadTaskEntity.STATE_AUTH_SUSPECT) to R.string.upload_status_auth_suspect,
            task(UploadTaskEntity.STATE_FAILED) to R.string.upload_status_failed,
            task(
                UploadTaskEntity.STATE_UNRESOLVED,
                hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN,
            ) to R.string.upload_status_unresolved,
        )
        cases.forEach { (task, expected) ->
            assertEquals("${task.state}/${task.hold}", expected, uploadStatusTextRes(task))
        }
    }

    @Test
    fun `unfinished hold states never map to the done copy`() {
        val cases = listOf(
            task(UploadTaskEntity.STATE_QUEUED, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF) to
                R.string.upload_status_auto_upload_off,
            task(UploadTaskEntity.STATE_RETRY_WAIT, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF) to
                R.string.upload_status_auto_upload_off,
            task(
                UploadTaskEntity.STATE_UNRESOLVED,
                hold = UploadTaskEntity.HOLD_TARGET_UNCLEAR,
            ) to R.string.upload_status_target_unclear,
            // D-89 之前的 RETRY_WAIT 没有 nextRetryAt：按认证暂停处理，不得写成等待重试
            task(UploadTaskEntity.STATE_RETRY_WAIT, nextRetryAt = null) to
                R.string.upload_status_auth_suspect,
        )
        cases.forEach { (task, expected) ->
            assertEquals("${task.state}/${task.hold}", expected, uploadStatusTextRes(task))
            assertTrue("未完成状态不得使用成功文案", expected != R.string.upload_status_done)
        }
    }

    // ---- 档名选择：待上传 vs 上传时
    @Test
    fun `done uses uploaded file name label and everything else uses pending`() {
        assertEquals(
            R.string.upload_file_uploaded_label,
            uploadFileNameLabelRes(task(UploadTaskEntity.STATE_DONE)),
        )
        listOf(
            UploadTaskEntity.STATE_QUEUED,
            UploadTaskEntity.STATE_UPLOADING,
            UploadTaskEntity.STATE_RETRY_WAIT,
            UploadTaskEntity.STATE_AUTH_SUSPECT,
            UploadTaskEntity.STATE_FAILED,
            UploadTaskEntity.STATE_UNRESOLVED,
        ).forEach { state ->
            assertEquals(
                state,
                R.string.upload_file_pending_label,
                uploadFileNameLabelRes(task(state)),
            )
        }
    }

    @Test
    fun `display file name is the task file name and blank names are not invented`() {
        assertEquals(
            "巡查 记录 2026-12-14.mp4",
            displayFileName(task(UploadTaskEntity.STATE_QUEUED)),
        )
        assertNull(displayFileName(task(UploadTaskEntity.STATE_QUEUED, fileName = "")))
        assertNull(displayFileName(task(UploadTaskEntity.STATE_DONE, fileName = "   ")))
    }

    // ---- 片库卡：已上传时补充实际送出的文件名
    @Test
    fun `library done status exposes the uploaded file name without changing its text`() {
        val target = UploadTarget("https://drive.example.com", "v1:" + "a".repeat(64), "岗位A")
        val done = task(UploadTaskEntity.STATE_DONE, fileName = "巡查 记录 2026-12-14.mp4").copy(
            targetBase = target.base,
            targetId = target.id,
            targetLabel = target.label,
        )
        val status = clipUploadStatus("content://media/external/video/media/1", listOf(done))
        assertEquals("已上传到「岗位A」", status.text)
        assertEquals("巡查 记录 2026-12-14.mp4", status.uploadedFileName)
    }

    @Test
    fun `library pending status never exposes an uploaded file name`() {
        val status = clipUploadStatus(
            "content://media/external/video/media/1",
            listOf(task(UploadTaskEntity.STATE_QUEUED)),
        )
        assertNull(status.uploadedFileName)
        assertFalse(status.text.contains("已上传"))
    }

    // ---- 剪贴板：用户点击才写、只写一个名称
    private class RecordingClipboard : TextClipboard {
        val calls = mutableListOf<Pair<String, String>>()
        override fun copyText(label: String, text: String) {
            calls += label to text
        }
    }

    @Test
    fun `copy writes the file name exactly once`() {
        val clipboard = RecordingClipboard()
        assertTrue(copyFileName(clipboard, "巡查 记录 2026-12-14.mp4"))
        assertEquals(1, clipboard.calls.size)
        assertEquals("巡查 记录 2026-12-14.mp4", clipboard.calls.single().second)
    }

    @Test
    fun `blank file name is never written to the clipboard`() {
        val clipboard = RecordingClipboard()
        assertFalse(copyFileName(clipboard, "   "))
        assertTrue(clipboard.calls.isEmpty())
    }

    // ---- strings.xml：逐字简体文案
    @Test
    fun `strings xml keeps the exact simplified copy`() {
        val strings = readStrings()
        assertEquals("已加入队列，等待上传", strings["upload_status_queued"])
        assertEquals("正在上传", strings["upload_status_uploading"])
        assertEquals("已上传到你的云盘", strings["upload_status_done"])
        assertEquals("上传未完成，等待重试", strings["upload_status_retry_wait"])
        assertEquals("认证已暂停，需重新绑定后恢复", strings["upload_status_auth_suspect"])
        assertEquals("上传失败", strings["upload_status_failed"])
        assertEquals("上传结果未确认", strings["upload_status_unresolved"])
        assertEquals("待上传文件名", strings["upload_file_pending_label"])
        assertEquals("上传时文件名", strings["upload_file_uploaded_label"])
        assertEquals("已复制文件名", strings["upload_copy_file_name_done"])
        assertEquals(
            "已上传到你的云盘。请到 OA 原业务记录，按下方文件名关联并提交审核。",
            strings["upload_done_guidance"],
        )
        assertEquals("接收位置：%1\$s（接收位置不是审核人）", strings["upload_receive_location"])
        assertTrue(
            strings.getValue("upload_done_guidance_missing_name")
                .contains("本机没有记录上传时文件名"),
        )
        assertEquals("上传时文件名：%1\$s", strings["library_uploaded_file_name"])
        assertEquals(
            "已加入上传记录（待上传文件名：%1\$s）",
            strings["library_result_queued_with_file_name"],
        )
    }

    @Test
    fun `strings xml contains no traditional characters`() {
        val raw = stringsFile().readText()
        val traditional = "們個這說對時間開關後傳檔復綁認證暫雲盤審錄庫選擇錯誤結確隊試敗與為會還將於從動態"
        traditional.forEach { ch ->
            assertFalse("strings.xml 含繁体字：$ch", raw.contains(ch))
        }
    }

    private fun stringsFile(): File {
        val candidates = listOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("strings.xml not found from ${File(".").absolutePath}")
    }

    private fun readStrings(): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsFile())
        val nodes = doc.getElementsByTagName("string")
        val out = HashMap<String, String>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i)
            val name = element.attributes.getNamedItem("name")?.nodeValue ?: continue
            out[name] = element.textContent
        }
        return out
    }
}
