package com.yuybox.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yuybox.app.test.RouteProbeLevel
import com.yuybox.app.test.RouteProbeSample
import com.yuybox.app.ui.components.AppIcon
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.AppRuleLogic
import com.yuybox.app.ui.state.CheckKind
import com.yuybox.app.ui.state.InstalledApp
import com.yuybox.app.ui.state.PROBE_IP_SCOPE
import com.yuybox.app.ui.state.PROBE_SCOPE
import com.yuybox.app.ui.state.RouteCheck
import com.yuybox.app.ui.state.RouteFix
import com.yuybox.app.ui.state.RouteReport
import com.yuybox.app.ui.state.RouteSimulation
import com.yuybox.app.ui.state.RouteTestMode
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.routingSnapshot
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.RoutingDiagnostics
import com.yuybox.core.config.RoutingMatch
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class RouteTestRequest(val mode: RouteTestMode) {
    val live = mode == RouteTestMode.SELF_CHECK
}

/** The form, application picker and report replace the list inside the same navigation scaffold.
 * Keep pasted targets, package names and live results in memory only. */
@Composable
internal fun RoutingDiagnosticsScreen(
    ui: UiState,
    apps: List<InstalledApp>?,
    appsLoadFailed: Boolean,
    modifier: Modifier,
    onRetryApps: () -> Unit,
    onTest: suspend (List<String>, String?, RouteTestMode) -> RouteReport,
    onDismiss: () -> Unit,
    onFix: (RouteFix, Int?) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    var selectedApp by remember { mutableStateOf<InstalledApp?>(null) }
    var picking by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<RouteTestRequest?>(null) }
    var report by remember { mutableStateOf<RouteReport?>(null) }
    var snapshot by remember { mutableStateOf<UiState?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val failed = tr("测试未完成，请核对规则与数据后重试", "Test incomplete. Review rules and data, then retry.")
    val tooMany = tr("每次最多测试 100 个不同目标，请分批输入", "Enter up to 100 distinct targets per test.")
    val missing = tr("请输入域名或 IP，或选择一个应用", "Enter a domain or IP, or choose an app.")
    val current = report
    val running = request
    fun back() {
        when {
            picking -> picking = false
            running != null -> request = null
            current != null -> { report = null; snapshot = null }
            else -> onDismiss()
        }
    }
    BackHandler { back() }
    if (running != null) {
        LaunchedEffect(running) {
            focus.clearFocus()
            error = null
            try {
                // The live path receives neither pasted targets nor the optional application.
                val pkg = if (running.live) null else selectedApp?.packageName
                val targets = if (running.live) emptyList() else withContext(Dispatchers.Default) {
                    if (input.isBlank() && pkg != null) listOf("") else RoutingDiagnostics.targets(input)
                }
                if (request !== running) return@LaunchedEffect
                when {
                    targets.size > 100 -> error = tooMany
                    !running.live && targets.isEmpty() -> error = missing
                    else -> {
                        val result = onTest(targets, pkg, running.mode)
                        ensureActive()
                        if (request === running) {
                            snapshot = ui
                            report = result
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (request === running) error = failed
            } finally {
                if (request === running) request = null
            }
        }
    }
    Box(modifier.imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    picking -> tr("选择应用", "Choose app")
                    current != null -> tr("测试结果", "Results")
                    else -> tr("分流规则测试", "Test routing rules")
                }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (picking || current != null || running != null) {
                    TextButton(onClick = { back() }, modifier = Modifier.testTag("route-test-back")) {
                        Text(if (running != null) tr("取消", "Cancel") else tr("返回", "Back"))
                    }
                } else {
                    GlassCapsule {
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("route-test-close")) {
                            Icon(YuyIcons.Close, tr("关闭", "Close"))
                        }
                    }
                }
            }
            when {
                picking -> RouteTestAppPicker(apps, appsLoadFailed, onRetryApps) {
                    selectedApp = it
                    picking = false
                }
                running != null -> YuyCard {
                    Text(if (running.live) tr("正在检查规则、出站与连通性…", "Checking rules, outbounds and connectivity…")
                        else if (running.mode == RouteTestMode.SYSTEM_DNS) tr("正在查询系统 DNS 并模拟三核匹配…", "Resolving with system DNS and comparing engines…")
                        else tr("正在读取本地规则并模拟三核匹配…", "Reading local rules and comparing engines…"))
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                current != null -> {
                    val stale = snapshot?.let {
                        it.settings != ui.settings || it.routingSnapshot() != ui.routingSnapshot() ||
                            it.geodataRevision != ui.geodataRevision
                    } != false
                    RouteReportList(current, snapshot ?: ui, selectedApp, stale, onFix)
                }
                else -> LazyColumn(Modifier.testTag("route-test-form"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    error?.let { item { InfoBanner(it, tone = BannerTone.WARN) } }
                    item {
                        YuyCard {
                            Text(tr("手动模拟", "Manual simulation"), style = MaterialTheme.typography.titleMedium)
                            Text(tr("按 TCP 443 和 TLS 离线模拟。可单选应用，也可同时指定目标。需要 DNS 解析的条件会标为未确定。",
                                "Simulate TLS on TCP port 443 offline. Choose an app, supply targets, or both. Conditions requiring DNS remain unverified."),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = input, onValueChange = { input = it; error = null },
                                label = { Text(tr("域名或 IP", "Domains or IPs")) },
                                placeholder = { Text("youtube.com") },
                                supportingText = { Text(tr("可批量粘贴，用换行或逗号分隔，最多 100 个",
                                    "Paste up to 100 targets, separated by newlines or commas.")) },
                                minLines = 2, maxLines = 5,
                                modifier = Modifier.fillMaxWidth().testTag("route-test-input"),
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { picking = true; error = null }, modifier = Modifier.weight(1f).testTag("route-test-app")) {
                                    Icon(YuyIcons.List, null, Modifier.size(18.dp))
                                    Text(selectedApp?.let { it.label.ifBlank { it.packageName } } ?: tr("选择应用（可选）", "Choose app (optional)"),
                                        Modifier.padding(start = 6.dp))
                                }
                                if (selectedApp != null) {
                                    IconButton(onClick = { selectedApp = null }) { Icon(YuyIcons.Close, tr("清除应用", "Clear app")) }
                                }
                            }
                            Button(onClick = { request = RouteTestRequest(RouteTestMode.OFFLINE) }, modifier = Modifier.fillMaxWidth().testTag("route-test-manual"),
                                enabled = input.isNotBlank() || selectedApp != null) { Text(tr("离线模拟三核", "Compare offline")) }
                            if (input.isNotBlank()) {
                                Text(tr("可选查询会将输入的域名发给系统 DNS，用返回的 IP 模拟分流。结果可能与内核的 DNS 不同。",
                                    "Optional lookup sends entered domains to system DNS. The returned IPs may differ from engine DNS."),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                OutlinedButton(onClick = { request = RouteTestRequest(RouteTestMode.SYSTEM_DNS) },
                                    modifier = Modifier.fillMaxWidth().testTag("route-test-dns")) {
                                    Text(tr("查询系统 DNS 并模拟", "Compare with system DNS"))
                                }
                            }
                        }
                    }
                    item {
                        YuyCard {
                            Text(tr("自动检测", "Self-check"), style = MaterialTheme.typography.titleMedium)
                            Text(tr("检查 Geo、重复与遮蔽规则、应用和节点。规则模式下，独立认证的 HTTP 探针模拟 mixed-in 访问内置样本站点与出口 IP 服务，无需开启本地 SOCKS/HTTP。会探测节点并记录结果，不访问上方目标、代替应用发流量或修改规则。",
                                "Check geo data, conflicts, apps and nodes. In rule mode, an authenticated HTTP probe simulates mixed-in for built-in sites and exit IP. Local SOCKS/HTTP can stay off. Self-check probes nodes and logs results. It never visits pasted targets, sends traffic as another app or changes rules."),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(10.dp))
                            OutlinedButton(onClick = { request = RouteTestRequest(RouteTestMode.SELF_CHECK) }, modifier = Modifier.fillMaxWidth().testTag("route-test-auto")) {
                                Text(tr("一键自检", "Run self-check"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RouteTestAppPicker(
    apps: List<InstalledApp>?, failed: Boolean, onRetry: () -> Unit, onSelect: (InstalledApp) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) { AppRuleLogic.filterApps(apps.orEmpty(), query, uidMode = true) }
    OutlinedTextField(query, { query = it }, label = { Text(tr("应用名、包名或 UID", "App, package or UID")) },
        singleLine = true, modifier = Modifier.fillMaxWidth())
    when {
        failed -> TextButton(onClick = onRetry) { Text(tr("读取应用失败，点击重试", "Could not load apps. Retry")) }
        apps == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        filtered.isEmpty() -> Text(tr("没有匹配的应用", "No matching apps"))
        else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { it.packageName }) { app ->
                YuyCard(onClick = { onSelect(app) }, contentPadding = PaddingValues(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AppIcon(app.packageName, app.label)
                        Column(Modifier.weight(1f)) {
                            Text(app.label, fontWeight = FontWeight.SemiBold)
                            Text(app.packageName + " · UID " + app.uid, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RouteReportList(
    report: RouteReport,
    ui: UiState,
    selectedApp: InstalledApp?,
    stale: Boolean,
    onFix: (RouteFix, Int?) -> Unit,
) {
    LazyColumn(Modifier.testTag("route-test-results"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            YuyCard {
                if (report.simulations.isNotEmpty()) {
                    Text(tr("三核模拟 · ", "Simulation · ") + report.simulations.size, style = MaterialTheme.typography.titleMedium)
                    selectedApp?.let { Text(it.label + " · " + it.packageName, style = MaterialTheme.typography.bodySmall) }
                } else {
                    Text(tr("自检 · ", "Self-check · ") + report.engine.wire, style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                        for (level in RouteProbeLevel.entries) {
                            LevelPill(level, " · " + report.checks.count { it.level == level })
                        }
                    }
                    if (report.hasProbes) {
                        Text(tr(PROBE_SCOPE, "A probe pass confirms only the rule engine path of a private HTTP probe simulating mixed-in. It does not verify actual TUN traffic or PACKAGE, UID or INBOUND matches for apps."),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(tr(PROBE_IP_SCOPE, "Only the Exit IP sample queries and displays its exit IP. Other categories verify their own HTTPS paths without extra IP queries. Samples may use different outbounds."),
                            modifier = Modifier.padding(top = 6.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                ReportExport(report)
                if (stale) InfoBanner(tr("规则、节点或数据已变化，请返回重新测试", "Inputs changed. Go back and run the test again."),
                    tone = BannerTone.WARN)
            }
        }
        items(report.simulations) { sample -> SimulationCard(sample, ui) }
        items(report.checks) { check -> CheckCard(check, ui, stale, onFix) }
    }
}

@Composable
private fun SimulationCard(sample: RouteSimulation, ui: UiState) {
    val scheme = MaterialTheme.colorScheme
    val state = when (sample.agreement) {
        true -> tr("三核一致", "Engines agree")
        false -> tr("三核有差异", "Results differ")
        null -> tr("无法确认一致性", "Inconclusive")
    }
    YuyCard {
        Text(sample.input.ifBlank { tr("仅应用", "App only") }, style = MaterialTheme.typography.titleMedium)
        Text(state, color = if (sample.agreement == true) scheme.primary else scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge)
        sample.dnsCount?.let { count ->
            Text(if (count == 0) tr("系统 DNS 无可用结果，依赖 IP 的条件未确定", "No usable DNS answer. IP conditions remain uncertain.")
                else tr("使用系统 DNS 返回的 $count 个地址模拟，内核解析结果可能不同", "Using $count system DNS answers. Engine DNS may differ."),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        for (match in sample.matches) {
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = scheme.onSurface.copy(alpha = .12f))
            MatchDetails(match, ui, match.engine.wire)
        }
    }
}

@Composable
private fun MatchDetails(match: RoutingMatch, ui: UiState, title: String) {
    val rule = match.rule
    val category = match.category?.let { tr(it.label, it.english) } ?: rule?.name?.takeIf(String::isNotBlank)
        ?: rule?.takeIf { it.type == RuleType.GEOSITE || it.type == RuleType.GEOIP }?.value
    Text(listOfNotNull(title, match.number?.let { "#$it" }, rule?.type?.name, category).joinToString(" · "),
        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    match.outbound?.let { Text(outboundLabel(it, ui), color = MaterialTheme.colorScheme.primary) }
    Text(match.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun CheckCard(check: RouteCheck, ui: UiState, stale: Boolean, onFix: (RouteFix, Int?) -> Unit) {
    YuyCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LevelPill(check.level)
            Text(listOfNotNull(check.kind.title, check.sample?.label, check.number?.let { "#$it" }).joinToString(" · "),
                style = MaterialTheme.typography.titleSmall)
        }
        check.sample?.let { Text(it.host, style = MaterialTheme.typography.bodySmall) }
        Text(check.reason, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
        if (check.kind == CheckKind.PROBE) {
            Text(tr("实测出站 · ", "Observed outbound · ") + (check.actualOutbound ?: tr("未确认", "Unconfirmed")),
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("route-probe-outbound-" + (check.sample?.name ?: "unknown")))
        }
        check.exitIp?.takeIf { check.sample == RouteProbeSample.EXIT }?.let {
            Text(tr("本项出口 IP · ", "This sample's exit IP · ") + it, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("route-probe-exit-ip"))
        }
        check.expected?.let {
            Spacer(Modifier.height(8.dp))
            MatchDetails(it, ui, tr("模拟预期", "Prediction"))
        }
        if (check.level != RouteProbeLevel.PASS) {
            TextButton(onClick = { onFix(check.fix, check.number) }, enabled = !stale, modifier = Modifier.align(Alignment.End)) {
                Text(check.fix.label + "  ›")
            }
        }
    }
}

@Composable
private fun LevelPill(level: RouteProbeLevel, suffix: String = "") {
    val scheme = MaterialTheme.colorScheme
    when (level) {
        RouteProbeLevel.PASS -> PillText(tr("通过", "Pass") + suffix, container = scheme.primaryContainer, content = scheme.onPrimaryContainer)
        RouteProbeLevel.WARNING -> PillText(tr("警告", "Warn") + suffix, container = scheme.tertiaryContainer, content = scheme.onTertiaryContainer)
        RouteProbeLevel.FAILED -> PillText(tr("失效", "Fail") + suffix, container = scheme.errorContainer, content = scheme.onErrorContainer)
    }
}

@Composable
private fun ReportExport(report: RouteReport) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val redacted = pending
        if (uri == null || redacted == null) {
            pending = null
            if (uri != null) saved = false
        } else {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(redacted.toByteArray(Charsets.UTF_8)) }
                    }
                    saved = true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    saved = false
                } finally {
                    pending = null
                }
            }
        }
    }
    OutlinedButton(onClick = {
        saved = null
        try {
            pending = report.export()
            save.launch("YUY-Box-routing.txt")
        } catch (_: Exception) {
            pending = null
            saved = false
        }
    }, enabled = pending == null, modifier = Modifier.fillMaxWidth().testTag("route-test-export")) {
        Text(tr("导出脱敏报告", "Export redacted report"))
    }
    saved?.let { ok ->
        Text(if (ok) tr("已导出脱敏报告", "Report exported") else tr("导出失败，请重试", "Export failed. Please retry."),
            style = MaterialTheme.typography.bodySmall, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
    }
}
