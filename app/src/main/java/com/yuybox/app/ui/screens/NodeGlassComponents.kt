package com.yuybox.app.ui.screens

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.GlassTokens
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.contrastRatio
import com.yuybox.app.ui.theme.formatBytes
import com.yuybox.app.ui.theme.formatDateTime
import com.yuybox.app.ui.theme.latencyColor
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Protocols
import kotlinx.coroutines.delay

internal enum class NodeCardDensity(
    val listGap: Dp,
    val preferredGap: Dp,
    val horizontalPadding: Dp,
    val verticalPadding: Dp,
    val contentGap: Dp,
    private val avatarDp: Int,
) {
    COMFORTABLE(7.dp, 10.dp, 10.dp, 8.dp, 7.dp, 42),
    COMPACT(4.dp, 5.dp, 8.dp, 4.dp, 4.dp, 34);

    fun flagSize(selectionMode: Boolean) = if (selectionMode) 32 else avatarDp
}

internal val GlassTokens.nodeDensity: NodeCardDensity
    get() = if (compactNodes) NodeCardDensity.COMPACT else NodeCardDensity.COMFORTABLE

/** Keep the selected mark and online count readable even for nearly white or black custom accents. */
internal fun nodeAccentFill(scheme: ColorScheme): List<Color> {
    val shade = if (contrastRatio(scheme.onPrimary, Color.White) > contrastRatio(scheme.onPrimary, Color.Black)) {
        Color.White
    } else Color.Black
    return listOf(scheme.primary, shade.copy(alpha = .2f).compositeOver(scheme.primary))
}

/** Small labels need a predictable backing, including over a transparent card and arbitrary photo. */
internal fun nodeBadgeSurface(ink: Color, scheme: ColorScheme): Color {
    val base = scheme.surfaceContainerLowest
    val wash = ink.copy(alpha = .14f).compositeOver(base)
    return if (contrastRatio(ink, wash) >= 4.5f) wash else base
}

internal fun UiState.liveNodeDelay(id: String) = profileTags[id]?.let { outboundDelays[it] }
    ?.takeIf { latencies[id]?.acceptsLiveDelay(it.timeSeconds) != false }

internal fun nodeMeasuredLatency(ui: UiState, id: String): Int? {
    val record = ui.latencies[id]
    val live = ui.liveNodeDelay(id)?.delayMs
    return measuredNodeLatency(live, record?.urlMs, record?.tcpMs)
}

@Composable
internal fun NodeRoundButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    GlassCapsule {
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(38.dp)) {
            Icon(icon, label, modifier = Modifier.size(21.dp))
        }
    }
}

@Composable
internal fun NodePill(text: String, accented: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(LocalGlass.current.radius(8.dp))
    val background = if (accented) Modifier.background(Brush.horizontalGradient(nodeAccentFill(scheme)), shape)
        else Modifier.background(nodeBadgeSurface(scheme.primary, scheme), shape)
    Text(text, color = if (accented) scheme.onPrimary else scheme.primary, style = MaterialTheme.typography.labelSmall,
        modifier = background.padding(horizontal = 6.dp, vertical = 1.dp), maxLines = 1)
}

internal fun nodeProtocolInk(type: String, dark: Boolean): Color = when (type) {
    Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC -> if (dark) Color(0xFFDFC0FF) else Color(0xFF481786)
    Protocols.VLESS, Protocols.TROJAN -> if (dark) Color(0xFF83F4E0) else Color(0xFF004338)
    else -> if (dark) Color(0xFF95E2FF) else Color(0xFF053A78)
}

@Composable
internal fun NodeProtocolPill(profile: ProxyProfile) {
    val ink = nodeProtocolInk(profile.type, LocalGlass.current.dark)
    Text(nodeProtocolLabel(profile), color = ink, style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.background(nodeBadgeSurface(ink, MaterialTheme.colorScheme),
            RoundedCornerShape(LocalGlass.current.radius(6.dp)))
            .padding(horizontal = 6.dp, vertical = 1.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun NodeOrb(text: String?, size: Int) {
    val glass = LocalGlass.current
    val dark = glass.dark
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(size.dp).background(Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) 0.2f else 0.8f), scheme.primary.copy(alpha = 0.12f), Color.White.copy(alpha = 0.5f))), CircleShape)
            .border(1.dp, Color.White.copy(alpha = 0.7f), CircleShape).padding(4.dp)
            .background(Brush.linearGradient(listOf(scheme.surface.copy(alpha = 0.25f), scheme.primary.copy(alpha = 0.14f))), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (text != null) {
            Text(text, fontSize = (size * 0.54f).sp, color = scheme.primary)
        } else {
            val tiles = Brush.horizontalGradient(listOf(glass.accent2(scheme), glass.accent(scheme)))
            Canvas(Modifier.size((size * 0.62f).dp)) {
                val width = this.size.width
                val height = this.size.height
                repeat(3) { layer ->
                    val y = height * (0.42f - layer * 0.19f)
                    val tile = Path().apply {
                        moveTo(0f, y + height * 0.27f)
                        lineTo(width / 2f, y)
                        lineTo(width, y + height * 0.27f)
                        lineTo(width / 2f, y + height * 0.54f)
                        close()
                    }
                    drawPath(tile, tiles)
                    drawPath(tile, Color.White.copy(alpha = 0.78f), style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                }
            }
        }
    }
}

