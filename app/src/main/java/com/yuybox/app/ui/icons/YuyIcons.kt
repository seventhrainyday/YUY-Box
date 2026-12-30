package com.yuybox.app.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 应用自带的 Material 图标（Rounded 风格路径），避免依赖体积巨大的 material-icons-extended。
 * 路径数据来自 Material Design Icons（Apache-2.0）。
 */
object YuyIcons {
    val Notifications: ImageVector by lazy { build("Notifications", "M12,22c1.1,0 2,-0.9 2,-2h-4c0,1.1 0.9,2 2,2zM18,16v-5c0,-3.07 -1.63,-5.64 -4.5,-6.32V4c0,-0.83 -0.67,-1.5 -1.5,-1.5S10.5,3.17 10.5,4v0.68C7.64,5.36 6,7.92 6,11v5l-2,2v1h16v-1l-2,-2z") }
    val Person: ImageVector by lazy { build("Person", "M12,12c2.21,0 4,-1.79 4,-4s-1.79,-4 -4,-4 -4,1.79 -4,4 1.79,4 4,4zM12,14c-2.67,0 -8,1.34 -8,4v2h16v-2c0,-2.66 -5.33,-4 -8,-4z") }

    val Add: ImageVector by lazy { build("Add", "M19,13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z") }
    val ArrowDownward: ImageVector by lazy { build("ArrowDownward", "M20,12l-1.41,-1.41L13,16.17V4h-2v12.17l-5.58,-5.59L4,12l8,8 8,-8z") }
    val ArrowDropDown: ImageVector by lazy { build("ArrowDropDown", "M7,10l5,5 5,-5z") }
    val ArrowUpward: ImageVector by lazy { build("ArrowUpward", "M4,12l1.41,1.41L11,7.83V20h2V7.83l5.58,5.59L20,12l-8,-8 -8,8z") }
    val Article: ImageVector by lazy { build("Article", "M19,3H5C3.9,3 3,3.9 3,5v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2V5c0,-1.1 -0.9,-2 -2,-2zM14,17H7v-2h7v2zM17,13H7v-2h10v2zM17,9H7V7h10v2z") }
    val Check: ImageVector by lazy { build("Check", "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z") }
    val Close: ImageVector by lazy { build("Close", "M19,6.41L17.59,5 12,10.59 6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 12,13.41 17.59,19 19,17.59 13.41,12z") }
    val Cloud: ImageVector by lazy { build("Cloud", "M19.35,10.04C18.67,6.59 15.64,4 12,4 9.11,4 6.6,5.64 5.35,8.04 2.34,8.36 0,10.91 0,14c0,3.31 2.69,6 6,6h13c2.76,0 5,-2.24 5,-5 0,-2.64 -2.05,-4.78 -4.65,-4.96z") }
    val Delete: ImageVector by lazy { build("Delete", "M6,19c0,1.1 0.9,2 2,2h8c1.1,0 2,-0.9 2,-2V7H6v12zM19,4h-3.5l-1,-1h-5l-1,1H5v2h14V4z") }
    val Dns: ImageVector by lazy { build("Dns", "M20,13H4c-0.55,0 -1,0.45 -1,1v6c0,0.55 0.45,1 1,1h16c0.55,0 1,-0.45 1,-1v-6c0,-0.55 -0.45,-1 -1,-1zM7,19c-1.1,0 -2,-0.9 -2,-2s0.9,-2 2,-2 2,0.9 2,2 -0.9,2 -2,2zM20,3H4c-0.55,0 -1,0.45 -1,1v6c0,0.55 0.45,1 1,1h16c0.55,0 1,-0.45 1,-1V4c0,-0.55 -0.45,-1 -1,-1zM7,9c-1.1,0 -2,-0.9 -2,-2s0.9,-2 2,-2 2,0.9 2,2 -0.9,2 -2,2z") }
    val Edit: ImageVector by lazy { build("Edit", "M3,17.25V21h3.75L17.81,9.94l-3.75,-3.75L3,17.25zM20.71,7.04c0.39,-0.39 0.39,-1.02 0,-1.41l-2.34,-2.34c-0.39,-0.39 -1.02,-0.39 -1.41,0l-1.83,1.83 3.75,3.75 1.83,-1.83z") }
    val Home: ImageVector by lazy { build("Home", "M10,20v-6h4v6h5v-8h3L12,3 2,12h3v8z") }
    val Info: ImageVector by lazy { build("Info", "M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM13,17h-2v-6h2v6zM13,9h-2V7h2v2z") }
    val List: ImageVector by lazy { build("List", "M3,13h2v-2H3v2zM3,17h2v-2H3v2zM3,9h2V7H3v2zM7,13h14v-2H7v2zM7,17h14v-2H7v2zM7,7v2h14V7H7z") }
    val Lock: ImageVector by lazy { build("Lock", "M18,8h-1V6c0,-2.76 -2.24,-5 -5,-5S7,3.24 7,6v2H6c-1.1,0 -2,0.9 -2,2v10c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V10c0,-1.1 -0.9,-2 -2,-2zM12,17c-1.1,0 -2,-0.9 -2,-2s0.9,-2 2,-2 2,0.9 2,2 -0.9,2 -2,2zM15.1,8H8.9V6c0,-1.71 1.39,-3.1 3.1,-3.1s3.1,1.39 3.1,3.1v2z") }
    val Menu: ImageVector by lazy { build("Menu", "M3,18h18v-2H3v2zM3,13h18v-2H3v2zM3,6v2h18V6H3z") }
    val MoreVert: ImageVector by lazy { build("MoreVert", "M12,8c1.1,0 2,-0.9 2,-2s-0.9,-2 -2,-2 -2,0.9 -2,2 0.9,2 2,2zM12,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM12,16c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2z") }
    val Pause: ImageVector by lazy { build("Pause", "M6,19h4V5H6v14zM14,5v14h4V5h-4z") }
    val PlayArrow: ImageVector by lazy { build("PlayArrow", "M8,5v14l11,-7z") }
    val PowerSettingsNew: ImageVector by lazy { build("PowerSettingsNew", "M13,3h-2v10h2V3zM17.83,5.17l-1.42,1.42C17.99,7.86 19,9.81 19,12c0,3.87 -3.13,7 -7,7s-7,-3.13 -7,-7c0,-2.19 1.01,-4.14 2.58,-5.42L6.17,5.17C4.23,6.82 3,9.26 3,12c0,4.97 4.03,9 9,9s9,-4.03 9,-9c0,-2.74 -1.23,-5.18 -3.17,-6.83z") }
    val Refresh: ImageVector by lazy { build("Refresh", "M17.65,6.35C16.2,4.9 14.21,4 12,4c-4.42,0 -7.99,3.58 -7.99,8s3.57,8 7.99,8c3.73,0 6.84,-2.55 7.73,-6h-2.08c-0.82,2.33 -3.04,4 -5.65,4 -3.31,0 -6,-2.69 -6,-6s2.69,-6 6,-6c1.66,0 3.14,0.69 4.22,1.78L13,11h7V4l-2.35,2.35z") }
    val Search: ImageVector by lazy { build("Search", "M15.5,14h-0.79l-0.28,-0.27C15.41,12.59 16,11.11 16,9.5 16,5.91 13.09,3 9.5,3S3,5.91 3,9.5 5.91,16 9.5,16c1.61,0 3.09,-0.59 4.23,-1.57l0.27,0.28v0.79l5,4.99L20.49,19l-4.99,-5zM9.5,14C7.01,14 5,11.99 5,9.5S7.01,5 9.5,5 14,7.01 14,9.5 11.99,14 9.5,14z") }
    val Settings: ImageVector by lazy { build("Settings", "M19.14,12.94c0.04,-0.3 0.06,-0.61 0.06,-0.94c0,-0.32 -0.02,-0.64 -0.07,-0.94l2.03,-1.58c0.18,-0.14 0.23,-0.41 0.12,-0.61l-1.92,-3.32c-0.12,-0.22 -0.37,-0.29 -0.59,-0.22l-2.39,0.96c-0.5,-0.38 -1.03,-0.7 -1.62,-0.94L14.4,2.81c-0.04,-0.24 -0.24,-0.41 -0.48,-0.41h-3.84c-0.24,0 -0.43,0.17 -0.47,0.41L9.25,5.35C8.66,5.59 8.12,5.92 7.63,6.29L5.24,5.33c-0.22,-0.08 -0.47,0 -0.59,0.22L2.74,8.87C2.62,9.08 2.66,9.34 2.86,9.48l2.03,1.58C4.84,11.36 4.8,11.69 4.8,12s0.02,0.64 0.07,0.94l-2.03,1.58c-0.18,0.14 -0.23,0.41 -0.12,0.61l1.92,3.32c0.12,0.22 0.37,0.29 0.59,0.22l2.39,-0.96c0.5,0.38 1.03,0.7 1.62,0.94l0.36,2.54c0.05,0.24 0.24,0.41 0.48,0.41h3.84c0.24,0 0.44,-0.17 0.47,-0.41l0.36,-2.54c0.59,-0.24 1.13,-0.56 1.62,-0.94l2.39,0.96c0.22,0.08 0.47,0 0.59,-0.22l1.92,-3.32c0.12,-0.22 0.07,-0.47 -0.12,-0.61L19.14,12.94zM12,15.6c-1.98,0 -3.6,-1.62 -3.6,-3.6s1.62,-3.6 3.6,-3.6 3.6,1.62 3.6,3.6 -1.62,3.6 -3.6,3.6z") }
    val Share: ImageVector by lazy { build("Share", "M18,16.08c-0.76,0 -1.44,0.3 -1.96,0.77L8.91,12.7c0.05,-0.23 0.09,-0.46 0.09,-0.7s-0.04,-0.47 -0.09,-0.7l7.05,-4.11c0.54,0.5 1.25,0.81 2.04,0.81 1.66,0 3,-1.34 3,-3s-1.34,-3 -3,-3 -3,1.34 -3,3c0,0.24 0.04,0.47 0.09,0.7L8.04,9.81C7.5,9.31 6.79,9 6,9c-1.66,0 -3,1.34 -3,3s1.34,3 3,3c0.79,0 1.5,-0.31 2.04,-0.81l7.12,4.16c-0.05,0.21 -0.08,0.43 -0.08,0.65 0,1.61 1.31,2.92 2.92,2.92s2.92,-1.31 2.92,-2.92 -1.31,-2.92 -2.92,-2.92z") }
    val Speed: ImageVector by lazy { build("Speed", "M20.38,8.57l-1.23,1.85a8,8 0,0 1,-0.22 7.58H5.07A8,8 0,0 1,15.58 6.85l1.85,-1.23A10,10 0,0 0,3.35 19a2,2 0,0 0,1.72 1h13.85a2,2 0,0 0,1.74 -1,10 10,0 0,0 -0.27 -10.44zM10.59,15.41a2,2 0,0 0,2.83 0l5.66,-8.49 -8.49,5.66a2,2 0,0 0,0 2.83z") }
    val SwapVert: ImageVector by lazy { build("SwapVert", "M16,17.01V10h-2v7.01h-3L15,21l4,-3.99h-3zM9,3L5,6.99h3V14h2V6.99h3L9,3z") }
    val Tune: ImageVector by lazy { build("Tune", "M3,17v2h6v-2H3zM3,5v2h10V5H3zM13,21v-2h8v-2h-8v-2h-2v6h2zM7,9v2H3v2h4v2h2V9H7zM21,13v-2H11v2h10zM15,9h2V7h4V5h-4V3h-2v6z") }
    val Warning: ImageVector by lazy { build("Warning", "M1,21h22L12,2 1,21zM13,18h-2v-2h2v2zM13,14h-2v-4h2v4z") }

