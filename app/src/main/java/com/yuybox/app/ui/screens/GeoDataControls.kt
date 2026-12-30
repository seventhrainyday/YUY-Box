package com.yuybox.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.yuybox.app.system.geoMirrorOrigin
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.GeoDataMode

@Composable
internal fun GeoDataModePicker(mode: GeoDataMode, busy: Boolean, onSelect: (GeoDataMode) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("更新通道", "Download route"), style = MaterialTheme.typography.titleSmall)
        GlassCapsule(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
            Row(Modifier.fillMaxWidth().selectableGroup().padding(4.dp)) {
                for (item in GeoDataMode.entries) {
                    val label = when (item) {
                        GeoDataMode.AUTO -> tr("自动", "Auto")
                        GeoDataMode.PROXY -> tr("强制代理", "Proxy only")
                        GeoDataMode.DIRECT -> tr("强制直连", "Direct only")
                    }
                    NeonSegment(label, item == mode, Modifier.weight(1f).testTag("geo-mode-${item.name}"), enabled = !busy) {
                        if (item != mode) onSelect(item)
                    }
                }
            }
        }
        Text(when (mode) {
            GeoDataMode.AUTO -> tr("跟随系统网络和其他 VPN。网络失败时，若 YUY-Box 已连接且本地入站可用，会经代理重试。",
                "Uses the system network, including other VPNs. On network failure, retries via YUY-Box if its local inbound is active.")
            GeoDataMode.PROXY -> tr("只经 YUY-Box 代理。请先开启本地 SOCKS/HTTP 入站，使用规则或全局模式连接。",
                "Only via YUY-Box. Enable the local SOCKS/HTTP inbound and connect in Rule or Global mode.")
            GeoDataMode.DIRECT -> tr("仅此下载绕过 VPN 和系统代理，使用底层网络。失败时不会切换通道。",
                "Bypasses VPNs and system proxies for this download only. No fallback.")
        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun GeoDataMirrorEditor(saved: String, busy: Boolean, onSave: (String) -> Unit) {
    var editing by remember(saved) { mutableStateOf(false) }
    var draft by remember(saved) { mutableStateOf(saved) }
    val origin = remember(draft) { geoMirrorOrigin(draft) }
    if (!editing) {
        TextButton(onClick = { draft = saved; editing = true }, enabled = !busy,
            modifier = Modifier.testTag("geo-mirror-edit")) {
            Text(when {
                saved.isBlank() -> tr("备用镜像 · 未设置", "Fallback mirror · Off")
                geoMirrorOrigin(saved) == null -> tr("备用镜像 · 地址无效", "Fallback mirror · Invalid")
                else -> tr("备用镜像 · 已设置", "Fallback mirror · On")
            })
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
        LabeledField(draft, { draft = it }, tr("备用镜像地址", "Fallback mirror origin"),
            Modifier.testTag("geo-mirror-address"), hint = "https://mirror.example", enabled = !busy,
            keyboardType = KeyboardType.Uri)
        Text(if (origin == null) tr("请只填 HTTPS 域名，不含路径、端口或账号。", "Enter an HTTPS origin without a path, port or credentials.")
            else tr("支持 ghproxy 格式。官方文件下载失败时才使用镜像，SHA-256 始终由官方提供。清空并保存可关闭。",
                "Use a ghproxy-style mirror for failed file downloads only. SHA-256 always comes from the official source. Clear and save to turn off."),
            style = MaterialTheme.typography.bodySmall, color = if (origin == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { editing = false }) { Text(tr("取消", "Cancel")) }
            TextButton(onClick = { if (origin != null) onSave(origin) }, enabled = !busy && origin != null && origin != saved,
                modifier = Modifier.testTag("geo-mirror-save")) { Text(tr("保存", "Save")) }
        }
    }
}
