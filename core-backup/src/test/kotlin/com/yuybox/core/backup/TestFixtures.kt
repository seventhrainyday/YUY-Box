package com.yuybox.core.backup

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionInfo
import com.yuybox.core.model.ThemeMode

/** 测试用口令（纯假数据）。每次调用返回新数组，避免跨测试共享可变状态。 */
internal fun samplePassword(): CharArray = "test-password".toCharArray()

/** 覆盖中文、节点凭据、订阅 URL 令牌与 WebDAV 密码的纯假数据样本。 */
internal fun sampleBackupPayload(): BackupPayload = BackupPayload(
    appVersion = "1.0.0",
    kernelVersion = "1.14.11",
    createdAt = 1_700_000_000_000L,
    device = "测试设备 Fake Pixel",
    profiles = listOf(
        ProxyProfile(
            id = "profile-1",
            type = "shadowsocks",
            name = "香港 测试节点 ①",
            server = "198.51.100.10",
            port = 443,
            fields = mapOf(
                "method" to "aes-256-gcm",
                "password" to "fake-secret-password",
            ),
            tags = listOf("测试", "fake"),
            createdAt = 10L,
            updatedAt = 20L,
        ),
        ProxyProfile(
            id = "profile-2",
            type = "trojan",
            name = "日本 测试节点",
            server = "198.51.100.11",
            port = 8443,
            fields = mapOf(
                "password" to "fake-trojan-password",
                "sni" to "example.com",
            ),
            subscriptionId = "sub-1",
            source = ProfileSource.SUBSCRIPTION,
            createdAt = 30L,
            updatedAt = 40L,
        ),
    ),
    groups = listOf(
        ProxyGroup(
            id = "group-1",
            name = "常用分组",
            type = GroupType.SELECTOR,
            sortOrder = 1,
            createdAt = 50L,
        ),
        ProxyGroup(
            id = "group-2",
            name = "自动测速",
            type = GroupType.URL_TEST,
            testUrl = "https://www.gstatic.com/generate_204",
            sortOrder = 2,
        ),
    ),
    rules = listOf(
        RouteRule(
            id = "rule-1",
            type = RuleType.DOMAIN_SUFFIX,
            value = "example.com",
            outbound = "proxy",
            sortOrder = 1,
        ),
        RouteRule(
            id = "rule-2",
            type = RuleType.IP_CIDR,
            value = "203.0.113.0/24",
            outbound = "direct",
            sortOrder = 2,
        ),
    ),
    subscriptions = listOf(
        Subscription(
            id = "sub-1",
            name = "测试订阅",
            url = "https://sub.example.com/fake-token-123456",
            createdAt = 60L,
            info = SubscriptionInfo(upload = 1L, download = 2L, total = 100L),
        ),
    ),
    settings = AppSettings(
        themeMode = ThemeMode.DARK,
        bypassCn = true,
        selectedProfileId = "profile-1",
        webDavUrl = "https://dav.example.com/remote.php/dav/files/tester/",
        webDavUsername = "tester",
        webDavPassword = "test-password",
        webDavPath = "/YUY-Box/backup.json",
    ),
)
