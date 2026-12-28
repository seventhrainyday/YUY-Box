package com.yuybox.core.model

/**
 * 1.0.16 F 线 31：导入 / 添加时的去重口径（纯 JVM，便于单测）。
 *
 * 导入节点：同一连接参数（协议 / 服务器 / 端口 / 全部 fields 排序后）视为同一节点，
 * 已在库中的或同批重复的条目跳过并计数，避免同一份配置被导入两遍后列表里出现两条一样的节点；
 * 名称 / 标签 / 分组 / 排序 / detour 不参与判定（改名后的同一节点仍算重复）。
 * 不静默覆盖：跳过的条目只计数并由调用方报告，不会改写本地已有的名称/启用状态。
 *
 * 添加订阅：同一 URL（trim 后）已存在时视为重复，返回已有订阅供调用方提示，不再新建一条。
 */
object ProfileImportDedupe {
    /** 连接指纹：协议 + 服务器 + 端口 + 全部 fields（键排序，值原样）。 */
    fun connectionKey(profile: ProxyProfile): String = buildString {
        append(profile.type.trim().lowercase()).append('\u0001')
        append(profile.server.trim().lowercase()).append('\u0001')
        append(profile.port).append('\u0001')
        profile.fields.toSortedMap().forEach { (k, v) -> append(k).append('=').append(v).append('\u0002') }
    }

    /**
     * 过滤 [incoming] 中与 [existing] 或本批前面条目连接参数相同的节点。
     * 返回（应导入的节点, 被跳过的重复数量）。
     */
    fun filter(existing: List<ProxyProfile>, incoming: List<ProxyProfile>): Pair<List<ProxyProfile>, Int> {
        val seen = HashSet<String>()
        existing.forEach { seen += connectionKey(it) }
        val kept = ArrayList<ProxyProfile>()
        var skipped = 0
        for (profile in incoming) {
            if (!seen.add(connectionKey(profile))) {
                skipped++
                continue
            }
            kept += profile
        }
        return kept to skipped
    }
}

/** 添加订阅时按 URL（trim 后）去重。 */
object SubscriptionDedupe {
    fun duplicateOf(existing: List<Subscription>, url: String): Subscription? {
        val target = url.trim()
        if (target.isEmpty()) return null
        return existing.firstOrNull { it.url.trim() == target }
    }
}
