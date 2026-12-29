package com.yuybox.app.service

import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YuyNotificationsTest {
    @Test
    fun statusNotificationRedactsCredentialsFromProfileAndGroupNames() {
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "Fixture node password=fixture-node-secret",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(),
            startedAt = 1_000L,
            now = 2_000L,
            isChinese = true,
            groupName = "Fixture group access_token=fixture-group-secret",
        )
        assertTrue(content.displayTitle.contains("Fixture node"))
        assertTrue(content.displayTitle.contains("Fixture group"))
        assertFalse(content.displayTitle.contains("fixture-node-secret"))
        assertFalse(content.displayTitle.contains("fixture-group-secret"))
    }

    @Test
    fun speedAndBytesFormatting() {
        assertEquals("0 B/s", YuyNotifications.formatSpeed(0))
        assertEquals("999 B/s", YuyNotifications.formatSpeed(999))
        assertEquals("1.0 KB/s", YuyNotifications.formatSpeed(1024))
        assertEquals("1.5 MB/s", YuyNotifications.formatSpeed(1024L * 1024L + 512L * 1024L))
        assertEquals("0 B", YuyNotifications.formatBytes(0))
        assertEquals("1.0 KB", YuyNotifications.formatBytes(1024))
        assertEquals("1.5 MB", YuyNotifications.formatBytes(1024L * 1024L + 512L * 1024L))
        assertEquals("2.00 GB", YuyNotifications.formatBytes(2L * 1024L * 1024L * 1024L))
        assertEquals("01:05", YuyNotifications.formatDuration(65000))
        assertEquals("1:01:05", YuyNotifications.formatDuration(3665000))
    }

    @Test
    fun connectedNotificationShowsNodeSpeedTotalsMetaAndChronometer() {
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(
                uplinkBps = 2048,
                downlinkBps = 4096,
                uploadTotal = 1024L * 1024L,
                downloadTotal = 5L * 1024L * 1024L,
            ),
            startedAt = 10_000L,
            now = 75_000L,
            isChinese = true,
            elapsedRealtimeMs = 500_000L,
        )
        assertEquals("日本大阪", content.title)
        assertEquals("↑ 2.0 KB/s  ↓ 4.0 KB/s", content.contentText)
        assertTrue(content.bigText.lines().size >= 3)
        assertTrue(content.bigText.contains("会话总量 ↑ 1.0 MB ↓ 5.0 MB"))
        assertTrue(content.bigText.contains("sing-box · 规则 · 绕过大陆开 · 时长 01:05"))
        assertTrue(content.showChronometer)
        assertEquals(10_000L, content.whenMs)
        assertEquals(435_000L, content.chronometerBaseMs)
        assertFalse(content.isFailed)
        // 拆分不可用：折叠只显示一行显式总速度，不冒充代理。
        assertEquals(listOf("总速度 ↑ 2.0 KB/s  ↓ 4.0 KB/s"), content.collapsedLines)
        assertEquals(listOf("会话总量 ↑ 1.0 MB ↓ 5.0 MB"), content.totalLines)
        assertEquals("sing-box · 规则 · 绕过大陆开", content.metaPrefix)
        assertEquals("时长 01:05", content.durationLabel)
        assertEquals("时长 %s", content.chronometerFormat)
        assertFalse(content.collapsedLines.joinToString("\n").contains("代理"))
    }

    @Test
    fun groupNamePrefixesTitleOnlyWhenDistinctFromNode() {
        val grouped = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(
                uplinkBps = 2048,
                downlinkBps = 4096,
                uploadTotal = 1024L * 1024L,
                downloadTotal = 5L * 1024L * 1024L,
            ),
            startedAt = 10_000L,
            now = 75_000L,
            isChinese = true,
            elapsedRealtimeMs = 500_000L,
            groupName = " 节点分组 ",
        )
        // title 仍是节点名，通知渲染标题才拼「[分组] 节点名」。
        assertEquals("日本大阪", grouped.title)
        assertEquals("节点分组", grouped.groupName)
        assertEquals("[节点分组] 日本大阪", grouped.displayTitle)
        // 折叠仍只有速度行（拆分不可用时一行总速度），标题行由布局承担。
        assertEquals(listOf("总速度 ↑ 2.0 KB/s  ↓ 4.0 KB/s"), grouped.collapsedLines)

        val noGroup = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(),
            startedAt = 10_000L,
            now = 20_000L,
            isChinese = true,
            groupName = "   ",
        )
        assertEquals("", noGroup.groupName)
        assertEquals("日本大阪", noGroup.displayTitle)

        val groupIsNode = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "节点分组",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(),
            startedAt = 10_000L,
            now = 20_000L,
            isChinese = true,
            groupName = "节点分组",
        )
        assertEquals("组名与节点名相同不重复拼接", "节点分组", groupIsNode.displayTitle)
    }

    @Test
    fun splitTrafficWithGroupKeepsTwoCollapsedLinesAndGroupTitle() {
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "日本大阪",
            engine = KernelEngine.XRAY,
            routeMode = RouteMode.GLOBAL,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(uplinkBps = 4096, downlinkBps = 8192, available = true),
            startedAt = 10_000L,
            now = 20_000L,
            isChinese = true,
            split = TrafficSplit(
                available = true,
                directKnown = true,
                proxyKnown = true,
                proxyUpBps = 2048,
                proxyDownBps = 4096,
                directUpBps = 2048,
                directDownBps = 4096,
            ),
            groupName = "机场 A",
        )
        assertEquals("[机场 A] 日本大阪", content.displayTitle)
        assertEquals(
            listOf("代理 ↑ 2.0 KB/s  ↓ 4.0 KB/s", "直连 ↑ 2.0 KB/s  ↓ 4.0 KB/s"),
            content.collapsedLines,
        )
    }

    @Test
    fun startingAndFailedAndEmptyNodeCoverage() {
        val traffic = TrafficStats()
        val starting = YuyNotifications.buildStatusContent(
            ConnectionStatus.STARTING, "", KernelEngine.XRAY, RouteMode.GLOBAL, false, null,
            traffic, 0L, 1000L, true,
        )
        assertEquals("YUY-Box", starting.title)
        assertTrue(starting.contentText.startsWith("正在启动 · "))
        assertFalse(starting.showChronometer)
        assertEquals(starting.contentText, starting.collapsedLines.first())
        assertTrue(starting.collapsedLines[1].startsWith("总速度 "))
        assertEquals("时长 00:00", starting.durationLabel)
        assertTrue(starting.metaPrefix.startsWith("Xray · 全局 · 绕过大陆关"))
        assertNull(starting.chronometerFormat)

        val failed = YuyNotifications.buildStatusContent(
            ConnectionStatus.FAILED, "日本大阪", KernelEngine.MIHOMO, RouteMode.DIRECT, false,
            "TUN 参数已变化，请断开后重新连接", traffic, 0L, 1000L, true,
        )
        assertEquals("日本大阪", failed.title)
        assertTrue(failed.contentText.contains("TUN 参数已变化"))
        assertTrue(failed.isFailed)
        assertTrue(failed.collapsedLines.single().startsWith("启动失败："))
        assertEquals("节点：日本大阪", failed.nodeLabel)
        assertEquals("失败：TUN 参数已变化，请断开后重新连接", failed.errorLine)
        assertTrue(failed.bigText.contains("失败：TUN 参数已变化"))
        assertFalse(failed.showChronometer)
        assertNull(failed.chronometerFormat)
    }

    @Test
    fun splitTrafficNotificationShowsProxyAndDirectLinesAndTotals() {
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "日本大阪",
            engine = KernelEngine.XRAY,
            routeMode = RouteMode.GLOBAL,
            bypassCn = true,
            error = "切换模式失败（direct）：配置校验失败",
            traffic = TrafficStats(
                uplinkBps = 4096,
                downlinkBps = 8192,
                uploadTotal = 3L * 1024L * 1024L,
                downloadTotal = 9L * 1024L * 1024L,
                available = true,
            ),
            startedAt = 10_000L,
            now = 20_000L,
            isChinese = true,
            split = TrafficSplit(
                available = true,
                directKnown = true,
                proxyKnown = true,
                proxyUpBps = 2048,
                proxyDownBps = 4096,
                directUpBps = 2048,
                directDownBps = 4096,
                proxyUploadTotal = 2L * 1024L * 1024L,
                proxyDownloadTotal = 6L * 1024L * 1024L,
                directUploadTotal = 1L * 1024L * 1024L,
                directDownloadTotal = 3L * 1024L * 1024L,
            ),
        )
        val lines = content.bigText.lines()
        assertTrue("第一行应为代理速度: ${lines}", lines[0].startsWith("代理 ↑ 2.0 KB/s"))
        assertTrue("第二行应为直连速度: ${lines}", lines[1].startsWith("直连 ↑ 2.0 KB/s"))
        assertTrue("应显示代理总量: ${content.bigText}", content.bigText.contains("代理总量 ↑ 2.0 MB ↓ 6.0 MB"))
        assertTrue("应显示直连总量: ${content.bigText}", content.bigText.contains("直连总量 ↑ 1.0 MB ↓ 3.0 MB"))
        assertTrue("切模式失败原因应进 contentText: ${content.contentText}", content.contentText.contains("切换模式失败"))
        // 折叠视图两行：代理速度 / 直连速度。
        assertEquals(
            listOf("代理 ↑ 2.0 KB/s  ↓ 4.0 KB/s", "直连 ↑ 2.0 KB/s  ↓ 4.0 KB/s"),
            content.collapsedLines,
        )
        // 展开视图：代理/直连总量 + meta（时长走 Chronometer）+ 失败原因。
        assertEquals(
            listOf("代理总量 ↑ 2.0 MB ↓ 6.0 MB", "直连总量 ↑ 1.0 MB ↓ 3.0 MB"),
            content.totalLines,
        )
        assertEquals("Xray · 全局 · 绕过大陆开", content.metaPrefix)
        assertEquals("时长 %s", content.chronometerFormat)
        assertEquals("时长 00:10", content.durationLabel)
        assertEquals("失败：切换模式失败（direct）：配置校验失败", content.errorLine)
        assertTrue(content.contentText.startsWith("代理 ↑ 2.0 KB/s"))
        assertTrue(content.contentText.contains("失败：切换模式失败"))
    }

    @Test
    fun splitUnavailableFallsBackToTotalSpeedWhenDirectDataMissing() {
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = false,
            error = null,
            traffic = TrafficStats(
                uplinkBps = 2048,
                downlinkBps = 4096,
                uploadTotal = 1024L * 1024L,
                downloadTotal = 5L * 1024L * 1024L,
                available = true,
            ),
            startedAt = 10_000L,
            now = 20_000L,
            isChinese = true,
            split = TrafficSplit(
                available = false,
                directKnown = false,
                proxyKnown = true,
                proxyUpBps = 2048,
                proxyDownBps = 4096,
                proxyUploadTotal = 1024L * 1024L,
                proxyDownloadTotal = 5L * 1024L * 1024L,
            ),
        )
        assertEquals("↑ 2.0 KB/s  ↓ 4.0 KB/s", content.contentText)
        assertFalse("缺 direct 数据时不能显示代理拆分: ${content.bigText}", content.bigText.contains("代理"))
        assertFalse("缺 direct 数据时不能显示直连拆分: ${content.bigText}", content.bigText.contains("直连"))
        assertTrue("应回退显示会话总量: ${content.bigText}", content.bigText.contains("会话总量 ↑ 1.0 MB ↓ 5.0 MB"))
        assertEquals(listOf("总速度 ↑ 2.0 KB/s  ↓ 4.0 KB/s"), content.collapsedLines)
        assertEquals(listOf("会话总量 ↑ 1.0 MB ↓ 5.0 MB"), content.totalLines)
        val collapsed = content.collapsedLines.joinToString("\n")
        assertFalse("折叠视图不能冒充代理: $collapsed", collapsed.contains("代理"))
        assertFalse("折叠视图不能冒充直连: $collapsed", collapsed.contains("直连"))
    }

    @Test
    fun englishStartedNotificationUsesEnglishLabelsAndDurationFormat() {
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STARTED,
            profileName = "Tokyo",
            engine = KernelEngine.XRAY,
            routeMode = RouteMode.GLOBAL,
            bypassCn = true,
            error = "reload failed",
            traffic = TrafficStats(
                uplinkBps = 1024,
                downlinkBps = 2048,
                uploadTotal = 1024L,
                downloadTotal = 2048L,
                available = true,
            ),
            startedAt = 5_000L,
            now = 15_000L,
            isChinese = false,
            split = TrafficSplit(
                available = true,
                directKnown = true,
                proxyKnown = true,
                proxyUpBps = 1024,
                proxyDownBps = 2048,
                directUpBps = 512,
                directDownBps = 1024,
                proxyUploadTotal = 1024L,
                proxyDownloadTotal = 2048L,
                directUploadTotal = 512L,
                directDownloadTotal = 1024L,
            ),
        )
        assertEquals(listOf("Proxy ↑ 1.0 KB/s  ↓ 2.0 KB/s", "Direct ↑ 512 B/s  ↓ 1.0 KB/s"), content.collapsedLines)
        assertEquals(listOf("Proxy total ↑ 1.0 KB ↓ 2.0 KB", "Direct total ↑ 512 B ↓ 1.0 KB"), content.totalLines)
        assertEquals("Xray · Global · Bypass CN on", content.metaPrefix)
        assertEquals("Duration %s", content.chronometerFormat)
        assertEquals("Duration 00:10", content.durationLabel)
        assertEquals("Error: reload failed", content.errorLine)
        assertTrue(content.contentText.contains("Error: reload failed"))
    }

    @Test
    fun guardBlockedFailureKeepsGuardWordingAndFailureContentText() {
        val guardMessage = "内核切换中：旧连接已被守卫 VPN 接管，网络暂时阻断以防直连；请重试连接或手动停止代理"
        val content = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.FAILED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = guardMessage,
            traffic = TrafficStats(),
            startedAt = 0L,
            now = 1_000L,
            isChinese = true,
        )
        assertTrue(content.isFailed)
        assertEquals("日本大阪", content.title)
        assertEquals("启动失败：$guardMessage", content.contentText)
        assertEquals(content.contentText, content.collapsedLines.single())
        assertEquals("失败：$guardMessage", content.errorLine)
        assertEquals("节点：日本大阪", content.nodeLabel)
        assertTrue(content.bigText.contains("守卫 VPN"))
        assertTrue(content.totalLines.isEmpty())
        assertFalse(content.showChronometer)
    }

    @Test
    fun stoppedNotificationHasNoNodeMetaAndPublicVersionIsRedacted() {
        val stopped = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.STOPPED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = null,
            traffic = TrafficStats(),
            startedAt = 0L,
            now = 1_000L,
            isChinese = true,
        )
        assertEquals(listOf("未连接"), stopped.collapsedLines)
        assertTrue(stopped.totalLines.isEmpty())
        assertEquals("", stopped.metaPrefix)
        assertTrue(stopped.bigText == "未连接")

        val publicZh = YuyNotifications.publicStatusText(true)
        val publicEn = YuyNotifications.publicStatusText(false)
        assertEquals("状态已隐藏（解锁查看）", publicZh)
        assertEquals("Status hidden until unlocked", publicEn)
        for (text in listOf(publicZh, publicEn)) {
            assertFalse(text.contains("日本"))
            assertFalse(text.contains("KB/s"))
            assertFalse(text.contains("↑"))
        }
        assertEquals("YUY-Box", YuyNotifications.PUBLIC_TITLE)
    }

    @Test
    fun deliverHealthAlertRetriesOnceOnFailureAndReportsAttempts() = runBlocking {
        // 首次失败 -> 延迟重试一次成功：attempts=2，posted=true。
        var retryCalls = 0
        val retried = YuyNotifications.deliverHealthAlert(
            post = {
                retryCalls += 1
                retryCalls == 2
            },
            retryDelayMs = 1L,
        )
        assertEquals(YuyNotifications.HealthAlertDelivery(posted = true, attempts = 2), retried)
        assertEquals(2, retryCalls)

        // 首次成功：不重试，attempts=1。
        var firstCalls = 0
        val first = YuyNotifications.deliverHealthAlert(
            post = {
                firstCalls += 1
                true
            },
            retryDelayMs = 1L,
        )
        assertEquals(YuyNotifications.HealthAlertDelivery(posted = true, attempts = 1), first)
        assertEquals(1, firstCalls)

        // 两次都失败：返回 posted=false 由调用方记录 WARN，不静默、不无限重试。
        var failingCalls = 0
        val failed = YuyNotifications.deliverHealthAlert(
            post = {
                failingCalls += 1
                false
            },
            retryDelayMs = 1L,
        )
        assertEquals(YuyNotifications.HealthAlertDelivery(posted = false, attempts = 2), failed)
        assertEquals(2, failingCalls)
    }

    @Test
    fun deliverHealthAlertFallsBackToInAppBannerWhenNotificationsDisabled() = runBlocking {
        // 1.0.16 #34：通知权限关闭/渠道禁用时不得重试、不得返回 posted=true；
        // 返回 fallback=IN_APP_BANNER，由调用方写 ServiceState.healthAlertBanner 显示应用内横幅。
        var calls = 0
        val delivery = YuyNotifications.deliverHealthAlert(
            post = {
                calls += 1
                true
            },
            retryDelayMs = 1L,
            notificationsEnabled = { false },
        )
        assertEquals(
            YuyNotifications.HealthAlertDelivery(
                posted = false,
                attempts = 0,
                fallback = YuyNotifications.HealthAlertFallback.IN_APP_BANNER,
            ),
            delivery,
        )
        assertEquals("通知权限关闭时不应调用 post", 0, calls)

        // 权限正常时行为不变：走 post，fallback=NONE。
        val normal = YuyNotifications.deliverHealthAlert(
            post = { true },
            retryDelayMs = 1L,
            notificationsEnabled = { true },
        )
        assertEquals(YuyNotifications.HealthAlertDelivery(posted = true, attempts = 1), normal)
    }

    @Test
    fun healthAlertBannerTextContainsTitleAndMessage() {
        val zh = YuyNotifications.healthAlertBannerText("节点健康检查（自动切换）", "已切换到节点 B", true)
        assertTrue(zh.contains("节点健康检查（自动切换）"))
        assertTrue(zh.contains("已切换到节点 B"))
        val en = YuyNotifications.healthAlertBannerText("Node health check", "Switched to node B", false)
        assertTrue(en.contains("Node health check: Switched to node B"))
    }

    // ===================== 1.0.16 #33 通知文案/投递前检查/ID 覆盖 =====================

    @Test
    fun failureNotificationContentIsLocalizedAndSanitized() {
        val zh = YuyNotifications.buildFailureNotificationContent("引擎启动失败：配置校验失败", isChinese = true)
        assertTrue(zh.title.contains("连接失败"))
        assertEquals("引擎启动失败：配置校验失败", zh.text)
        assertEquals("重试连接", zh.retryLabel)
        assertEquals("连接失败（解锁查看详情）", zh.publicText)
        // 锁屏脱敏文案不含节点/详情。
        assertFalse(zh.publicText.contains("配置校验失败"))

        val en = YuyNotifications.buildFailureNotificationContent("engine start failed", isChinese = false)
        assertTrue(en.title.contains("connection failed"))
        assertEquals("Retry connection", en.retryLabel)
        assertEquals("Connection failed (unlock for details)", en.publicText)

        // 空消息也给可读兜底，不出现空白通知。
        val blank = YuyNotifications.buildFailureNotificationContent("   ", isChinese = true)
        assertTrue(blank.text.isNotBlank())
        // 超长消息截断（不把整段日志塞进通知）；用带空格的文本避免被长串脱敏规则整体替换。
        val long = YuyNotifications.buildFailureNotificationContent("x ".repeat(600), isChinese = true)
        assertTrue("超长消息必须截断到 800 字符以内: ${long.text.length}", long.text.length <= 800)
        // 单个 64+ 字符长串按凭据兜底规则整体打码（不得原样进入通知）。
        val blob = YuyNotifications.buildFailureNotificationContent("token " + "a".repeat(200), isChinese = true)
        assertFalse("长串凭据不得原样进入通知: ${blob.text}", blob.text.contains("a".repeat(200)))
    }

    @Test
    fun alertDeliveryBlockerChecksPermissionAndChannelBeforePosting() {
        assertEquals(
            YuyNotifications.AlertDeliveryBlocker.NOTIFICATIONS_DISABLED,
            YuyNotifications.alertDeliveryBlocker(
                notificationsEnabled = false, channelExists = true, channelImportance = 3,
            ),
        )
        assertEquals(
            YuyNotifications.AlertDeliveryBlocker.CHANNEL_BLOCKED,
            YuyNotifications.alertDeliveryBlocker(
                notificationsEnabled = true, channelExists = true,
                channelImportance = android.app.NotificationManager.IMPORTANCE_NONE,
            ),
        )
        // 渠道尚未创建不算阻断（post 失败仍会返回 false 由调用方 WARN/横幅兜底）。
        assertEquals(
            YuyNotifications.AlertDeliveryBlocker.NONE,
            YuyNotifications.alertDeliveryBlocker(
                notificationsEnabled = true, channelExists = false, channelImportance = 0,
            ),
        )
        assertEquals(
            YuyNotifications.AlertDeliveryBlocker.NONE,
            YuyNotifications.alertDeliveryBlocker(
                notificationsEnabled = true, channelExists = true, channelImportance = 3,
            ),
        )
        // 被阻断时有可读原因（写 WARN 日志，不静默）；NONE 无原因。
        assertNull(YuyNotifications.alertBlockerReason(YuyNotifications.AlertDeliveryBlocker.NONE, true))
        assertTrue(
            YuyNotifications.alertBlockerReason(YuyNotifications.AlertDeliveryBlocker.NOTIFICATIONS_DISABLED, true)!!
                .contains("通知权限"),
        )
        assertTrue(
            YuyNotifications.alertBlockerReason(YuyNotifications.AlertDeliveryBlocker.CHANNEL_BLOCKED, false)!!
                .contains(YuyNotifications.CHANNEL_MISC),
        )
    }

    @Test
    fun healthAlertUsesFixedIdSoNewAlertsOverwritePrevious() {
        // 同 ID 覆盖：健康提示固定 ID（与常驻状态通知/失败通知互不覆盖）。
        assertEquals(YuyNotifications.NOTIFICATION_ID + 2, YuyNotifications.HEALTH_ALERT_NOTIFICATION_ID)
        assertTrue(YuyNotifications.HEALTH_ALERT_NOTIFICATION_ID != YuyNotifications.NOTIFICATION_ID)
        assertTrue(YuyNotifications.HEALTH_ALERT_NOTIFICATION_ID != YuyNotifications.NOTIFICATION_ID + 1)
    }

    // ===================== 1.0.16 第三轮：内核错误原文出口脱敏 =====================

    @Test
    fun statusNotificationRedactsKernelErrorCredentials() {
        val secret = "password=super-secret-pass"
        val failed = YuyNotifications.buildStatusContent(
            status = ConnectionStatus.FAILED,
            profileName = "日本大阪",
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            bypassCn = true,
            error = "kernel error: $secret token=abc123456789",
            traffic = TrafficStats(),
            startedAt = 0L,
            now = 1_000L,
            isChinese = true,
        )
        assertFalse("常驻通知不得原样展示内核错误里的凭据: ${failed.contentText}", failed.contentText.contains("super-secret-pass"))
        assertFalse(failed.bigText.contains("super-secret-pass"))
        assertFalse(failed.bigText.contains("abc123456789"))
        assertTrue("仍应保留可读的错误信息", failed.contentText.contains("启动失败"))
    }

    @Test
    fun failureNotificationRedactsKernelErrorCredentials() {
        val zh = YuyNotifications.buildFailureNotificationContent(
            "内核校验失败：Authorization: Bearer abcdef123456 password=super-secret-pass",
            isChinese = true,
        )
        assertFalse("失败通知正文不得原样展示凭据: ${zh.text}", zh.text.contains("super-secret-pass"))
        assertFalse(zh.text.contains("abcdef123456"))
        assertTrue(zh.text.isNotBlank())
    }
}
