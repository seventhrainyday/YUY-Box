package com.yuybox.core.link

import com.yuybox.core.model.SubscriptionInfo
import java.util.Locale

/**
 * 解析 HTTP 响应头 `subscription-userinfo`：
 * `upload=..; download=..; total=..; expire=..`。
 *
 * 容忍大小写、空格、字段顺序变化、未知键与缺项；没有任何已知键时返回 null。
 */
object SubscriptionUserInfo {
    /** 解析响应头值；无效或不存在已知键时返回 null。 */
    fun parse(header: String?): SubscriptionInfo? {
        if (header == null || header.isBlank()) return null
        val trimmed = header.trim()
        val body = if (trimmed.lowercase(Locale.ROOT).startsWith("subscription-userinfo:")) {
            trimmed.substringAfter(':')
        } else {
            trimmed
        }
        var found = false
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L
        for (part in body.split(';', ',')) {
            val item = part.trim()
            if (item.isEmpty()) continue
            val equals = item.indexOf('=')
            if (equals < 0) continue
            val key = item.substring(0, equals).trim().lowercase(Locale.ROOT)
            val rawValue = item.substring(equals + 1).trim().trim('"', '\'')
            when (key) {
                "upload" -> {
                    found = true
                    upload = parseLong(rawValue) ?: upload
                }
                "download" -> {
                    found = true
                    download = parseLong(rawValue) ?: download
                }
                "total" -> {
                    found = true
                    total = parseLong(rawValue) ?: total
                }
                "expire" -> {
                    found = true
                    expire = parseLong(rawValue) ?: expire
                }
            }
        }
        if (!found) return null
        return SubscriptionInfo(
            upload = upload.coerceAtLeast(0L),
            download = download.coerceAtLeast(0L),
            total = total.coerceAtLeast(0L),
            expireEpochSeconds = expire.coerceAtLeast(0L),
        )
    }

    private fun parseLong(raw: String): Long? {
        if (raw.isEmpty()) return null
        return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
    }
}
