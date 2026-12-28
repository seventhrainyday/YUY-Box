package com.yuybox.core.model

/**
 * 1.0.16 第八轮：订阅 warning 到 UI 的纯映射（可行为测试，不依赖 Compose/Room）。
 * 刷新 warning 写入 [Subscription.lastError]（按订阅独立），订阅卡片用 [warningOf] 展示；
 * 手动更新导入报告用 [importReportDetail] / [updatedDetail] 把同一条 warning 带进弹窗，
 * 保证 warning 真到 UI（不是只写日志/只写 lastError）。
 */
object SubscriptionWarningUi {
    /** 订阅卡片应展示的 warning/错误文本；空白视为无。 */
    fun warningOf(subscription: Subscription): String? =
        subscription.lastError?.trim()?.takeIf { it.isNotEmpty() }

    /** 手动更新成功后的 ImportReport.detail：把该订阅的刷新 warning 原样带入弹窗。 */
    fun importReportDetail(subscription: Subscription?): String =
        subscription?.let(::warningOf).orEmpty()

    /** 新增订阅/更新成功后的 ImportReport.detail：warning + 解析失败计数（任一为空则省略）。 */
    fun updatedDetail(warning: String?, parseErrorCount: Int): String =
        listOfNotNull(
            warning?.trim()?.takeIf { it.isNotEmpty() },
            "有 $parseErrorCount 条解析失败，其余节点已导入。".takeIf { parseErrorCount > 0 },
        ).joinToString("\n")

    /** 手动更新成功后 ImportReport.detail 的单条 warning 文本。 */
    fun warningText(warning: String?): String = warning?.trim().orEmpty()
}
