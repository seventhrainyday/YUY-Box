package com.yuybox.app.root

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
fun RootControlPanel() {
    val context = LocalContext.current
    val status by RootRuntime.status.collectAsState()
    var dispatchError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { RootRuntime.restore(context) }
    fun dispatch(action: String) {
        dispatchError = null
        runCatching { RootRuntime.dispatch(context, action) }.onFailure {
            dispatchError = "ROOT_SERVICE_START_FAILED：前台服务启动被系统拒绝，请保持应用在前台后重试"
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("在主页连接 / 断开", style = MaterialTheme.typography.titleSmall)
        Text("连接时自动交接现有 VPN / 守卫，并为本次 root 会话隔离 IPv6、FakeIP 与本地入站设置。原设置保留，停止后继续按原设置使用。", style = MaterialTheme.typography.bodySmall)
        Text(status.message, color = if (status.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        if (status.error != null) Text("日志与诊断中可查看失败步骤、命令、退出码与脱敏错误详情。", style = MaterialTheme.typography.bodySmall)
        if (status.mode.isNotEmpty()) Text("已应用模式：" + status.mode, style = MaterialTheme.typography.bodySmall)
        dispatchError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedButton(onClick = { dispatch(RootTproxyService.PROBE) }, enabled = !status.blocksVpn) { Text("探测系统能力") }
        if (status.blocksVpn || RootRuntime.hasResidual(context)) {
            OutlinedButton(onClick = { dispatch(RootTproxyService.STOP) }) { Text("停止并清理") }
        }
        Text("受管 IPv6 阻断。运行中修改模式、节点、名单或规则会串行重建并关闭旧连接。失败保留阻断，显式停止才解除。缺少系统能力时会明确报错。", style = MaterialTheme.typography.bodySmall)
        Text("root 会话暂不提供流量统计、自动健康切换与 VPN 规则拨测。系统 DNS 无法按调用应用 UID 区分。", style = MaterialTheme.typography.bodySmall)
    }
}
