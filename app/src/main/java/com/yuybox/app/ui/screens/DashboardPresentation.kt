package com.yuybox.app.ui.screens

import com.yuybox.app.ui.theme.formatDuration
import com.yuybox.app.ui.state.UiState
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.RuntimeModeUi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.material3.ColorScheme

/** No clock is shown until the service supplies a valid start timestamp. */
internal fun dashboardUptime(connected: Boolean, startedAt: Long, now: Long): String =
    if (connected && startedAt > 0 && now >= startedAt) formatDuration(now - startedAt) else "—"

/** Reserve the header, expanded status/traffic labels, selectors, spacing and full power halo.
 * Keep a readable chart and allow scrolling on very small displays and with large fonts. */
internal fun dashboardChartHeight(availableDp: Int, headerDp: Int = 50) =
    (availableDp - 655 - (headerDp - 50).coerceAtLeast(0)).coerceIn(40, 94)

internal fun dashboardShowsNode(direct: Boolean, chain: Boolean, connected: Boolean,
    pending: Boolean, selectedName: String?, connectedName: String): Boolean =
    !direct && !chain && !selectedName.isNullOrBlank() && (!connected || (!pending && selectedName == connectedName))

internal fun dashboardEngine(ui: UiState, running: KernelEngine?): KernelEngine = RuntimeModeUi.rootEngine(ui.rootStatus) ?:
    running?.takeUnless { ui.rootStatus.blocksVpn } ?: EngineSelection.resolve(
    ConfigRequest(ui.profiles, ui.groups, ui.rules, ui.settings.selectedProfileId, ui.settings),
)

/** This request originates from the host, which Mihomo and Xray exclude to avoid routing loops. */
internal fun dashboardProbeUsesVpn(ui: UiState, running: KernelEngine): Boolean =
    ui.serviceStatus == ConnectionStatus.STARTED && ui.connectedServiceMode == ServiceMode.VPN.name &&
        running == KernelEngine.SING_BOX

internal fun dashboardNodeLabel(name: String, direct: String, block: String) = when (name) {
    "direct" -> direct
    "block" -> block
    else -> name.ifBlank { "—" }
}

internal class TrafficColors(scheme: ColorScheme) {
    val upload: Color = scheme.tertiary
    val download: Color = scheme.primary
}

/** Keep the neon rim bright, with a deeper fill behind the selected label. */
internal fun dashboardSegmentFill(scheme: ColorScheme, dark: Boolean): List<Color> =
    listOf(scheme.primary, scheme.tertiary).map { color ->
        if (dark) color.copy(alpha = .34f).compositeOver(scheme.background) else color
    }
