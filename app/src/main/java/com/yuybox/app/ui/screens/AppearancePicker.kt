package com.yuybox.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import com.yuybox.app.ui.theme.LocalWallpaper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.themePreviewColors
import com.yuybox.app.ui.theme.presetColorScheme
import com.yuybox.app.ui.theme.tr

/** Live selectable previews use the same palette resolution as the full UI. */
@Composable
internal fun ThemePalettePicker(palette: AppearancePalette?, onSelect: (AppearancePalette) -> Unit) {
    YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(tr("选择主题", "Choose theme"), style = MaterialTheme.typography.titleMedium)
            val count = AppearancePalette.entries.size
            PillText(tr("✦ $count 款主题", "✦ $count themes"))
        }
        Spacer(Modifier.height(6.dp))
        AppearancePalette.entries.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { preset ->
                    ThemePhonePreview(preset, selected = palette == preset, modifier = Modifier.weight(1f), onClick = { onSelect(preset) })
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
            Spacer(Modifier.height(8.dp))
        }
        androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
        Spacer(Modifier.height(6.dp))
        Text(tr("●  已选择：", "●  Selected: ") + (palette?.let { tr(it.zh, it.en) } ?: tr("系统动态配色", "System dynamic colors")), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ThemePhonePreview(preset: AppearancePalette, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val dark = preset == AppearancePalette.DARK_GLASS
    val scheme = presetColorScheme(preset, dark)
    val maxWidth = (LocalConfiguration.current.screenHeightDp / 11).coerceIn(60, 90).dp
    val colors = themePreviewColors(preset)
    val glass = LocalGlass.current
    val accent = glass.copy(palette = preset, dark = dark, accents = null).accent(scheme)
    val selectedRim = glass.outline(MaterialTheme.colorScheme, true)
    val label = tr(preset.zh, preset.en)
    Column(modifier.semantics { this.selected = selected; contentDescription = label }.clickable(role = Role.RadioButton, onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.widthIn(max = maxWidth).fillMaxWidth().border(if (selected) 2.dp else 0.dp, if (selected) selectedRim else Color.Transparent, RoundedCornerShape(glass.radius(14.dp))).padding(4.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(.52f).shadow(6.dp, MaterialTheme.shapes.small).clip(MaterialTheme.shapes.small).background(Brush.linearGradient(colors))) {
                if (preset == AppearancePalette.TRANSPARENT) LocalWallpaper.current?.photo?.let {
                    Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = .72f)
                }
                Canvas(Modifier.fillMaxSize()) {
                    val cy = size.height * .35f
                    val r = size.width * .24f
                    drawCircle(accent.copy(alpha = .16f), r * 1.40f, Offset(size.width / 2, cy))
                    drawCircle(accent.copy(alpha = .6f), r * 1.18f, Offset(size.width / 2, cy), style = Stroke(1.dp.toPx()))
                    drawCircle(Color.White.copy(alpha = .45f), r, Offset(size.width / 2, cy), style = Stroke(1.dp.toPx()))
                    drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = .18f), accent.copy(alpha = .7f))), r * .83f, Offset(size.width / 2, cy))
                    drawCircle(Color.White.copy(alpha = .15f), size.width * .82f, Offset(size.width * 1.12f, size.height * .69f), style = Stroke(1.dp.toPx()))
                }
                Column(Modifier.fillMaxSize().padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("YUY", fontSize = 4.sp, lineHeight = 6.sp, maxLines = 1, color = scheme.onSurface)
                        Text("▴ ▰", fontSize = 4.sp, lineHeight = 6.sp, maxLines = 1, color = scheme.onSurface)
                    }
                    Spacer(Modifier.weight(.13f))
                    Text("YUY-Box", fontSize = 7.sp, lineHeight = 9.sp, maxLines = 1, color = scheme.onSurface, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.weight(.24f))
                    Icon(YuyIcons.PowerSettingsNew, null, tint = if (dark) accent else Color.White, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.weight(.20f))
                    Text(tr("未连接", "Offline"), fontSize = 6.sp, lineHeight = 8.sp, maxLines = 1, color = scheme.onSurface)
                    Text(tr("点击连接", "Tap to connect"), fontSize = 4.sp, lineHeight = 6.sp, maxLines = 1, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.weight(.09f))
                    Column(Modifier.fillMaxWidth().background(scheme.surface.copy(alpha = .55f), RoundedCornerShape(glass.radius(6.dp))).padding(4.dp)) {
                        Text(tr("◎ 节点", "◎ Profile"), fontSize = 5.sp, lineHeight = 7.sp, maxLines = 1, color = scheme.onSurfaceVariant)
                        Text(tr("选择节点  ›", "Choose profile  ›"), fontSize = 5.sp, lineHeight = 7.sp, maxLines = 1, color = scheme.onSurface)
                    }
                    Spacer(Modifier.weight(.09f))
                    Row(Modifier.fillMaxWidth().background(scheme.surface.copy(alpha = .45f), CircleShape).padding(3.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        listOf(YuyIcons.Home, YuyIcons.Cloud, YuyIcons.Tune, YuyIcons.Article, YuyIcons.Settings).forEach { Icon(it, null, Modifier.size(6.dp), tint = scheme.onSurfaceVariant) }
                    }
                    Spacer(Modifier.height(3.dp))
                    Box(Modifier.fillMaxWidth(.34f).height(1.dp).background(scheme.onSurface.copy(alpha = .45f), CircleShape))
                }
            }
            if (selected) Box(Modifier.align(Alignment.TopEnd).size(21.dp).background(MaterialTheme.colorScheme.primary, CircleShape).border(1.dp, Color.White, CircleShape), contentAlignment = Alignment.Center) { Icon(YuyIcons.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary) }
        }
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
    }
}