    val Globe: ImageVector by lazy {
        build("Globe", "M12,2A10,10 0 1,1 12,22A10,10 0 1,1 12,2Z" +
            "M12,4A8,8 0 1,0 12,20A8,8 0 1,0 12,4Z" +
            "M3,8H21V9.6H3ZM3,14.4H21V16H3Z" +
            "M12,2C6,6 6,18 12,22C18,18 18,6 12,2Z" +
            "M12,4C15.5,8 15.5,16 12,20C8.5,16 8.5,8 12,4Z")
    }
    val Direct: ImageVector by lazy {
        build("Direct", "M2,11H14L10,7L11.5,5.5L18,12L11.5,18.5L10,17L14,13H2ZM19,4H21V20H19Z")
    }

    private fun build(name: String, pathData: String): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .apply {
                path(fill = SolidColor(Color.Black)) { parsePathData(pathData) }
            }
            .build()

    private fun androidx.compose.ui.graphics.vector.PathBuilder.parsePathData(data: String) {
        val tokens = Regex("[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\\d*\\.\\d+|\\d+\\.?)(?:[eE][-+]?\\d+)?").findAll(data).map { it.value }.toList()
        var i = 0
        var cx = 0f; var cy = 0f; var sx = 0f; var sy = 0f
        var lastCmd = ' '
        fun num(): Float = tokens[i++].toFloat()
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.length == 1 && t[0].isLetter()) { lastCmd = t[0]; i++ }
            when (lastCmd) {
                'M' -> { cx = num(); cy = num(); sx = cx; sy = cy; moveTo(cx, cy); lastCmd = 'L' }
                'm' -> { cx += num(); cy += num(); sx = cx; sy = cy; moveTo(cx, cy); lastCmd = 'l' }
                'L' -> { cx = num(); cy = num(); lineTo(cx, cy) }
                'l' -> { cx += num(); cy += num(); lineTo(cx, cy) }
                'H' -> { cx = num(); lineTo(cx, cy) }
                'h' -> { cx += num(); lineTo(cx, cy) }
                'V' -> { cy = num(); lineTo(cx, cy) }
                'v' -> { cy += num(); lineTo(cx, cy) }
                'C' -> { val x1=num(); val y1=num(); val x2=num(); val y2=num(); val x=num(); val y=num(); curveTo(x1,y1,x2,y2,x,y); cx=x; cy=y }
                'c' -> { val x1=cx+num(); val y1=cy+num(); val x2=cx+num(); val y2=cy+num(); val x=cx+num(); val y=cy+num(); curveTo(x1,y1,x2,y2,x,y); cx=x; cy=y }
                'S' -> { val x2=num(); val y2=num(); val x=num(); val y=num(); reflectiveCurveTo(x2,y2,x,y); cx=x; cy=y }
                's' -> { val x2=cx+num(); val y2=cy+num(); val x=cx+num(); val y=cy+num(); reflectiveCurveTo(x2,y2,x,y); cx=x; cy=y }
                'Q' -> { val x1=num(); val y1=num(); val x=num(); val y=num(); quadTo(x1,y1,x,y); cx=x; cy=y }
                'q' -> { val x1=cx+num(); val y1=cy+num(); val x=cx+num(); val y=cy+num(); quadTo(x1,y1,x,y); cx=x; cy=y }
                'T' -> { val x=num(); val y=num(); reflectiveQuadTo(x,y); cx=x; cy=y }
                't' -> { val x=cx+num(); val y=cy+num(); reflectiveQuadTo(x,y); cx=x; cy=y }
                'A' -> { val rx=num(); val ry=num(); val rot=num(); val large=num()!=0f; val sweep=num()!=0f; val x=num(); val y=num(); arcTo(rx,ry,rot,large,sweep,x,y); cx=x; cy=y }
                'a' -> { val rx=num(); val ry=num(); val rot=num(); val large=num()!=0f; val sweep=num()!=0f; val x=cx+num(); val y=cy+num(); arcTo(rx,ry,rot,large,sweep,x,y); cx=x; cy=y }
                'Z', 'z' -> { close(); cx=sx; cy=sy; lastCmd = ' ' }
                else -> { i++ }
            }
        }
    }
}
