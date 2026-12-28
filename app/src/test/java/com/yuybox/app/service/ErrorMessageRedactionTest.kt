package com.yuybox.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.16 第三轮：内核错误原文出口（UI 错误横幅 / 配置预览 / 日志）统一走 LogRedactor；
 * 这里覆盖 ConnectionManager 把内核校验错误交给 UI 前的脱敏。
 */
class ErrorMessageRedactionTest {
    @Test
    fun humanizeKernelErrorRedactsCredentialsBeforeUiDisplay() {
        val raw = "invalid config: password=super-secret-pass token=abc123456789 " +
            "uuid=11111111-2222-3333-4444-555555555555"
        val out = ConnectionManager.humanizeKernelError(raw)
        assertFalse("密码不得原样进入 UI: $out", out.contains("super-secret-pass"))
        assertFalse("token 不得原样进入 UI: $out", out.contains("abc123456789"))
        assertFalse("UUID 不得原样进入 UI: $out", out.contains("11111111-2222-3333-4444-555555555555"))
        assertTrue("仍应保留可读的分类提示: $out", out.contains("："))
    }
}
