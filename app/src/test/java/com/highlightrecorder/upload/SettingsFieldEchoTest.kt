package com.highlightrecorder.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dft-I12-02 回归测试:DataStore 回灌滞后期,文本框显示决策与错误态判定。
 *
 * 纯函数测试,不依赖 Compose/Android 运行时。
 */
class SettingsFieldEchoTest {

    /**
     * 聚焦 + 有草稿 → 逐击键显示完整前缀,即使持久化值仍停在旧中间值。
     * 这就是修复前丢字/错位的场景:draft 每次都领先于 persisted。
     */
    @Test
    fun focusedDraft_winsOverLaggingPersistedValue_forEveryKeystroke() {
        val typed = "http://drive.test:15731"
        val stalePersisted = "http://dri" // 异步写盘滞后,回灌仍停在旧值
        var draft: String? = null

        typed.indices.forEach { i ->
            draft = typed.substring(0, i + 1)
            assertEquals(
                "第 ${i + 1} 次击键后必须显示已输入的完整前缀",
                draft,
                echoedFieldText(stalePersisted, draft, focused = true),
            )
        }
        assertEquals(typed, echoedFieldText(stalePersisted, draft, focused = true))
    }

    @Test
    fun unfocused_showsPersistedValue_notDraft() {
        assertEquals(
            "https://persisted.example.com",
            echoedFieldText("https://persisted.example.com", "https://draft.example.com", focused = false),
        )
    }

    @Test
    fun refocusedWithoutDraft_showsPersistedValue() {
        assertEquals(
            "https://persisted.example.com",
            echoedFieldText("https://persisted.example.com", null, focused = true),
        )
    }

    /**
     * 对照组:Dft-I12-02 修复前的直绑行为。draft 恒为 null 时,滞后的持久化值
     * 就是显示值,后续击键会基于被回滚的缓冲(丢字/错位)。
     */
    @Test
    fun withoutDraft_laggingPersistedValueIsShown_preFixBehavior() {
        assertEquals(
            "修复前:没有草稿保护时,回灌停在 http://dri 就显示 http://dri",
            "http://dri",
            echoedFieldText("http://dri", null, focused = true),
        )
    }

    @Test
    fun serverUrlError_illegalShownTextIsError() {
        assertTrue(showServerUrlError("not a url"))
        assertTrue(showServerUrlError("ftp://drive.example.com"))
        assertTrue(showServerUrlError("https://user:pass@drive.example.com"))
    }

    @Test
    fun serverUrlError_debugBypassPrivateHttpIsValid() {
        // testDebugUnitTest 变体:BuildConfig.DEBUG && ALLOW_PRIVATE_BASE_URL == true,
        // 隔离联调旁路放行 http/私网,故该地址合法、不应显示红框。
        assertFalse(showServerUrlError("http://drive.test:15731"))
        assertFalse(showServerUrlError("https://drive.example.com"))
    }

    @Test
    fun serverUrlError_emptyTextIsNotError() {
        assertFalse(showServerUrlError(""))
    }
}
