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
        Text("root TPROXY · sing-box 阶段一", style = MaterialTheme.typography.titleMedium)
        Text("默认关闭。先停止 VPN/守卫，选择「仅代理」，关闭 IPv6、FakeIP 和本地 SOCKS/HTTP，再显式启动。按应用名单与路由规则沿用当前设置。", style = MaterialTheme.typography.bodySmall)
        Text(status.message, color = if (status.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        if (status.mode.isNotEmpty()) Text("已应用模式：" + status.mode, style = MaterialTheme.typography.bodySmall)
        dispatchError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = { dispatch(RootTproxyService.PROBE) }, enabled = status.phase != RootPhase.RUNNING) { Text("探测权限") }
            Button(onClick = { dispatch(RootTproxyService.START) }) { Text("启动 / 应用") }
        }
        OutlinedButton(onClick = { dispatch(RootTproxyService.STOP) }) { Text("停止 / 清理残留") }
        Text("IPv4 TCP/UDP；受管 IPv6 阻断。运行中编辑节点、名单、规则或 GLOBAL/RULE/DIRECT 会串行重建，旧连接会关闭；失败后请点「启动 / 应用」重试。失败保留阻断，显式停止才解除。", style = MaterialTheme.typography.bodySmall)
        Text("本阶段无 root 流量遥测、自动健康切换或现有 VPN 拨测；设备数据面待验。系统 DNS 无法按调用应用 UID 区分；名单外系统 DNS 沿用系统网络。", style = MaterialTheme.typography.bodySmall)
    }
}
