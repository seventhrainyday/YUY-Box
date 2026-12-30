package com.yuybox.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.yuybox.app.BuildConfig
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.tr

@Composable
internal fun SettingsMenu(
    ui: UiState,
    palette: AppearancePalette,
    state: LazyListState,
    modifier: Modifier,
    onOpen: (SettingsEntry) -> Unit,
    onOpenMenu: () -> Unit,
    onLock: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        modifier.testTag("settings-menu"), state = state,
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("我的", "Mine"), modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                if (ui.settings.appLockEnabled) {
                    GlassCapsule { IconButton(onClick = onLock) { Icon(YuyIcons.Lock, tr("立即锁定", "Lock now")) } }
                    Spacer(Modifier.width(8.dp))
                }
                GlassCapsule {
                    IconButton(onClick = onOpenMenu) { Icon(YuyIcons.Menu, tr("全部功能与管理", "All tools & management")) }
                }
            }
        }
        item(key = "shortcuts") {
            YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(4.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    settingsShortcuts.forEach { entry ->
                        Column(
                            modifier = Modifier.weight(1f).testTag("quick-" + entry.name)
                                .clickable(role = Role.Button) { onOpen(entry) }.padding(vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val icon = when (entry) {
                                SettingsEntry.APPEARANCE -> YuyIcons.Edit
                                SettingsEntry.LOGS -> YuyIcons.Article
                                else -> YuyIcons.Refresh
                            }
                            if (entry == SettingsEntry.UPDATE && ui.updateState.newer == true) {
                                BadgedBox(badge = { Badge { Text(tr("新", "New")) } }) { MenuIcon(icon, large = true) }
                            } else MenuIcon(icon, large = true)
                            Text(tr(entry.zh, entry.en), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
        items(SettingsGroup.entries, key = { it.name }) { group ->
            YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 5.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    MenuIcon(when (group) {
                        SettingsGroup.CONNECTION -> YuyIcons.PowerSettingsNew
                        SettingsGroup.ROUTES -> YuyIcons.Tune
                        SettingsGroup.LOOK -> YuyIcons.Edit
                        SettingsGroup.DATA -> YuyIcons.Cloud
                        SettingsGroup.DIAGNOSTICS -> YuyIcons.Article
                        SettingsGroup.BACKUP -> YuyIcons.Share
                        SettingsGroup.ABOUT -> YuyIcons.Info
                    })
                    Text(tr(group.zh, group.en), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
                }
                group.links.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = colors.onSurface.copy(alpha = .10f))
                    Row(
                        modifier = Modifier.fillMaxWidth().testTag("settings-" + entry.name)
                            .clickable(role = Role.Button) { onOpen(entry) }
                            .heightIn(min = 48.dp).padding(horizontal = 18.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(tr(entry.zh, entry.en), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        val detail = when (entry) {
                            SettingsEntry.SERVICE -> kernelDisplayName(ui.settings.defaultEngine)
                            SettingsEntry.APPEARANCE -> tr(palette.zh, palette.en)
                            SettingsEntry.LOG_LEVEL -> ui.settings.logLevel.name.lowercase()
                            SettingsEntry.NODES -> ui.profiles.size.toString()
                            SettingsEntry.SUBSCRIPTIONS -> ui.subscriptions.size.toString()
                            SettingsEntry.GEO -> when {
                                ui.geodataBusy || ui.ruleSetsBusy -> tr("更新中…", "Updating…")
                                ui.geodataUpdateError != null -> tr("更新失败", "Update failed")
                                ui.geodataStatus.state == GeoDataState.INVALID -> tr("需修复", "Needs repair")
                                ui.geodataStatus.state == GeoDataState.MISSING -> tr("未下载", "Not installed")
                                else -> ui.geodataStatus.dataDate
                            }
                            SettingsEntry.UPDATE -> when {
                                ui.updateState.checking -> tr("检查中…", "Checking…")
                                ui.updateState.newer == true -> tr("有新版本", "New version")
                                else -> null
                            }
                            SettingsEntry.ABOUT -> "v" + BuildConfig.VERSION_NAME
                            else -> null
                        }
                        if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        Canvas(Modifier.size(14.dp)) {
                            val middle = Offset(size.width * .7f, center.y)
                            for (y in listOf(.16f, .84f)) {
                                drawLine(colors.onSurfaceVariant, Offset(size.width * .36f, size.height * y), middle,
                                    strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuIcon(icon: ImageVector, large: Boolean = false) {
    val glass = LocalGlass.current
    val colors = MaterialTheme.colorScheme
    val tint = Brush.linearGradient(listOf(glass.accent(colors).copy(alpha = .23f), glass.accent2(colors).copy(alpha = .17f)))
    Box(Modifier.size(if (large) 40.dp else 30.dp).background(tint, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = colors.primary, modifier = Modifier.size(if (large) 22.dp else 18.dp))
    }
}
