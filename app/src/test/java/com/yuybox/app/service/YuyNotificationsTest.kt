package com.yuybox.app.service

import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YuyNotificationsTest {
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
        )
        assertEquals("日本大阪", content.title)
        assertEquals("↑ 2.0 KB/s  ↓ 4.0 KB/s", content.contentText)
        assertTrue(content.bigText.lines().size >= 3)
        assertTrue(content.bigText.contains("会话总量 ↑ 1.0 MB ↓ 5.0 MB"))
        assertTrue(content.bigText.contains("sing-box · 规则 · 绕过大陆开 · 时长 01:05"))
        assertTrue(content.showChronometer)
        assertEquals(10_000L, content.whenMs)
        assertFalse(content.isFailed)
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

        val failed = YuyNotifications.buildStatusContent(
            ConnectionStatus.FAILED, "日本大阪", KernelEngine.MIHOMO, RouteMode.DIRECT, false,
            "TUN 参数已变化，请断开后重新连接", traffic, 0L, 1000L, true,
        )
        assertEquals("日本大阪", failed.title)
        assertTrue(failed.contentText.contains("TUN 参数已变化"))
        assertTrue(failed.isFailed)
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
    }
}
