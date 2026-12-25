package com.yuybox.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.SectionTitle
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.RuleSets
import java.util.UUID

@Composable
private fun dnsProtoLabel(protocol: DnsProtocol): String = when (protocol) {
    DnsProtocol.UDP -> tr("UDP（普通 DNS，53）", "UDP (plain DNS, 53)")
    DnsProtocol.TCP -> tr("TCP（普通 DNS，53）", "TCP (plain DNS, 53)")
    DnsProtocol.TLS -> tr("DoT（TLS，853）", "DoT (TLS, 853)")
    DnsProtocol.QUIC -> tr("DoQ（QUIC，853）", "DoQ (QUIC, 853)")
    DnsProtocol.HTTPS -> tr("DoH（HTTPS，443）", "DoH (HTTPS, 443)")
}

@Composable
private fun dnsTargetLabel(target: DnsTarget): String = when (target) {
    DnsTarget.REMOTE -> tr("远程 DNS（走代理）", "Remote DNS (via proxy)")
    DnsTarget.DIRECT -> tr("直连 DNS", "Direct DNS")
    DnsTarget.REJECT -> tr("拒绝解析", "Reject")
}

@Composable
private fun DnsServerEditor(
    title: String,
    subtitle: String,
    server: DnsServerConfig,
    onUpdate: (DnsServerConfig) -> Unit,
    forceDirectOnly: Boolean = false,
) {
    YuyCard(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        DropdownField(
            label = tr("协议", "Protocol"),
            value = server.protocol.name,
            options = DnsProtocol.values().map { it.name to dnsProtoLabel(it) },
            onSelect = { onUpdate(server.copy(protocol = DnsProtocol.valueOf(it))) },
        )
        Spacer(Modifier.height(8.dp))
        LabeledField(
            value = server.host,
            onValueChange = { onUpdate(server.copy(host = it)) },
            label = tr("服务器地址（IP 或域名）", "Server (IP or domain)"),
            hint = "1.1.1.1 / dns.example.com",
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LabeledField(
                value = if (server.port == 0) "" else server.port.toString(),
                onValueChange = { value ->
                    val port = value.filter { it.isDigit() }.take(5).toIntOrNull() ?: 0
                    onUpdate(server.copy(port = port))
                },
                label = tr("端口（留空默认）", "Port (default)"),
                keyboardType = KeyboardType.Number,
                modifier = Modifier.weight(1f),
            )
            if (server.protocol == DnsProtocol.HTTPS) {
                LabeledField(
                    value = server.path,
                    onValueChange = { onUpdate(server.copy(path = it)) },
                    label = tr("DoH 路径", "DoH path"),
                    hint = "/dns-query",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (server.protocol != DnsProtocol.UDP && server.protocol != DnsProtocol.TCP) {
            Spacer(Modifier.height(8.dp))
            LabeledField(
                value = server.serverName,
                onValueChange = { onUpdate(server.copy(serverName = it)) },
                label = tr("TLS 服务器名 SNI（可留空）", "TLS server name (optional)"),
                hint = "dns.example.com",
            )
            SwitchRow(
                title = tr("跳过 TLS 证书验证（不安全）", "Allow insecure TLS"),
                checked = server.insecure,
                onCheckedChange = { onUpdate(server.copy(insecure = it)) },
            )
        }
        if (!forceDirectOnly) {
            Spacer(Modifier.height(4.dp))
            Text(tr("解析该 DNS 请求走哪里（detour）", "Route this DNS server via"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = server.detour == DnsDetour.PROXY,
                    onClick = { onUpdate(server.copy(detour = DnsDetour.PROXY)) },
                    label = { Text(tr("当前代理节点", "Active profile")) },
                )
                FilterChip(
                    selected = server.detour == DnsDetour.DIRECT,
                    onClick = { onUpdate(server.copy(detour = DnsDetour.DIRECT)) },
                    label = { Text(tr("直连", "Direct")) },
                )
            }
        }
    }
}

@Composable
fun DnsScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    var draft by remember(ui.settings.dns) { mutableStateOf(ui.settings.dns) }
    var editingRule by remember { mutableStateOf<DnsRule?>(null) }
    var addRuleOpen by remember { mutableStateOf(false) }
    var dirty by remember { mutableStateOf(false) }
    LaunchedEffect(ui.settings.dns) { dirty = false }
    fun update(transform: (DnsSettings) -> DnsSettings) {
        draft = transform(draft)
        dirty = true
    }
    val sortedRules = remember(draft.rules) { draft.rules.sortedWith(compareBy({ it.sortOrder }, { it.id })) }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "intro") {
            InfoBanner(
                tr(
                    "这里修改的是草稿；点击「保存 DNS 设置」后生效。若正在连接，保存会触发热重载，新配置失败时旧连接保持不变。",
                    "Edits are saved together with the Save button. While connected, saving triggers a hot reload; if the new config fails, the old connection stays.",
                ),
                tone = if (dirty) BannerTone.WARN else BannerTone.INFO,
            )
        }
        item(key = "remote") {
            DnsServerEditor(
                title = tr("远程 DNS（用于代理侧解析）", "Remote DNS (proxied)"),
                subtitle = tr("默认通过当前代理节点发起 DoH 请求，避免 DNS 泄漏。", "Defaults to DoH through the active profile to avoid DNS leaks."),
                server = draft.remote,
                onUpdate = { server -> update { it.copy(remote = server) } },
            )
        }
        item(key = "direct") {
            DnsServerEditor(
                title = tr("直连 DNS（解析节点服务器域名）", "Direct DNS (bootstrap)"),
                subtitle = tr("用于解析代理服务器自身的域名，以及 DNS 规则指定的直连域名。", "Resolves proxy server domains and direct domains in DNS rules."),
                server = draft.direct,
                onUpdate = { server -> update { it.copy(direct = server) } },
            )
        }
        item(key = "policy") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("策略与缓存", "Policy & cache"), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                DropdownField(
                    label = tr("IP 策略", "IP strategy"),
                    value = draft.strategy.name,
                    options = listOf(
                        IpStrategy.PREFER_IPV4.name to tr("优先 IPv4", "Prefer IPv4"),
                        IpStrategy.PREFER_IPV6.name to tr("优先 IPv6", "Prefer IPv6"),
                        IpStrategy.IPV4_ONLY.name to tr("仅 IPv4", "IPv4 only"),
                        IpStrategy.IPV6_ONLY.name to tr("仅 IPv6", "IPv6 only"),
                    ),
                    onSelect = { value -> update { it.copy(strategy = IpStrategy.valueOf(value)) } },
                )
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("默认 DNS（未命中规则时）", "Final DNS (unmatched)"),
                    value = draft.finalTarget.name,
                    options = listOf(
                        DnsTarget.REMOTE.name to dnsTargetLabel(DnsTarget.REMOTE),
                        DnsTarget.DIRECT.name to dnsTargetLabel(DnsTarget.DIRECT),
                        DnsTarget.REJECT.name to dnsTargetLabel(DnsTarget.REJECT),
                    ),
                    onSelect = { value -> update { it.copy(finalTarget = DnsTarget.valueOf(value)) } },
                )
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("解析代理服务器域名所用的 DNS", "DNS for proxy server domains"),
                    value = draft.resolveProxyDomainsVia.name,
                    options = listOf(
                        DnsTarget.DIRECT.name to dnsTargetLabel(DnsTarget.DIRECT),
                        DnsTarget.REMOTE.name to dnsTargetLabel(DnsTarget.REMOTE),
                    ),
                    onSelect = { value -> update { it.copy(resolveProxyDomainsVia = DnsTarget.valueOf(value)) } },
                )
                Spacer(Modifier.height(6.dp))
                SwitchRow(
                    title = "FakeIP",
                    subtitle = tr("域名先返回 198.18.0.0/15 的假 IP，连接时由内核还原域名；关闭后按真实 IP 解析。", "Resolve domains to synthetic IPs and map back to domain names on connect."),
                    checked = draft.fakeIp,
                    onCheckedChange = { checked -> update { it.copy(fakeIp = checked) } },
                )
                SwitchRow(
                    title = tr("DNS 缓存", "DNS cache"),
                    subtitle = tr("缓存解析结果，减少重复查询；关闭后每次都会查询上游。", "Cache DNS replies to reduce upstream queries."),
                    checked = draft.cache,
                    onCheckedChange = { checked -> update { it.copy(cache = checked) } },
                )
                InfoBanner(
                    tr(
                        "IPv6 处于「关」时，DNS 会自动屏蔽 AAAA 查询并强制仅 IPv4（在设置页的 TUN 选项里调整 IPv6 模式）。",
                        "When IPv6 is disabled, AAAA queries are blocked and strategy is forced to IPv4-only (adjust IPv6 mode in Settings).",
                    ),
                    tone = BannerTone.INFO,
                )
            }
        }
        item(key = "rules-title") {
            SectionTitle(tr("DNS 规则（按顺序匹配域名）", "DNS rules (matched by domain)"))
        }
        if (sortedRules.isEmpty()) {
            item(key = "rules-empty") {
                Text(
                    tr("还没有 DNS 规则。例如可添加：域名后缀 cn → 直连 DNS。", "No DNS rules yet. Example: domain suffix cn → direct DNS."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(sortedRules, key = { "dns-rule-${it.id}" }) { rule ->
            val index = sortedRules.indexOf(rule)
            YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            when (rule.type) {
                                DnsRuleType.DOMAIN -> tr("域名", "Domain")
                                DnsRuleType.DOMAIN_SUFFIX -> tr("域名后缀", "Domain suffix")
                                DnsRuleType.DOMAIN_KEYWORD -> tr("域名关键词", "Domain keyword")
                                DnsRuleType.GEOSITE -> "Geosite"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(rule.value, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text("→ " + dnsTargetLabel(rule.target), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = {
                        if (index > 0) {
                            val list = sortedRules.toMutableList()
                            val item = list.removeAt(index)
                            list.add(index - 1, item)
                            draft = draft.copy(rules = list.mapIndexed { i, r -> r.copy(sortOrder = i) })
                            dirty = true
                        }
                    }, modifier = Modifier.size(36.dp)) { Icon(Icons.Rounded.ArrowUpward, contentDescription = tr("上移", "Up")) }
                    IconButton(onClick = {
                        if (index < sortedRules.lastIndex) {
                            val list = sortedRules.toMutableList()
                            val item = list.removeAt(index)
                            list.add(index + 1, item)
                            draft = draft.copy(rules = list.mapIndexed { i, r -> r.copy(sortOrder = i) })
                            dirty = true
                        }
                    }, modifier = Modifier.size(36.dp)) { Icon(Icons.Rounded.ArrowDownward, contentDescription = tr("下移", "Down")) }
                    IconButton(onClick = { editingRule = rule }, modifier = Modifier.size(36.dp)) { Icon(Icons.Rounded.Edit, contentDescription = tr("编辑 DNS 规则", "Edit")) }
                    IconButton(onClick = {
                        draft = draft.copy(rules = draft.rules.filterNot { it.id == rule.id })
                        dirty = true
                    }, modifier = Modifier.size(36.dp)) { Icon(Icons.Rounded.Delete, contentDescription = tr("删除 DNS 规则", "Delete"), tint = MaterialTheme.colorScheme.error) }
                }
            }
        }
        item(key = "rules-add") {
            OutlinedButton(onClick = { addRuleOpen = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("添加 DNS 规则", "Add DNS rule"))
            }
        }
        item(key = "save") {
            Column {
                Button(
                    onClick = {
                        val toSave = draft
                        viewModel.updateDns { toSave }
                        dirty = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (dirty) tr("保存 DNS 设置（有未保存修改）", "Save DNS settings (unsaved changes)") else tr("保存 DNS 设置", "Save DNS settings"))
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        draft = ui.settings.dns
                        dirty = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = dirty,
                ) { Text(tr("放弃未保存的修改", "Discard changes")) }
            }
        }
    }
    if (addRuleOpen || editingRule != null) {
        DnsRuleEditorDialog(
            initial = editingRule,
            onDismiss = {
                addRuleOpen = false
                editingRule = null
            },
            onSave = { rule ->
                if (editingRule == null) {
                    val newRule = rule.copy(
                        id = UUID.randomUUID().toString(),
                        sortOrder = (draft.rules.maxOfOrNull { it.sortOrder } ?: -1) + 1,
                    )
                    draft = draft.copy(rules = draft.rules + newRule)
                } else {
                    draft = draft.copy(rules = draft.rules.map { if (it.id == rule.id) rule else it })
                }
                dirty = true
                addRuleOpen = false
                editingRule = null
            },
        )
    }
}

@Composable
private fun DnsRuleEditorDialog(initial: DnsRule?, onDismiss: () -> Unit, onSave: (DnsRule) -> Unit) {
    var type by remember { mutableStateOf(initial?.type ?: DnsRuleType.DOMAIN_SUFFIX) }
    var value by remember { mutableStateOf(initial?.value ?: "") }
    var target by remember { mutableStateOf(initial?.target ?: DnsTarget.DIRECT) }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var error by remember { mutableStateOf<String?>(null) }
    val valueRequiredMsg = tr("请填写匹配值", "Value is required")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) tr("添加 DNS 规则", "Add DNS rule") else tr("编辑 DNS 规则", "Edit DNS rule")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DropdownField(
                    label = tr("匹配类型", "Match type"),
                    value = type.name,
                    options = listOf(
                        DnsRuleType.DOMAIN.name to tr("域名（完全匹配）", "Domain"),
                        DnsRuleType.DOMAIN_SUFFIX.name to tr("域名后缀", "Domain suffix"),
                        DnsRuleType.DOMAIN_KEYWORD.name to tr("域名关键词", "Domain keyword"),
                        DnsRuleType.GEOSITE.name to "Geosite",
                    ),
                    onSelect = { type = DnsRuleType.valueOf(it) },
                )
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = value,
                    onValueChange = { value = it },
                    label = tr("匹配值（多个用逗号或换行分隔）", "Value"),
                    hint = when (type) {
                        DnsRuleType.GEOSITE -> RuleSets.popularGeosite.take(5).joinToString(", ")
                        else -> "example.com 或 cn"
                    },
                    singleLine = false,
                )
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("解析方式", "Resolve via"),
                    value = target.name,
                    options = DnsTarget.values().map { it.name to dnsTargetLabel(it) },
                    onSelect = { target = DnsTarget.valueOf(it) },
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(tr("启用", "Enabled"), checked = enabled, onCheckedChange = { enabled = it })
                InfoBanner(
                    tr(
                        "Geosite 规则集需要已缓存的本地 .srs；未缓存时该规则会被跳过并给出警告，不影响其他规则。",
                        "Geosite rule-sets must be cached locally; missing sets are skipped with a warning.",
                    ),
                    tone = BannerTone.INFO,
                )
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (value.isBlank()) {
                    error = valueRequiredMsg
                    return@TextButton
                }
                onSave(
                    (initial ?: DnsRule(id = "", type = type, value = value)).copy(
                        type = type,
                        value = value.trim(),
                        target = target,
                        enabled = enabled,
                    ),
                )
            }) { Text(tr("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}
