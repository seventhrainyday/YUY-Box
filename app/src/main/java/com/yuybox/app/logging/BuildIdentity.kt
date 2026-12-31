package com.yuybox.app.logging

import com.yuybox.app.BuildConfig

/** Version numbers alone cannot identify successive APKs from a maintenance branch. */
object BuildIdentity {
    val current: String
        get() = describe(BuildConfig.SOURCE_REVISION, BuildConfig.SOURCE_DIRTY, BuildConfig.BUILD_TYPE)

    internal fun describe(revision: String, dirty: Boolean, buildType: String): String {
        val verified = revision.length == 40 && revision.all { it in '0'..'9' || it in 'a'..'f' }
        val source = when {
            !verified -> "unverified"
            dirty -> "modified"
            else -> "clean"
        }
        val type = buildType.takeIf { it == "debug" || it == "release" } ?: "unknown"
        return "revision=${if (verified) revision else "unknown"} buildType=$type source=$source"
    }
}
