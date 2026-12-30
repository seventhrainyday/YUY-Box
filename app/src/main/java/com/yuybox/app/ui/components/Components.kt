package com.yuybox.app.ui.components

import com.yuybox.app.ui.icons.YuyIcons

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.theme.FrostedGlass
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.LocalWallpaper
import com.yuybox.app.ui.theme.latencyColor

/** Shape-only chrome: calling it never introduces another clickable or changes its child semantics. */
@Composable
internal fun GlassCapsule(
    modifier: Modifier = Modifier,
    minimumOpacity: Float = 0.88f,
    shape: Shape = CircleShape,
    content: @Composable () -> Unit,
) {
    FrostedGlass(modifier, shape, minimumPhotoOpacity = minimumOpacity) { content() }
}

enum class GlassCardTone { STANDARD, FEATURE, PROFILE, RULE, HERO }

@Composable
fun YuyCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    selected: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    tone: GlassCardTone = GlassCardTone.STANDARD,
    content: @Composable ColumnScope.() -> Unit,
) {
    val action = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    FrostedGlass(modifier.then(action), MaterialTheme.shapes.extraLarge, selected) {
        // On a photo, keep the glass rim but don't paint a bright crest over the protected text.
        if (tone == GlassCardTone.HERO && !(LocalGlass.current.clear && LocalWallpaper.current?.photo != null)) {
            val glass = LocalGlass.current
            val scheme = MaterialTheme.colorScheme
            val primary = glass.accent(scheme)
            val secondary = glass.accent2(scheme)
            Canvas(Modifier.matchParentSize()) {
                val w = size.width
                val h = size.height
                fun glow(center: Offset, radius: Float, color: Color) {
                    drawCircle(Brush.radialGradient(listOf(color, color.copy(alpha = 0f)), center, radius), radius, center)
                }
                if (glass.dark) {
                    glow(Offset(0f, h * .34f), w * .15f, primary.copy(alpha = .24f))
                    glow(Offset(w * .75f, 0f), w * .19f, secondary.copy(alpha = .34f))
                } else {
                    drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = .47f), Color.Transparent)))
                    glow(Offset(w * .72f, 0f), w * .38f, Color.White.copy(alpha = .6f))
                }
                val crest = Path().apply {
                    moveTo(w * .28f, h * .43f)
                    cubicTo(w * .66f, h * .51f, w * .61f, h * .12f, w, h * .29f)
                    cubicTo(w * .65f, h * .22f, w * .73f, h * .46f, w * .28f, h * .43f)
                    close()
                }
                val glint = if (glass.dark) listOf(Color.Transparent, primary.copy(alpha = .13f), secondary.copy(alpha = .05f))
                    else listOf(Color.Transparent, Color.White.copy(alpha = .62f), primary.copy(alpha = .09f))
                drawPath(crest, Brush.horizontalGradient(glint, startX = w * .3f))
            }
        }
        Column(Modifier.fillMaxWidth().padding(contentPadding), content=content)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: (@Composable RowScope.() -> Unit)? = null) {
    Row(
        modifier = modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke(this)
    }
}

@Composable
fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier.fillMaxWidth().clickable(enabled = enabled) { onCheckedChange(!checked) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
fun LabeledField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    supportingText: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = hint?.let { { Text(it) } },
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = singleLine,
        keyboardOptions = KeyboardOptions(keyboardType = if (singleLine) keyboardType else KeyboardType.Text),
        visualTransformation = visualTransformation,
        supportingText = supportingText?.let { { Text(it) } },
        shape = MaterialTheme.shapes.medium,
    )
}

/** 简单下拉选择器（不使用实验性 ExposedDropdownMenuBox，保证跨版本稳定）。 */
@Composable
fun DropdownField(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** 这些 optionValue 对应的选项置灰不可选（例如当前内核不支持的规则类型/出站）。 */
    disabledValues: Set<String> = emptySet(),
    displayValue: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = displayValue ?: options.firstOrNull { it.first == value }?.second ?: value
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text(
                    text = selectedLabel,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Icon(YuyIcons.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (optionValue, optionLabel) ->
                    DropdownMenuItem(
                        text = { Text(optionLabel) },
                        onClick = {
                            expanded = false
                            onSelect(optionValue)
                        },
                        enabled = optionValue !in disabledValues,
                        trailingIcon = {
                            if (optionValue == value) Icon(YuyIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun LatencyBadge(ms: Int?, modifier: Modifier = Modifier, text: String? = null) {
    val color = latencyColor(ms)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(LocalGlass.current.radius(10.dp)),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = color,
        border = BorderStroke(1.dp, color.copy(alpha = 0.4f)),
    ) {
        Text(
            text = text ?: if (ms == null || ms <= 0) "—" else "$ms ms",
            color = color,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/** 延迟历史小图；样本不足时画一条基线。 */
@Composable
fun Sparkline(values: List<Int>, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    Canvas(modifier) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val stroke = 2.dp.toPx()
        if (values.size < 2) {
            drawLine(color.copy(alpha = 0.25f), start = androidx.compose.ui.geometry.Offset(0f, size.height / 2), end = androidx.compose.ui.geometry.Offset(size.width, size.height / 2), strokeWidth = stroke)
            return@Canvas
        }
        val minV = values.minOrNull() ?: 0
        val maxV = values.maxOrNull() ?: 1
        val span = (maxV - minV).coerceAtLeast(1)
        val pad = stroke
        val usableHeight = (size.height - pad * 2).coerceAtLeast(1f)
        val stepX = (size.width - pad * 2) / (values.size - 1)
        val points = values.mapIndexed { index, v ->
            val x = pad + stepX * index
            val y = pad + usableHeight * (1f - (v - minV).toFloat() / span)
            androidx.compose.ui.geometry.Offset(x, y)
        }
        val path = Path().apply {
            moveTo(points.first().x, points.first().y)
            for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
        }
        drawPath(path, color = color, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color, radius = stroke * 1.4f, center = points.last())
    }
}

enum class BannerTone { INFO, WARN, ERROR, OK }

@Composable
fun InfoBanner(text: String, modifier: Modifier = Modifier, tone: BannerTone = BannerTone.INFO, icon: ImageVector? = null) {
    val scheme = MaterialTheme.colorScheme
    val (bg, fg, defaultIcon) = when (tone) {
        BannerTone.INFO -> Triple(scheme.secondaryContainer, scheme.onSecondaryContainer, YuyIcons.Info)
        BannerTone.WARN -> Triple(scheme.tertiaryContainer, scheme.onTertiaryContainer, YuyIcons.Warning)
        BannerTone.ERROR -> Triple(scheme.errorContainer, scheme.onErrorContainer, YuyIcons.Warning)
        BannerTone.OK -> Triple(scheme.primaryContainer, scheme.onPrimaryContainer, YuyIcons.Check)
    }
    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = bg) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Top) {
            Icon(icon ?: defaultIcon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, color = fg)
        }
    }
}

@Composable
fun EmptyState(title: String, subtitle: String? = null, modifier: Modifier = Modifier, icon: ImageVector = YuyIcons.Info) {
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.size(56.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
fun PillText(text: String, modifier: Modifier = Modifier, container: Color = MaterialTheme.colorScheme.secondaryContainer, content: Color = MaterialTheme.colorScheme.onSecondaryContainer) {
    Surface(modifier = modifier, shape = MaterialTheme.shapes.extraSmall, color = container) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun CodeText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
fun DividerSpace(height: Dp = 12.dp) {
    Spacer(Modifier.height(height))
}
