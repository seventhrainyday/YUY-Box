package com.yuybox.core.model

/** Legacy code for historical versions; new APKs use the shared CI build sequence in app/build.gradle.kts. */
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
