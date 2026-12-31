package com.yuybox.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.BackupExport
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.RestorePreviewState
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.backup.BackupCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_BACKUP_FILE_BYTES = 6 * 1024 * 1024

private fun readTextLimited(context: android.content.Context, uri: Uri): Result<String> = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_BACKUP_FILE_BYTES) throw IllegalArgumentException("备份文件超过 6MB 限制")
            out.write(buffer, 0, read)
        }
        out.toString("UTF-8")
    } ?: throw IllegalArgumentException("无法打开所选文件")
}

@Composable
fun BackupScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<BackupExport?>(null) }
    val savedEncryptedMsg = tr("备份已保存（已加密）", "Backup saved (encrypted)")
    val savedPlainMsg = tr("备份已保存（未加密，请妥善保管）", "Backup saved (unencrypted — keep it safe)")
    val writeFailedMsg = tr("写入备份文件失败", "Failed to write backup file")
    val localBackupLabel = tr("本地备份文件", "local backup file")
    val readFailedPrefix = tr("读取备份失败：", "Failed to read backup: ")

    val createDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val export = pendingExport
        pendingExport = null
        if (uri != null && export != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { it.write(export.text.toByteArray(Charsets.UTF_8)) }
                            ?: error("无法写入目标文件")
                    }.isSuccess
                }
                if (ok) {
                    viewModel.reportUiMessage(
                        if (export.encrypted) savedEncryptedMsg else savedPlainMsg,
                    )
                } else {
                    viewModel.reportUiError(writeFailedMsg)
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.backupExports.collect { event ->
            pendingExport = event
            createDoc.launch(event.suggestedName)
        }
    }
    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) { readTextLimited(context, uri) }
                text.fold(
                    onSuccess = { viewModel.previewRestore(it, password.takeIf { p -> p.isNotEmpty() }, localBackupLabel) },
                    onFailure = { viewModel.reportUiError(readFailedPrefix + (it.message ?: it.javaClass.simpleName)) },
                )
            }
        }
    }

    var wdUrl by remember(ui.settings.webDavUrl) { mutableStateOf(ui.settings.webDavUrl) }
    var wdUser by remember(ui.settings.webDavUsername) { mutableStateOf(ui.settings.webDavUsername) }
    var wdPass by remember(ui.settings.webDavPassword) { mutableStateOf(ui.settings.webDavPassword) }
    var wdPath by remember(ui.settings.webDavPath) { mutableStateOf(ui.settings.webDavPath) }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (ui.backupBusy) {
            item(key = "busy") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        item(key = "intro") {
            InfoBanner(
                tr(
                    "备份包含全部节点（含凭据）、分组、路由规则、订阅（含 URL）与设置。恢复前会显示差异并要求确认；确认后会在一个数据库事务中覆盖当前数据，失败时旧数据保持不变。",
                    "Backups include all profiles (with credentials), groups, routing rules, subscriptions and settings. Restore shows a diff first and applies in one transaction; failures keep current data.",
                ),
                tone = BannerTone.INFO,
            )
        }
        item(key = "password") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("备份口令（WebDAV 上传必填）", "Backup password (required for WebDAV upload)"), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                LabeledField(
                    value = password,
                    onValueChange = { password = it },
                    label = tr("加密口令（留空 = 明文备份）", "Passphrase (empty = plaintext)"),
                    keyboardType = KeyboardType.Password,
                    visualTransformation = PasswordVisualTransformation(),
                )
                Spacer(Modifier.height(4.dp))
                if (password.isEmpty()) {
                    InfoBanner(
                        tr("当前未设置口令：本地导出的备份文件是明文 JSON，包含节点凭据与订阅链接。WebDAV 上传必须设置口令（否则会被拒绝）。", "No passphrase: local backup is plaintext JSON with credentials. WebDAV upload requires a passphrase (refused otherwise)."),
                        tone = BannerTone.WARN,
                    )
                } else {
                    InfoBanner(
                        tr("使用 PBKDF2-HMAC-SHA256（${BackupCrypto.DEFAULT_ITERATIONS} 次迭代）+ AES-256-GCM 加密；口令本身不写入文件，忘记口令将无法恢复。", "Encrypted with PBKDF2-HMAC-SHA256 (${BackupCrypto.DEFAULT_ITERATIONS} iterations) + AES-256-GCM. The passphrase is not stored; losing it means losing the backup."),
                        tone = BannerTone.INFO,
                    )
                }
            }
        }
        item(key = "local") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("本地备份与恢复", "Local backup & restore"), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.requestExport(password.takeIf { it.isNotEmpty() }) },
                        enabled = !ui.backupBusy,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr("生成备份并保存", "Create & save backup")) }
                    OutlinedButton(
                        onClick = { openDoc.launch(arrayOf("application/json", "text/plain", "*/*")) },
                        enabled = !ui.backupBusy,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr("从文件恢复", "Restore from file")) }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    tr(
                        "保存时会打开系统文件选择器；恢复加密备份前请先在上方填写正确的备份口令。",
                        "Saving opens the system file picker. For encrypted backups, enter the passphrase above before restoring.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "webdav") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("WebDAV 同步", "WebDAV sync"), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                LabeledField(wdUrl, { wdUrl = it }, tr("WebDAV 地址（含路径前缀）", "WebDAV URL (with path prefix)"), hint = "https://dav.example.com/dav/files/user/", keyboardType = KeyboardType.Uri)
                Spacer(Modifier.height(6.dp))
                LabeledField(wdUser, { wdUser = it }, tr("用户名（可留空）", "Username (optional)"))
                Spacer(Modifier.height(6.dp))
                LabeledField(wdPass, { wdPass = it }, tr("WebDAV 密码", "WebDAV password"), visualTransformation = PasswordVisualTransformation())
                Spacer(Modifier.height(6.dp))
                LabeledField(wdPath, { wdPath = it }, tr("远端文件路径", "Remote file path"), hint = "/YUY-Box/backup.json")
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { viewModel.setWebDavSettings(wdUrl, wdUser, wdPass, wdPath) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(tr("保存 WebDAV 设置", "Save WebDAV settings")) }
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.testWebDav() },
                        enabled = !ui.backupBusy && ui.settings.webDavUrl.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(tr("测试连接", "Test connection")) }
                    Button(
                        onClick = { viewModel.webDavUpload(password.takeIf { it.isNotEmpty() }) },
                        enabled = !ui.backupBusy && ui.settings.webDavUrl.isNotBlank() && password.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(tr("上传备份到 WebDAV（已加密）", "Upload backup to WebDAV (encrypted)")) }
                    OutlinedButton(
                        onClick = { viewModel.webDavDownload(password.takeIf { it.isNotEmpty() }) },
                        enabled = !ui.backupBusy && ui.settings.webDavUrl.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(tr("下载 WebDAV 备份并预览差异", "Download from WebDAV & preview")) }
                }
                Spacer(Modifier.height(6.dp))
                if (viewModel.webDavIsPlainHttp()) {
                    InfoBanner(
                        tr(
                            "WebDAV 地址是 http://（明文传输）：本应用不会在 http 上发送用户名/密码，请求会被拒绝。请改用 https:// 地址。",
                            "WebDAV URL is http:// (plaintext): Basic credentials are never sent over http — requests are refused. Use an https:// URL.",
                        ),
                        tone = BannerTone.WARN,
                    )
                    Spacer(Modifier.height(6.dp))
                }
                InfoBanner(
                    tr(
                        "上传使用上方备份口令强制加密；下载使用同一口令解密。WebDAV 密码保存在加密的本地设置中，不会写入日志或备份差异文本。",
                        "Uploads are always encrypted with the passphrase above; downloads use the same passphrase. The WebDAV password is stored encrypted locally and never logged.",
                    ),
                    tone = BannerTone.INFO,
                )
            }
        }
        item(key = "hint") { Spacer(Modifier.height(8.dp)) }
    }

    ui.restorePreview?.let { preview ->
        RestorePreviewDialog(
            preview = preview,
            onConfirm = { viewModel.applyRestore() },
            onDismiss = { viewModel.cancelRestore() },
            onSensitiveToggle = { viewModel.setRestoreImportSensitive(it) },
        )
    }
}

