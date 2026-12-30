package com.yuybox.app.ui.screens

/** Live telemetry wins; unavailable and failed samples never become a successful measurement. */
internal fun measuredNodeLatency(live: Int?, url: Int?, tcp: Int?): Int? =
    live?.takeIf { it > 0 } ?: url?.takeIf { it > 0 } ?: tcp?.takeIf { it > 0 }

/** Country is shown only when the imported name explicitly supplies a flag, never guessed from IP. */
internal fun explicitNodeFlag(name: String): String {
    val codePoints = name.codePoints().toArray()
    for (index in 0 until codePoints.size - 1) {
        if (codePoints[index] in 0x1F1E6..0x1F1FF && codePoints[index + 1] in 0x1F1E6..0x1F1FF) {
            return String(codePoints, index, 2)
        }
    }
    return "◎"
}

/** No expiry information is not an expired subscription. */
internal fun subscriptionRemainingDays(expireEpochSeconds: Long?, nowMillis: Long): Long? =
    expireEpochSeconds?.takeIf { it > 0 }?.let { expiry ->
        val secondsLeft = expiry - nowMillis / 1000
        if (secondsLeft <= 0) 0 else (secondsLeft + 86_399) / 86_400
    }
