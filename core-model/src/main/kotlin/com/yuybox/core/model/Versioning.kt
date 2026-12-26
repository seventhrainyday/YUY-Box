package com.yuybox.core.model

/** 从 tag 的 versionName（去掉前缀 v）派生 versionCode：major*10000 + minor*100 + patch。 */
object Versioning {
    fun versionCodeFor(versionName: String): Int {
        val cleaned = versionName.trim().removePrefix("v").substringBefore('-').substringBefore('+')
        val parts = cleaned.split('.').mapNotNull { it.trim().toIntOrNull() }
        if (parts.isEmpty()) return 1
        val major = parts.getOrElse(0) { 0 }.coerceAtLeast(0)
        val minor = parts.getOrElse(1) { 0 }.coerceAtLeast(0)
        val patch = parts.getOrElse(2) { 0 }.coerceAtLeast(0)
        return major * 10_000 + minor * 100 + patch
    }
}
