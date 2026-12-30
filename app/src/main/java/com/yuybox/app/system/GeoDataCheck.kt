package com.yuybox.app.system

import com.yuybox.core.model.AppJson
import kotlinx.serialization.Serializable
import java.io.File

/** Kept outside the data fingerprint. Checking unchanged bytes must not restart a tunnel. */
@Serializable
data class GeoDataCheck(
    val version: String,
    val timeMs: Long,
    val path: GeoDataPath,
    val usedApi: Boolean = false,
    val usedMirror: Boolean = false,
) {
    internal fun save(filesDir: File) = GeoDataProvisioner.writeMarkerAtomically(
        File(filesDir, FILE), AppJson.encodeToString(serializer(), this),
    )

    companion object {
        internal const val FILE = ".geodata-last-success"
        internal fun read(filesDir: File, version: String): GeoDataCheck? = runCatching {
            val file = File(filesDir, FILE)
            if (!file.isFile || file.length() !in 1..2048L) return null
            AppJson.decodeFromString(serializer(), file.readText()).takeIf { it.version == version && it.timeMs > 0L }
        }.getOrNull()
    }
}

enum class GeoDataIssue { NETWORK, DISCONNECTED, INBOUND, DIRECT_MODE, SESSION_CHANGED, OTHER }

/** Machine-readable diagnostics for the collapsed status. Full messages remain redacted and opt-in. */
data class GeoDataFailure(
    val path: GeoDataPath,
    val issue: GeoDataIssue,
    val httpCode: Int? = null,
    val previousHttpCode: Int? = null,
)