@Composable
internal fun NodeSectionHeading(title: String, action: String, onAction: () -> Unit, count: Int? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        if (count != null) {
            Spacer(Modifier.width(8.dp))
            NodePill(tr("共 $count 个", "$count total"))
        }
        Spacer(Modifier.weight(1f))
        Text(action, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.34f)).clickable(onClick = onAction).padding(horizontal = 10.dp, vertical = 5.dp))
    }
}

@Composable
internal fun NodeLatencyPill(delay: Int?) {
    val tint = latencyColor(delay)
    val shape = RoundedCornerShape(LocalGlass.current.radius(9.dp))
    Row(Modifier.background(nodeBadgeSurface(tint, MaterialTheme.colorScheme), shape).padding(horizontal = 8.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        if (delay != null) Canvas(Modifier.width(9.dp).height(13.dp)) {
            val w = size.width
            val h = size.height
            drawPath(Path().apply {
                moveTo(w * .62f, 0f)
                lineTo(0f, h * .56f)
                lineTo(w * .45f, h * .56f)
                lineTo(w * .27f, h)
                lineTo(w, h * .38f)
                lineTo(w * .55f, h * .38f)
                close()
            }, tint)
        }
        Text(delay?.let { "${it}ms" } ?: "—", color = tint, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun NodeSignalBars(delay: Int?) {
    val strength = nodeLatencyBars(delay)
    val tint = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(LocalGlass.current.radius(2.dp))
    Row(Modifier.height(15.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(3) { index -> Box(Modifier.width(3.dp).height((6 + index * 4).dp).background(tint.copy(alpha = if (index < strength) 0.95f else 0.22f), shape)) }
    }
}

@Composable
internal fun NodeSubscriptionCard(subscription: Subscription, busy: Boolean, onManage: () -> Unit, onUpdate: () -> Unit) {
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(60_000); value = System.currentTimeMillis() } }
    val info = subscription.info
    val days = subscriptionRemainingDays(info?.expireEpochSeconds, now)
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    YuyCard(Modifier.fillMaxWidth(), onClick = onManage, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NodeOrb(null, 46)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(subscription.name.ifBlank { tr("我的订阅", "My subscriptions") }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val countdown = when (days) {
                            null -> tr("有效期未知", "Expiry unknown")
                            0L -> tr("已到期", "Expired")
                            else -> tr("剩余 $days 天", "$days days left")
                        }
                        Text(countdown, style = MaterialTheme.typography.labelSmall, color = if (days == 0L) scheme.error else scheme.onSurfaceVariant)
                    }
                    GlassCapsule {
                        Row(Modifier.alpha(if (busy) 0.55f else 1f).clickable(enabled = !busy, onClick = onUpdate).padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(YuyIcons.Refresh, null, Modifier.size(15.dp))
                            Text(tr("更新", "Update"), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                if (info?.hasQuota == true) {
                    val usedFraction = (info.used.toDouble() / info.total).toFloat().coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().height(6.dp).background(scheme.primary.copy(alpha = 0.15f), CircleShape)) {
                        if (usedFraction > 0) {
                            val fill = Brush.horizontalGradient(listOf(glass.accent2(scheme), glass.accent(scheme)))
                            Box(Modifier.fillMaxWidth(usedFraction).height(6.dp).background(fill, CircleShape))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val usage = if (info?.hasQuota == true) tr("已用 ", "Used ") + formatBytes(info.used) + " / " + formatBytes(info.total)
                        else tr("流量额度 —", "Quota —")
                    Text(usage, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    subscriptionExpiryMillis(info?.expireEpochSeconds)?.let { expiry ->
                        Text(formatDateTime(expiry).substringBefore(' '), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
                if (!subscription.enabled) Text(tr("已禁用", "Disabled"), color = scheme.error, style = MaterialTheme.typography.labelSmall)
                subscription.lastError?.takeIf { it.isNotBlank() }?.let { Text(it, color = scheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}
