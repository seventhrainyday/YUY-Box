package com.yuybox.core.backup

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreDiffTest {

    @Test
    fun previewReportsAddedRemovedChangedAndUnchanged() {
        val current = BackupPayload(
            profiles = listOf(
                profile("p-a", "A 保留"),
                profile("p-b", "B 变更", password = "old-password"),
                profile("p-c", "C 删除"),
                profile("p-e", "E 当前名", password = "old-password"),
                profile("p-f", "F 保留"),
            ),
            groups = listOf(
                group("g-a", "GA 保留"),
                group("g-b", "GB 旧"),
                group("g-c", "GC 删除"),
            ),
            rules = listOf(
                rule("r-a", "example.com"),
                rule("r-b", "removed.example.com"),
                rule("r-c", "old.example.com"),
            ),
            subscriptions = listOf(
                subscription("s-a", "SA 保留"),
                subscription("s-b", "SB 变更", url = "https://sub.example.com/fake-old"),
                subscription("s-c", "SC 删除"),
            ),
            settings = AppSettings(),
        )
        val incoming = BackupPayload(
            profiles = listOf(
                profile("p-a", "A 保留"),
                // 同名但字段不同：必须算 changed，不能因为名称相同而忽略。
                profile("p-b", "B 变更", password = "new-password"),
                profile("p-d", "D 新增"),
                // incoming 名称为空时，用 id 展示。
                profile("p-e", "", password = "new-password"),
                profile("p-f", "F 保留"),
            ),
            groups = listOf(
                group("g-a", "GA 保留"),
                group("g-b", "GB 新"),
                group("g-d", "GD 新增"),
            ),
            rules = listOf(
                rule("r-a", "example.com"),
                rule("r-c", "new.example.com"),
                rule("r-d", "added.example.com"),
            ),
            subscriptions = listOf(
                subscription("s-a", "SA 保留"),
                subscription("s-b", "SB 变更", url = "https://sub.example.com/fake-new"),
                subscription("s-d", "SD 新增"),
            ),
            settings = AppSettings(
                themeMode = ThemeMode.DARK,
                bypassCn = true,
                dns = DnsSettings(fakeIp = true),
            ),
        )

        val diff = BackupCodec.preview(current, incoming)

        assertEquals(listOf("D 新增"), diff.profilesAdded)
        assertEquals(listOf("C 删除"), diff.profilesRemoved)
        assertEquals(listOf("B 变更", "p-e"), diff.profilesChanged)
        assertEquals(2, diff.profilesUnchanged)

        assertEquals(listOf("GD 新增"), diff.groupsAdded)
        assertEquals(listOf("GC 删除"), diff.groupsRemoved)
        assertEquals(listOf("GB 新"), diff.groupsChanged)

        assertEquals(1, diff.rulesAdded)
        assertEquals(1, diff.rulesRemoved)
        assertEquals(1, diff.rulesChanged)

        assertEquals(listOf("SD 新增"), diff.subscriptionsAdded)
        assertEquals(listOf("SC 删除"), diff.subscriptionsRemoved)
        assertEquals(listOf("SB 变更"), diff.subscriptionsChanged)

        // 设置按顶层字段对比并排序；dns 内部变化计为 dns 字段变化。
        assertEquals(listOf("bypassCn", "dns", "themeMode"), diff.settingsChangedKeys)

        assertEquals(4, diff.totalAdded)
        assertEquals(4, diff.totalRemoved)
        // 2 profiles + 1 group + 1 rule + 1 subscription + 3 settings keys
        assertEquals(8, diff.totalChanged)
        assertFalse(diff.isEmpty)
    }

    @Test
    fun identicalPayloadsProduceEmptyDiff() {
        val payload = sampleBackupPayload()
        val diff = BackupCodec.preview(payload, payload)

        assertTrue(diff.isEmpty)
        assertEquals(0, diff.totalAdded)
        assertEquals(0, diff.totalRemoved)
        assertEquals(0, diff.totalChanged)
        assertEquals(payload.profiles.size, diff.profilesUnchanged)
        assertTrue(diff.profilesAdded.isEmpty())
        assertTrue(diff.profilesRemoved.isEmpty())
        assertTrue(diff.profilesChanged.isEmpty())
        assertTrue(diff.groupsAdded.isEmpty())
        assertTrue(diff.groupsRemoved.isEmpty())
        assertTrue(diff.groupsChanged.isEmpty())
        assertTrue(diff.subscriptionsAdded.isEmpty())
        assertTrue(diff.subscriptionsRemoved.isEmpty())
        assertTrue(diff.subscriptionsChanged.isEmpty())
        assertTrue(diff.settingsChangedKeys.isEmpty())
    }

    @Test
    fun sameNameWithDifferentIdIsNotMatched() {
        val current = BackupPayload(profiles = listOf(profile("old-id", "同名节点")))
        val incoming = BackupPayload(profiles = listOf(profile("new-id", "同名节点")))

        val diff = BackupCodec.preview(current, incoming)

        assertEquals(listOf("同名节点"), diff.profilesAdded)
        assertEquals(listOf("同名节点"), diff.profilesRemoved)
        assertTrue(diff.profilesChanged.isEmpty())
        assertEquals(0, diff.profilesUnchanged)
        assertEquals(1, diff.totalAdded)
        assertEquals(1, diff.totalRemoved)
        assertEquals(0, diff.totalChanged)
        assertFalse(diff.isEmpty)
    }

    @Test
    fun settingsOnlyChangeIsCounted() {
        val current = BackupPayload(settings = AppSettings())
        val incoming = BackupPayload(settings = AppSettings(themeMode = ThemeMode.DARK))

        val diff = BackupCodec.preview(current, incoming)

        assertEquals(listOf("themeMode"), diff.settingsChangedKeys)
        assertEquals(0, diff.totalAdded)
        assertEquals(0, diff.totalRemoved)
        assertEquals(1, diff.totalChanged)
        assertFalse(diff.isEmpty)
    }

    @Test
    fun removedProfileNamesCanFallBackToIds() {
        val current = BackupPayload(profiles = listOf(profile("p-old", "旧节点名")))
        val incoming = BackupPayload()

        assertEquals(
            listOf("旧节点名"),
            BackupCodec.preview(current, incoming).profilesRemoved,
        )
        assertEquals(
            listOf("p-old"),
            BackupCodec.preview(current, incoming, currentProfilesResolvedForName = false).profilesRemoved,
        )
    }

    @Test
    fun nameListsAreStableAndSortedRegardlessOfInputOrder() {
        val current = BackupPayload(
            profiles = listOf(
                profile("p-z", "Z 删除"),
                profile("p-a", "A 删除"),
                profile("p-m", "M 删除"),
            ),
            groups = listOf(group("g-b", "GB 删除"), group("g-a", "GA 删除")),
            subscriptions = listOf(subscription("s-b", "SB 删除"), subscription("s-a", "SA 删除")),
        )
        val incoming = BackupPayload(
            profiles = listOf(
                profile("p-y", "Y 新增"),
                profile("p-b", "B 新增"),
                profile("p-x", "X 新增"),
            ),
            groups = listOf(group("g-y", "GY 新增"), group("g-x", "GX 新增")),
            subscriptions = listOf(subscription("s-y", "SY 新增"), subscription("s-x", "SX 新增")),
        )

        val diff = BackupCodec.preview(current, incoming)
        assertEquals(listOf("B 新增", "X 新增", "Y 新增"), diff.profilesAdded)
        assertEquals(listOf("A 删除", "M 删除", "Z 删除"), diff.profilesRemoved)
        assertEquals(listOf("GX 新增", "GY 新增"), diff.groupsAdded)
        assertEquals(listOf("GA 删除", "GB 删除"), diff.groupsRemoved)
        assertEquals(listOf("SX 新增", "SY 新增"), diff.subscriptionsAdded)
        assertEquals(listOf("SA 删除", "SB 删除"), diff.subscriptionsRemoved)

        // 输入列表顺序变化不改变差异结果。
        val reorderedCurrent = current.copy(
            profiles = current.profiles.reversed(),
            groups = current.groups.reversed(),
            subscriptions = current.subscriptions.reversed(),
        )
        val reorderedIncoming = incoming.copy(
            profiles = incoming.profiles.reversed(),
            groups = incoming.groups.reversed(),
            subscriptions = incoming.subscriptions.reversed(),
        )
        assertEquals(diff, BackupCodec.preview(reorderedCurrent, reorderedIncoming))
    }

    // ---- helpers ----

    private fun profile(
        id: String,
        name: String,
        password: String = "fake-password",
    ): ProxyProfile = ProxyProfile(
        id = id,
        type = "shadowsocks",
        name = name,
        server = "198.51.100.1",
        port = 443,
        fields = mapOf("password" to password),
        createdAt = 1L,
        updatedAt = 2L,
    )

    private fun group(id: String, name: String): ProxyGroup = ProxyGroup(
        id = id,
        name = name,
        type = GroupType.SELECTOR,
    )

    private fun rule(id: String, value: String): RouteRule = RouteRule(
        id = id,
        type = RuleType.DOMAIN_SUFFIX,
        value = value,
        outbound = "proxy",
    )

    private fun subscription(
        id: String,
        name: String,
        url: String = "https://sub.example.com/fake-$id",
    ): Subscription = Subscription(
        id = id,
        name = name,
        url = url,
    )
}