@Composable
private fun RestorePreviewDialog(preview: RestorePreviewState, onConfirm: () -> Unit, onDismiss: () -> Unit, onSensitiveToggle: (Boolean) -> Unit) {
    val diff = preview.diff
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("恢复前确认", "Confirm restore")) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                InfoBanner(
                    tr(
                        "将用备份内容覆盖当前数据（节点/分组/规则/订阅/设置）。取消不会修改任何数据。",
                        "This will overwrite current data (profiles/groups/rules/subscriptions/settings). Cancel changes nothing.",
                    ),
                    tone = BannerTone.WARN,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    tr(
                        "新增 ${diff.totalAdded} · 删除 ${diff.totalRemoved} · 变更 ${diff.totalChanged}",
                        "Added ${diff.totalAdded} · Removed ${diff.totalRemoved} · Changed ${diff.totalChanged}",
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(6.dp))
                if (diff.isEmpty) {
                    Text(tr("备份内容与当前数据一致。", "The backup matches current data."), style = MaterialTheme.typography.bodySmall)
                }
                DiffSection(tr("节点", "Profiles"), diff.profilesAdded, diff.profilesRemoved, diff.profilesChanged, tr("未变化 ${diff.profilesUnchanged} 个", "${diff.profilesUnchanged} unchanged"))
                DiffSection(tr("分组", "Groups"), diff.groupsAdded, diff.groupsRemoved, diff.groupsChanged)
                if (diff.rulesAdded + diff.rulesRemoved + diff.rulesChanged > 0) {
                    Text(
                        tr("规则：新增 ${diff.rulesAdded}，删除 ${diff.rulesRemoved}，变更 ${diff.rulesChanged}", "Rules: +${diff.rulesAdded} -${diff.rulesRemoved} ~${diff.rulesChanged}"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (preview.hasTiedRules) {
                    Text(
                        tr(
                            "备份中有优先级相同的路由规则。恢复时会保留它们在备份中的先后顺序，并为规则重新编号。",
                            "Some routing rules have equal priority. Restore will keep their order in the backup and renumber the rules.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                DiffSection(tr("订阅", "Subscriptions"), diff.subscriptionsAdded, diff.subscriptionsRemoved, diff.subscriptionsChanged)
                if (diff.subscriptionUrlChanges.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (preview.importSensitive) {
                            tr("订阅 URL 差异（将使用备份中的 URL）", "Subscription URL changes (backup URLs will be applied)")
                        } else {
                            tr("订阅 URL 差异（默认不导入：保留旧值/不导入）", "Subscription URL changes (not imported by default: keep current / not imported)")
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                    diff.subscriptionUrlChanges.forEach { change ->
                        val oldText = change.currentUrlDisplay ?: tr("（本机无此订阅）", "(not present locally)")
                        val action = when {
                            preview.importSensitive && change.currentUrlDisplay != null -> tr("将替换", "will replace")
                            preview.importSensitive -> tr("将导入", "will import")
                            change.currentUrlDisplay != null -> tr("将保留旧值（不导入）", "keep current (not imported)")
                            else -> tr("不导入", "not imported")
                        }
                        Text(
                            "${change.displayName}: $oldText → ${change.incomingUrlDisplay} [$action]",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (diff.settingsChangedKeys.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(tr("设置变更字段：", "Changed settings: ") + diff.settingsChangedKeys.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (preview.sensitiveChanges.isNotEmpty() || diff.subscriptionUrlChanges.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(tr("安全字段（默认不导入；勾选后才会覆盖本机设置）", "Security fields (not imported by default)"), style = MaterialTheme.typography.labelLarge)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = preview.importSensitive, onCheckedChange = onSensitiveToggle)
                        Text(tr("导入备份中的安全字段", "Import security fields"), style = MaterialTheme.typography.bodySmall)
                    }
                    if (preview.invalidMirrorSelected) {
                        Text(
                            tr("备份中的 Geo 备用镜像地址无效。取消勾选可保留本机安全字段并继续恢复。",
                                "The backup contains an invalid Geo mirror. Uncheck this option to keep local security fields and continue."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    preview.sensitiveChanges.forEach { change ->
                        Text("${change.label}: ${change.oldDisplay} → ${change.newDisplay}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("备份应用版本：${preview.incoming.appVersion} · 内核：${preview.incoming.kernelVersion}", "Backup app version: ${preview.incoming.appVersion} · core: ${preview.incoming.kernelVersion}"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !preview.invalidMirrorSelected) { Text(tr("确认恢复", "Restore")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@Composable
private fun DiffSection(title: String, added: List<String>, removed: List<String>, changed: List<String>, extra: String = "") {
    if (added.isEmpty() && removed.isEmpty() && changed.isEmpty() && extra.isBlank()) return
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        if (added.isNotEmpty()) {
            Text(tr("  新增：", "  Added: ") + added.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        if (removed.isNotEmpty()) {
            Text(tr("  删除：", "  Removed: ") + removed.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        if (changed.isNotEmpty()) {
            Text(tr("  变更：", "  Changed: ") + changed.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        if (extra.isNotBlank()) {
            Text("  $extra", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
