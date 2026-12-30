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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.formatBytes
import com.yuybox.app.ui.theme.latencyColor
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.Subscription
import kotlinx.coroutines.delay

internal fun nodeMeasuredLatency(ui: UiState, id: String): Int? {
    val record = ui.latencies[id]
    val live = ui.profileTags[id]?.let { ui.outboundDelays[it]?.delayMs }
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
    val brush = if (accented) Brush.horizontalGradient(listOf(scheme.primary.copy(alpha = 0.75f), Color(0xFF21D6DC).copy(alpha = 0.65f)))
    else Brush.horizontalGradient(listOf(scheme.primary.copy(alpha = 0.17f), scheme.secondary.copy(alpha = 0.13f)))
    Text(text, color = if (accented) scheme.onPrimary else scheme.primary, style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(brush).padding(horizontal = 7.dp, vertical = 3.dp), maxLines = 1)
}

@Composable
internal fun NodeOrb(text: String, size: Int) {
    val dark = LocalGlass.current.dark
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(size.dp).background(Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) 0.2f else 0.8f), scheme.primary.copy(alpha = 0.12f), Color.White.copy(alpha = 0.5f))), CircleShape)
            .border(1.dp, Color.White.copy(alpha = 0.7f), CircleShape).padding(4.dp)
            .background(Brush.linearGradient(listOf(scheme.surface.copy(alpha = 0.25f), scheme.primary.copy(alpha = 0.14f))), CircleShape),
        contentAlignment = Alignment.Center,
    ) { Text(text, fontSize = (size * 0.53f).sp, color = scheme.primary) }
}

@Composable
internal fun NodeSectionHeading(title: String, action: String, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(action, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable(onClick = onAction).padding(8.dp))
    }
}

@Composable
internal fun NodeLatencyPill(delay: Int?) {
    val tint = latencyColor(delay)
    Text(delay?.let { "ϟ " + it + "ms" } ?: "—", color = tint, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.background(tint.copy(alpha = 0.17f), RoundedCornerShape(9.dp)).padding(horizontal = 9.dp, vertical = 3.dp))
}

@Composable
internal fun NodeSignalBars(delay: Int?) {
    val strength = when { delay == null -> 0; delay <= 150 -> 3; delay <= 400 -> 2; else -> 1 }
    val tint = if (LocalGlass.current.dark) Color(0xFF4FEAFF) else Color(0xFF00AFC4)
    Row(Modifier.height(15.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(3) { index -> Box(Modifier.width(3.dp).height((6 + index * 4).dp).background(tint.copy(alpha = if (index < strength) 0.95f else 0.22f), RoundedCornerShape(2.dp))) }
    }
}

@Composable
internal fun NodeSubscriptionCard(subscription: Subscription, busy: Boolean, onManage: () -> Unit, onUpdate: () -> Unit) {
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(60_000); value = System.currentTimeMillis() } }
    val info = subscription.info
    val days = subscriptionRemainingDays(info?.expireEpochSeconds, now)
    val scheme = MaterialTheme.colorScheme
    YuyCard(Modifier.fillMaxWidth(), onClick = onManage, contentPadding = PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NodeOrb("◇", 48)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("我的订阅", "My subscriptions"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    GlassCapsule {
                        Row(Modifier.clickable(enabled = !busy, onClick = onUpdate).padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(YuyIcons.Refresh, null, Modifier.size(15.dp))
                            Text(tr("更新", "Update"), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Text(subscription.name + (days?.let { tr(" · 剩余 $it 天", " · $it days left") } ?: ""), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (info?.hasQuota == true) {
                    val usedFraction = (info.used.toDouble() / info.total).toFloat().coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().height(6.dp).background(scheme.primary.copy(alpha = 0.15f), CircleShape)) {
                        if (usedFraction > 0) Box(Modifier.fillMaxWidth(usedFraction).height(6.dp).background(Brush.horizontalGradient(listOf(Color(0xFF4855FF), Color(0xFF31E4DA))), CircleShape))
                    }
                    Text(tr("已用 ", "Used ") + formatBytes(info.used) + " / " + formatBytes(info.total), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                } else Text(tr("流量额度 —", "Quota —"), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                if (!subscription.enabled) Text(tr("已禁用", "Disabled"), color = scheme.error, style = MaterialTheme.typography.labelSmall)
                subscription.lastError?.takeIf { it.isNotBlank() }?.let { Text(it, color = scheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}
