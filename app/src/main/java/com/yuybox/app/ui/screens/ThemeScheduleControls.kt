package com.yuybox.app.ui.screens

import android.app.TimePickerDialog
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.theme.LocalSchedule
import com.yuybox.app.ui.theme.SolarLocation
import com.yuybox.app.ui.theme.clockLabel
import com.yuybox.app.ui.theme.tr

@Composable
internal fun ThemeScheduleControls() {
    val state = LocalSchedule.current
    val value = state.schedule
    val context = LocalContext.current
    var editingLight by remember { mutableStateOf<Boolean?>(null) }
    var editingCity by remember { mutableStateOf(false) }
    var sameTime by remember { mutableStateOf(false) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(value.location == null, { state.set(value.copy(location = null)) }, { Text(tr("指定时间", "Fixed times")) })
        FilterChip(value.location != null, { editingCity = true }, { Text(tr("日落到日出", "Sunset to sunrise")) })
    }
    if (value.location == null) {
        Row(Modifier.fillMaxWidth()) {
            TextButton({ editingLight = true }, Modifier.weight(1f)) { Text(tr("浅色 ", "Light ") + clockLabel(value.lightAt)) }
            TextButton({ editingLight = false }, Modifier.weight(1f)) { Text(tr("深色 ", "Dark ") + clockLabel(value.darkAt)) }
        }
        if (sameTime) Text(tr("两个切换时间必须不同", "Choose two different times"), color = MaterialTheme.colorScheme.error)
    } else {
        val day = state.daylight
        val label = when (day.polarNight) {
            true -> tr("今日极夜", "Polar night today")
            false -> tr("今日极昼", "Midnight sun today")
            null -> tr("今日日落 ", "Sunset ") + clockLabel(day.end) + tr(" · 日出 ", " · Sunrise ") + clockLabel(day.start)
        }
        Text(label, style = MaterialTheme.typography.bodyMedium)
        TextButton({ editingCity = true }) { Text(tr("更改城市", "Change city") + "  " + value.location.latitude + ", " + value.location.longitude) }
    }
    editingLight?.let { light ->
        DisposableEffect(context, light) {
            val initial = if (light) value.lightAt else value.darkAt
            val picker = TimePickerDialog(context, { _, hour, minute ->
                val picked = hour * 60 + minute
                sameTime = picked == (if (light) value.darkAt else value.lightAt)
                if (!sameTime) state.set(if (light) value.copy(lightAt = picked) else value.copy(darkAt = picked))
            }, initial / 60, initial % 60, true)
            picker.setOnDismissListener { editingLight = null }
            picker.show()
            onDispose { picker.setOnDismissListener(null); picker.dismiss() }
        }
    }
    if (editingCity) CityDialog(value.location, { editingCity = false }) { location ->
        sameTime = false
        state.set(value.copy(location = location))
        editingCity = false
    }
}

@Composable
private fun CityDialog(initial: SolarLocation?, close: () -> Unit, save: (SolarLocation) -> Unit) {
    var latitude by remember { mutableStateOf(initial?.latitude?.toString().orEmpty()) }
    var longitude by remember { mutableStateOf(initial?.longitude?.toString().orEmpty()) }
    val point = SolarLocation.parse(latitude, longitude)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(tr("选择日落位置", "Choose a sunset location")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("选择城市或输入大致坐标。只保存在本机，按设备时区估算日出日落时间。", "Choose a city or enter approximate coordinates. Stored only here. Estimates use the device time zone."))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        tr("北京", "Beijing") to SolarLocation(39.9, 116.4),
                        tr("上海", "Shanghai") to SolarLocation(31.2, 121.5),
                        tr("广州", "Guangzhou") to SolarLocation(23.1, 113.3),
                        tr("深圳", "Shenzhen") to SolarLocation(22.5, 114.1),
                        tr("成都", "Chengdu") to SolarLocation(30.7, 104.1),
                        tr("香港", "Hong Kong") to SolarLocation(22.3, 114.2),
                        tr("台北", "Taipei") to SolarLocation(25.0, 121.6),
                    ).forEach { (name, city) ->
                        FilterChip(point == city, {
                            latitude = city.latitude.toString()
                            longitude = city.longitude.toString()
                        }, { Text(name) })
                    }
                }
                OutlinedTextField(latitude, { latitude = it }, label = { Text(tr("纬度，北正南负 (±90)", "Latitude, north positive (±90)")) }, singleLine = true)
                OutlinedTextField(longitude, { longitude = it }, label = { Text(tr("经度，东正西负 (±180)", "Longitude, east positive (±180)")) }, singleLine = true)
            }
        },
        confirmButton = { TextButton({ point?.let(save) }, enabled = point != null) { Text(tr("确认", "Confirm")) } },
        dismissButton = { TextButton(close) { Text(tr("取消", "Cancel")) } },
    )
}
