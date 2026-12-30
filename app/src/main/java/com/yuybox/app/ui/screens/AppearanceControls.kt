package com.yuybox.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.theme.AppearanceOptions
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.AppearanceState
import com.yuybox.app.ui.theme.CornerSize
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.MAX_CARD_BLUR_DP
import com.yuybox.app.ui.theme.MAX_GLASS_OPACITY
import com.yuybox.app.ui.theme.MAX_PHOTO_BLUR_DP
import com.yuybox.app.ui.theme.MIN_CLEAR_OPACITY
import com.yuybox.app.ui.theme.MIN_GLASS_OPACITY
import com.yuybox.app.ui.theme.tr
import java.util.Locale
import kotlin.math.roundToInt

/** Lives above the app navigation, so every screen can be inspected before saving. */
@Composable
internal fun AppearancePreviewBar(preset: AppearancePalette, onCancel: () -> Unit, onApply: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(Modifier.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("正在预览", "Previewing"), style = MaterialTheme.typography.labelSmall)
                Text(tr(preset.zh, preset.en), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onCancel) { Text(tr("取消", "Cancel")) }
            Button(onClick = onApply) { Text(tr("应用主题", "Apply")) }
        }
    }
}

@Composable
internal fun AppearanceControls(appearance: AppearanceState, hasPhoto: Boolean, dynamic: Boolean) {
    val options = appearance.options
    val glass = LocalGlass.current
    val scheme = MaterialTheme.colorScheme
    val inset = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    if (hasPhoto) {
        YuyCard(Modifier.fillMaxWidth(), contentPadding = inset) {
            AppearanceSlider(appearance, tr("背景模糊", "Background blur"), options.photoBlur, MAX_PHOTO_BLUR_DP, " dp") {
                copy(photoBlur = it)
            }
            AppearanceSlider(appearance, tr("背景暗化", "Background dimming"), options.dim, 100, "%") { copy(dim = it) }
            if (glass.clear) {
                Text(tr("背景模糊设为 0 时原图清晰显示。卡片磨砂可独立调整，调到最透明时仍保留局部衬底，方便阅读。",
                    "Set background blur to 0 for a sharp image. Card blur is independent. A local tint keeps text readable even at minimum opacity."),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
    }
    YuyCard(Modifier.fillMaxWidth(), contentPadding = inset) {
        AppearanceSlider(appearance, tr("卡片透明度", "Card opacity"), options.opacity, MAX_GLASS_OPACITY, "%",
            minimum = if (glass.clear) MIN_CLEAR_OPACITY else MIN_GLASS_OPACITY) { copy(opacity = it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(tr("更透明", "Clearer"), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            Text(tr("更实", "More opaque"), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
        AppearanceSlider(appearance, tr("卡片磨砂", "Card blur"), options.cardBlur, MAX_CARD_BLUR_DP, " dp") { copy(cardBlur = it) }
    }
    var picking by remember { mutableStateOf(false) }
    YuyCard(Modifier.fillMaxWidth(), contentPadding = inset) {
        val swatch = glass.accent(scheme)
        Row(Modifier.fillMaxWidth().clickable(enabled = !dynamic, role = Role.Button) { picking = true }
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp).background(swatch, CircleShape).border(1.dp, scheme.outline, CircleShape))
            Spacer(Modifier.width(12.dp))
            Text(tr("强调色", "Accent color"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(when {
                dynamic -> tr("跟随系统", "System")
                options.accent == null -> tr("主题默认  ›", "Theme default  ›")
                else -> hexColor(options.accent.toArgb()) + "  ›"
            }, style = MaterialTheme.typography.labelLarge, color = scheme.primary)
        }
        if (picking) AccentPicker(swatch, onDismiss = { picking = false }) {
            appearance.updateOptions(options.copy(accent = it))
            picking = false
        }
        Spacer(Modifier.height(12.dp))
        Text(tr("圆角大小", "Corner size"), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (size in CornerSize.entries) {
                val label = when (size) {
                    CornerSize.LARGE -> tr("大", "Large")
                    CornerSize.MEDIUM -> tr("中", "Medium")
                    CornerSize.SMALL -> tr("小", "Small")
                }
                FilterChip(selected = options.corners == size, label = { Text(label) },
                    onClick = { appearance.updateOptions(options.copy(corners = size)) })
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(tr("节点卡密度", "Node card density"), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (compact in listOf(false, true)) {
                val label = if (compact) tr("紧凑", "Compact") else tr("舒适", "Comfortable")
                FilterChip(selected = options.compactNodes == compact, label = { Text(label) },
                    onClick = { appearance.updateOptions(options.copy(compactNodes = compact)) })
            }
        }
    }
}

@Composable
private fun AppearanceSlider(
    appearance: AppearanceState,
    name: String,
    value: Int,
    maximum: Int,
    unit: String,
    minimum: Int = 0,
    change: AppearanceOptions.(Int) -> AppearanceOptions,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        Text(value.toString() + unit, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    }
    Slider(
        value = value.toFloat(), valueRange = minimum.toFloat()..maximum.toFloat(),
        onValueChange = { appearance.updateOptions(appearance.options.change(it.roundToInt()), finished = false) },
        onValueChangeFinished = { appearance.updateOptions(appearance.options) },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = name },
    )
}

private fun hexColor(argb: Int) = String.format(Locale.ROOT, "#%06X", argb and 0xFFFFFF)

/** RGB sliders expose the full sRGB gamut and permit both neutral and saturated accents. */
@Composable
private fun AccentPicker(initial: Color, onDismiss: () -> Unit, onSelect: (Color?) -> Unit) {
    var argb by rememberSaveable { mutableIntStateOf(initial.toArgb()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("自选强调色", "Choose accent color")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).height(44.dp).clip(MaterialTheme.shapes.small).background(Color(argb)))
                    Spacer(Modifier.width(12.dp))
                    Text(hexColor(argb), style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.height(10.dp))
                listOf(tr("红", "Red"), tr("绿", "Green"), tr("蓝", "Blue")).forEachIndexed { index, label ->
                    val shift = 16 - index * 8
                    val channel = (argb ushr shift) and 255
                    Text(label + "  " + channel, style = MaterialTheme.typography.labelLarge)
                    Slider(value = channel.toFloat(), valueRange = 0f..255f, onValueChange = {
                        argb = (argb and (255 shl shift).inv()) or (it.roundToInt() shl shift)
                    }, modifier = Modifier.semantics { contentDescription = label })
                }
                Text(tr("文字和按钮的明暗会自动调整以保持对比度。", "Text and buttons adjust lightness for contrast."),
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { onSelect(null) }) { Text(tr("恢复主题色", "Restore theme default")) }
            }
        },
        confirmButton = { TextButton(onClick = { onSelect(Color(argb)) }) { Text(tr("确定", "OK")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}
