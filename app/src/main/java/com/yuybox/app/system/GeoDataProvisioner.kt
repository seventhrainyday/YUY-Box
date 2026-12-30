package com.yuybox.app.system

import android.content.Context
import com.yuybox.app.logging.PersistentLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** geodata 是否可用（供设置页显示；不触发网络，默认也不做全量哈希）。 */
enum class GeoDataState { MISSING, READY, INVALID }

data class GeoDataStatus(
    val state: GeoDataState,
    val version: String? = null,
    val dataDate: String? = null,
    val updatedAtMs: Long? = null,
    val source: String? = null,
    val detail: String? = null,
)

internal data class GeoDataMeta(
    val version: String,
    val dataDate: String,
    val updatedAtMs: Long,
    val geositeSha256: String,
    val geoipSha256: String,
    // The installed GeoSite hash always covers the final bytes, including any GFW supplement.
    val baseGeositeSha256: String = geositeSha256,
    val gfwSourceSha256: String? = null,
)

/** 未知/不认识的 `.geodata-version` 标记（例如被清空或来自其它版本）：触发在线自愈而不是卡死。 */
class GeoDataUnknownMarkerException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** `.geodata-version` 标记与 `.geodata-meta` 的共同判定（纯逻辑，可 JVM 单测）。 */
internal enum class GeoDataMarkerKind {
    /** 没有版本标记：新装或上次供应被中断。 */
    MISSING,

    /** 标记是当前 [GeoDataProvisioner.VERSION]，或与 `.geodata-meta` 的 version 一致：按 SHA256 严格校验。 */
    KNOWN,

    /** 标记非空但版本不识别且没有匹配的 meta：允许通过在线自愈重建。 */
    UNKNOWN,
}

/** ensureLocked 失败后的处置（纯逻辑，可 JVM 单测）。 */
internal enum class GeoDataRecovery {
    /** 无 marker（新装/上次中断）：走在线首次下载。 */
    FIRST_DOWNLOAD,

    /** 未知 marker：走在线自愈（下载校验通过才替换；失败保留旧数据并给出明确提示）。 */
    SELF_HEAL_ONLINE,

    /** 已知 marker 但校验失败：原样抛出（fail-closed，不得被在线自愈掩盖）。 */
    FAIL_CLOSED,
}

/**
 * geodata 供应器（Mihomo/Xray 共用的 geosite.dat/geoip.dat）：
 *
 * 1.0.15 起 APK 不再打包 27MB 的 .dat（app/build.gradle.kts 的
 * `androidResources.ignoreAssetsPatterns.add("geodata")`）：
 * - 已安装的数据用 `.geodata-version`（版本）+ `.geodata-meta`（SHA256/数据日期）描述；
 *   每次启动都对主文件做真实 SHA256 校验，主文件缺失/损坏 fail-closed，不静默回退。
 * - mihomo/ 副本按 SHA256 校验（不是只看长度 > 0）；缺失/损坏时从已校验的主文件原子重装（自愈）。
 * - 有标记但主文件校验失败：拒绝启动（不自动覆盖，保留取证现场），用户可在设置页手动更新。
 * - 无标记且无内置资产（正常新安装）：按需首次下载（默认直连，可经代理），下载先校验 SHA256 + 结构后原子替换；
 *   离线/下载失败时抛出带明确指引的异常，Mihomo/Xray 不启动，绝不静默直连。
 * - 未知标记（版本不识别且 `.geodata-meta` 不匹配）：不是「已知数据损坏」，允许走在线自愈重建；
 *   下载校验通过才替换，失败保留旧数据并给出明确提示（[GeoDataRecovery.SELF_HEAL_ONLINE]）。
 * - 1.0.15 首装兜底：调用方（YuyVpnService）用 [configRequiresGeoData] 判断当前配置是否引用 geosite/geoip；
 *   不引用时不强制 ensure/下载，允许离线启动；引用则必须 ensure 且缺失/损坏明确失败（不能 fail-open）。
 * - 旧版本（1.0.7–1.0.14）已解压的 `.geodata-version == VERSION` 数据继续可用，
 *   升级后无需联网（保留 [VERSION]/[GEOSITE_SHA256]/[GEOIP_SHA256] 的兼容校验）。
 *
 * 仓库内 `app/src/main/assets/geodata/` 下的 `.dat` 仍保留给 scripts/fetch-geodata.sh、
 * scripts/validate-kernel-configs.sh 与 JVM 单测使用，只是不进入 APK。
 */
object GeoDataProvisioner {
    const val VERSION = "xray-v26.9.30-geodata-20261227"

    /** 仓库参考资产（VERSION 对应）的数据日期，用于旧版本已解压数据的日期显示。 */
    const val DATA_DATE = "2026-12-27"

    internal const val GEOSITE_FILE = "geosite.dat"
    internal const val GEOIP_FILE = "geoip.dat"
    private const val GEOSITE_ASSET = "geodata/geosite.dat"
    private const val GEOIP_ASSET = "geodata/geoip.dat"
    internal const val MARKER_FILE = ".geodata-version"
    internal const val META_FILE = ".geodata-meta"
    internal const val MIHOMO_DIR = "mihomo"
    const val GEOSITE_SHA256 = "51211fde21696bbde05d1102f47f586261e98987a3cae23f7dd1cd742c62c2d2"
    const val GEOIP_SHA256 = "3cf2236c19063c1c80803368cca5ff589c5033129fdf9ba154230c689b81fc2a"

    const val MISSING_HINT =
        "尚未下载 GeoIP/GeoSite 数据，而当前配置引用了 geosite/geoip 规则。请联网后在「设置 → GeoIP/GeoSite 数据」点击更新；" +
            "未就绪时拒绝启动 Mihomo/Xray（不会回退直连）。若配置不使用 geo 规则，可不依赖 geodata 直接启动。"

    /** 未知 marker 在线自愈失败时的明确提示（旧数据保留，不静默覆盖）。 */
    const val UNKNOWN_MARKER_HINT =
        "无法识别的 geodata 版本标记（.geodata-version 与 .geodata-meta 不匹配），已尝试通过在线更新自愈但未成功；" +
            "旧数据已保留（不会静默覆盖）。请联网后在「设置 → GeoIP/GeoSite 数据」点击更新；" +
            "未就绪时拒绝启动 Mihomo/Xray（不会回退直连）。"

    /**
     * 配置文本是否真的引用了 geodata（Mihomo 的 `GEOSITE,` / `GEOIP,` 规则、`geosite:` / `geoip:` 列出项，
     * Xray 的 `"geosite:..."` / `"geoip:..."`）。只匹配独立 token，不会把 `geodata-mode`、`geo-auto-update`
     * 或名字里带 geo 的节点当成引用。
     *
     * 1.0.15 首装兜底：配置不引用 geodata 时启动流程不强制 ensure/在线下载（离线也能启动 Mihomo/Xray）；
     * 一旦配置引用（例如 bypassCn 或用户 GEOSITE/GEOIP 规则）则必须走 ensure，缺失/损坏明确失败（不回退直连）。
     */
    fun configRequiresGeoData(config: String): Boolean = GEO_REFERENCE.containsMatchIn(config)

    private val GEO_REFERENCE = Regex("""(?i)(?<![a-z0-9_-])(geosite|geoip)(?![a-z0-9_-])""")

    // Generated Mihomo route (including NOT/OR), Mihomo DNS policy, Xray route or DNS list.
    private val GFW_REFERENCE = Regex("""(?i)(?<![a-z0-9_-])geosite[:,]gfw(?![a-z0-9!._-])""")
    internal fun configRequiresGfw(config: String): Boolean = GFW_REFERENCE.containsMatchIn(config)

    /**
     * `.geodata-version` / `.geodata-meta` 判定（纯逻辑，供 JVM 单测）：
     * - marker 为空 → [GeoDataMarkerKind.MISSING]（新装/上次中断，走首次下载）；
     * - marker == [VERSION]，或与 meta 的 version 一致 → [GeoDataMarkerKind.KNOWN]（严格校验，损坏 fail-closed）；
     * - 其余（版本不识别且 meta 不匹配）→ [GeoDataMarkerKind.UNKNOWN]（可走在线自愈）。
     */
    internal fun markerKind(markerText: String, meta: GeoDataMeta?, version: String = VERSION): GeoDataMarkerKind {
        val text = markerText.trim()
        if (text.isEmpty()) return GeoDataMarkerKind.MISSING
        if (text == version || meta?.version == text) return GeoDataMarkerKind.KNOWN
        return GeoDataMarkerKind.UNKNOWN
    }

    /**
     * 供应失败后的处置（纯逻辑，供 JVM 单测）：
     * 未知 marker → 在线自愈；已知 marker（VERSION 或 meta 版本匹配）→ 原样抛出（fail-closed，不得被自愈掩盖）；
     * 无 marker → 在线首次下载。
     */
    internal fun recoveryFor(markerText: String, meta: GeoDataMeta?): GeoDataRecovery =
        when (markerKind(markerText, meta)) {
            GeoDataMarkerKind.MISSING -> GeoDataRecovery.FIRST_DOWNLOAD
            GeoDataMarkerKind.UNKNOWN -> GeoDataRecovery.SELF_HEAL_ONLINE
            GeoDataMarkerKind.KNOWN -> GeoDataRecovery.FAIL_CLOSED
        }

    private val lock = GeoDataTransaction.lock

    /**
     * 启动前 geodata 供应/校验（调用方只在配置引用了 geo 规则时调用，见 [configRequiresGeoData]）。
     * [proxyRoute] 为 null 表示首次下载走直连；非 null 时每次下载前解析（默认直连 / 可经代理 / 明确失败）。
     */
    fun ensure(context: Context, includeGfw: Boolean = false, proxyRoute: (() -> GeoDataProxyRoute)? = null) {
        synchronized(lock) {
            GeoDataTransaction.recover(context.filesDir) { level, message -> PersistentLog.append(level, message) }
            val assets = context.assets
            ensureWith(
                filesDir = context.filesDir,
                openAsset = { path: String -> assets.open(path) },
                onlineUpdate = { dir ->
                    GeoDataUpdater(
                        filesDir = dir,
                        transport = OkHttpGeoDataTransport(com.yuybox.app.sub.SubscriptionHttpClients.direct(context)),
                        log = { level, message -> PersistentLog.append(level, message) },
                        proxyRoute = proxyRoute,
                    ).updateBlocking(includeGfw)
                },
                onProvisioned = { PersistentLog.append("INFO", it) },
                onFailed = { PersistentLog.append("ERROR", it) },
                onLog = { level, message -> PersistentLog.append(level, message) },
            )
            // A verified installation from an earlier version may have only the stock DLC.
            if (includeGfw) check(GeoDataFormat.codes(File(context.filesDir, GEOSITE_FILE))?.contains("gfw") == true) {
                "当前 GeoSite 缺少 GFW，请在分流模板中选择极简（GFW）并更新 GeoIP / GeoSite + GFW"
            }
        }
    }

    /**
     * [ensure] 的可测实现（不依赖 Android Context/AssetManager/PersistentLog；
     * [onlineUpdate] 对应生产环境的 [GeoDataUpdater.updateBlocking]）：
     * - 已知 marker（== [VERSION] 或与 `.geodata-meta` 的 version 一致）：严格校验，
     *   主数据损坏直接 fail-closed 抛出，绝不被在线自愈掩盖（见 [recoveryFor]）；
     * - 未知 marker（版本不识别且 meta 不匹配）：先试内置资产，失败则走在线自愈
     *   （下载校验通过才替换；失败保留旧数据并给出明确提示）；
     * - 无 marker（新装/上次中断）：先试内置资产，失败则走在线首次下载。
     */
    internal fun ensureWith(
        filesDir: File,
        openAsset: (String) -> InputStream,
        onlineUpdate: (File) -> GeoDataUpdateResult,
        geositeSha256: String = GEOSITE_SHA256,
        geoipSha256: String = GEOIP_SHA256,
        onProvisioned: (String) -> Unit = {},
        onFailed: (String) -> Unit = {},
        onLog: (String, String) -> Unit = { _, _ -> },
    ) = synchronized(lock) {
        GeoDataTransaction.recover(filesDir, onLog)
        val markerText = readMarkerText(filesDir)
        val meta = readMeta(filesDir)
        val recovery = recoveryFor(markerText, meta)

        if (recovery == GeoDataRecovery.FAIL_CLOSED) {
            // 已知 marker：每次启动严格校验（含 meta 版本），主数据损坏 fail-closed，不静默覆盖、不走自愈。
            ensureLocked(
                filesDir = filesDir,
                openAsset = openAsset,
                geositeSha256 = geositeSha256,
                geoipSha256 = geoipSha256,
                onProvisioned = onProvisioned,
                onFailed = onFailed,
            )
            return@synchronized
        }

        val ignoreFailed: (String) -> Unit = {}
        val logUnknownMarker: (Throwable) -> Unit = { t ->
            onLog(
                "WARN",
                "[geodata] unknown marker '${markerText.take(48)}' not recognized " +
                    "(${t.javaClass.simpleName}); attempting self-heal via online update",
            )
        }
        var assetError: Throwable? = null
        try {
            // 未知 marker / 无 marker：先试内置资产（开发构建、旧包可能仍打包 .dat）。
            ensureLocked(
                filesDir = filesDir,
                openAsset = openAsset,
                geositeSha256 = geositeSha256,
                geoipSha256 = geoipSha256,
                onProvisioned = onProvisioned,
                // 1.0.15 起 APK 默认不含 .dat，这里的“资产缺失”是正常情况，先不记 ERROR；
                // 只有在线更新也失败时才由下方统一记录并提示。
                onFailed = if (recovery == GeoDataRecovery.FIRST_DOWNLOAD) ignoreFailed else onFailed,
            )
            return@synchronized
        } catch (e: GeoDataUnknownMarkerException) {
            // 未知 marker（版本不识别且 meta 不匹配）：ensureLocked 原样抛出的专用异常 → 在线自愈。
            assetError = e
            if (recovery != GeoDataRecovery.SELF_HEAL_ONLINE) throw e
            logUnknownMarker(e)
        } catch (t: Throwable) {
            assetError = t
            if (recovery == GeoDataRecovery.SELF_HEAL_ONLINE) logUnknownMarker(t)
        }

        val summary = onlineUpdate(filesDir)
        if (!summary.success) {
            val proxyHint = if (summary.message.contains("经代理") || summary.message.contains("proxy", ignoreCase = true)) {
                "；提示：新装首次下载若已开启「经代理更新」，需要先连接代理且本地入站开启；" +
                    "可先在设置关闭经代理改用直连下载，或临时切换到 sing-box（不依赖 geodata）连接成功后再更新"
            } else {
                ""
            }
            val hint = if (recovery == GeoDataRecovery.SELF_HEAL_ONLINE) UNKNOWN_MARKER_HINT else MISSING_HINT
            val message = "$hint（下载失败：${summary.message}）$proxyHint"
            onLog("ERROR", "[geodata] $message")
            throw IllegalStateException(message, assetError)
        }
        // 下载成功后再按 marker/meta 严格校验一次；失败即抛出（fail-closed）。
        ensureLocked(
            filesDir = filesDir,
            openAsset = openAsset,
            geositeSha256 = geositeSha256,
            geoipSha256 = geoipSha256,
            onProvisioned = onProvisioned,
            onFailed = onFailed,
        )
    }

    /**
     * 可单测的供应入口（不依赖 Android Context/AssetManager）：
     * - 已有 marker：若 `.geodata-meta` 与 marker 版本一致，按 meta 的 SHA256 校验主文件；
     *   若 marker == [VERSION]，按传入的（默认常量）SHA256 校验主文件；主文件失败抛错且不覆盖，
     *   mihomo 副本缺失/哈希不符时从已校验的 files 主文件原子重装（自愈）。
     * - marker 缺失/版本不识别：从内置资产复制到临时文件并校验 SHA256，通过后才原子替换目标；
     *   未知 marker（版本不识别且 meta 不匹配）重建失败时抛 [GeoDataUnknownMarkerException]
     *   （**原样抛出，不包装**），ensure() 据此走在线自愈。
     * - 其余任一步失败抛 IllegalStateException，调用方必须拒绝启动 Mihomo/Xray（fail-closed）。
     */
    internal fun ensureLocked(
        filesDir: File,
        openAsset: (String) -> InputStream,
        geositeSha256: String = GEOSITE_SHA256,
        geoipSha256: String = GEOIP_SHA256,
        onProvisioned: (String) -> Unit = {},
        onFailed: (String) -> Unit = {},
    ) {
        try {
            ensureOrThrow(filesDir, openAsset, geositeSha256, geoipSha256, onProvisioned)
        } catch (e: GeoDataUnknownMarkerException) {
            // 未知 marker：不包成普通 IllegalStateException，ensure() 才能识别并走在线自愈（见 [recoveryFor]）。
            runCatching {
                onFailed("[geodata] failed to provision bundled geodata: ${e.javaClass.name}: ${e.message}")
            }
            throw e
        } catch (t: Throwable) {
            runCatching {
                onFailed("[geodata] failed to provision bundled geodata: ${t.javaClass.name}: ${t.message}")
            }
            throw IllegalStateException(
                "geodata 未就绪或被篡改（Mihomo/Xray 需要 geosite.dat/geoip.dat；" +
                    "可在 设置 → GeoIP/GeoSite 数据 在线更新）：${t.message}",
                t,
            )
        }
    }

    private fun ensureOrThrow(
        filesDir: File,
        openAsset: (String) -> InputStream,
        geositeSha256: String,
        geoipSha256: String,
        onProvisioned: (String) -> Unit,
    ) {
        val mihomoDir = File(filesDir, MIHOMO_DIR)
        val marker = File(filesDir, MARKER_FILE)
        val markerText = readMarkerText(filesDir)
        val meta = readMeta(filesDir)
        val kind = markerKind(markerText, meta)

        if (kind == GeoDataMarkerKind.KNOWN) {
            val expected = when {
                meta != null && meta.version == markerText -> {
                    // 在线更新写入的数据：按 meta 记录的 SHA256 校验主文件。
                    meta.geositeSha256 to meta.geoipSha256
                }
                else -> {
                    // 1.0.7–1.0.14 解压的内置数据：继续按固定常量校验，升级后离线可用。
                    geositeSha256 to geoipSha256
                }
            }
            ensureExistingOrThrow(filesDir, expected.first, expected.second, onProvisioned)
            return
        }

        // 无 marker（新装/上次中断）或未知 marker（版本不识别且 meta 不匹配）：
        // 回退到内置资产重装路径（旧构建/开发包可能仍打包 .dat）。
        try {
            reprovisionFromBundledAssets(
                filesDir,
                mihomoDir,
                marker,
                openAsset,
                geositeSha256,
                geoipSha256,
                onProvisioned,
            )
        } catch (t: Throwable) {
            if (kind == GeoDataMarkerKind.UNKNOWN) {
                // 未知 marker 且内置资产不可用（1.0.15 APK 默认无资产）/校验失败：不能卡死，
                // 抛专用异常让 ensure() 走在线自愈；下载校验通过才替换，失败保留旧数据。
                throw GeoDataUnknownMarkerException(
                    "无法识别的 geodata 版本标记 '${markerText.take(48)}'（版本不识别且 .geodata-meta 不匹配），" +
                        "内置资产也无法重建：${t.message}",
                    t,
                )
            }
            throw t
        }
    }

    /** 无 marker / 未知 marker：从内置资产重装四个目标文件并最后原子写 marker。 */
    private fun reprovisionFromBundledAssets(
        filesDir: File,
        mihomoDir: File,
        marker: File,
        openAsset: (String) -> InputStream,
        geositeSha256: String,
        geoipSha256: String,
        onProvisioned: (String) -> Unit,
    ) {
        // 崩溃可能留下上次的临时文件；只清理本供应器自己的 .tmp 名称，不碰目标文件和其他文件。
        cleanupStaleTempFiles(filesDir)
        cleanupStaleTempFiles(mihomoDir)
        if (!mihomoDir.isDirectory && !mihomoDir.mkdirs()) {
            throw IOException("无法创建目录：$mihomoDir")
        }
        // 资产先写临时文件并验 SHA256，校验通过后才原子替换目标；损坏资产不会覆盖现有目标。
        installAsset(openAsset, GEOSITE_ASSET, File(filesDir, GEOSITE_FILE), geositeSha256, "assets/$GEOSITE_ASSET")
        installAsset(openAsset, GEOIP_ASSET, File(filesDir, GEOIP_FILE), geoipSha256, "assets/$GEOIP_ASSET")
        installFromFile(
            File(filesDir, GEOSITE_FILE),
            File(mihomoDir, GEOSITE_FILE),
            geositeSha256,
            "$MIHOMO_DIR/$GEOSITE_FILE",
        )
        installFromFile(
            File(filesDir, GEOIP_FILE),
            File(mihomoDir, GEOIP_FILE),
            geoipSha256,
            "$MIHOMO_DIR/$GEOIP_FILE",
        )
        // marker 最后原子写入：任何中断都留下旧/缺失 marker，下次启动重新完整供应并校验。
        writeMarkerAtomically(marker, VERSION)
        runCatching {
            onProvisioned(
                "[geodata] provisioned offline geodata: geosite=${File(filesDir, GEOSITE_FILE).length()} " +
                    "geoip=${File(filesDir, GEOIP_FILE).length()} version=$VERSION",
            )
        }
    }

    /**
     * 已有版本标记时的校验（1.0.15 副本自愈）：
     * - files/ 主文件（geosite.dat/geoip.dat）按 SHA256 严格校验；缺失/损坏一律 fail-closed，
     *   明确提示文件名与处理方式，不静默覆盖现场。
     * - mihomo/ 副本按 SHA256（不是只看长度 > 0）比对；缺失或哈希不符时从已校验的主文件
     *   原子重装（同目录临时文件 → 校验 → ATOMIC_MOVE），自愈成功后记 INFO 日志。
     */
    private fun ensureExistingOrThrow(
        filesDir: File,
        geositeSha256: String,
        geoipSha256: String,
        onProvisioned: (String) -> Unit,
    ) {
        val mihomoDir = File(filesDir, MIHOMO_DIR)
        val mainGeosite = File(filesDir, GEOSITE_FILE)
        val mainGeoip = File(filesDir, GEOIP_FILE)
        verifyOrThrow(mainGeosite, geositeSha256, GEOSITE_FILE)
        verifyOrThrow(mainGeoip, geoipSha256, GEOIP_FILE)
        val healedGeosite = healMihomoCopyOrThrow(
            mainGeosite,
            File(mihomoDir, GEOSITE_FILE),
            geositeSha256,
            "$MIHOMO_DIR/$GEOSITE_FILE",
        )
        val healedGeoip = healMihomoCopyOrThrow(
            mainGeoip,
            File(mihomoDir, GEOIP_FILE),
            geoipSha256,
            "$MIHOMO_DIR/$GEOIP_FILE",
        )
        if (healedGeosite || healedGeoip) {
            val names = buildList {
                if (healedGeosite) add("$MIHOMO_DIR/$GEOSITE_FILE")
                if (healedGeoip) add("$MIHOMO_DIR/$GEOIP_FILE")
            }
            runCatching {
                onProvisioned(
                    "[geodata] restored mihomo copies from files main data: ${names.joinToString(",")} " +
                        "geosite=$geositeSha256 geoip=$geoipSha256",
                )
            }
        }
    }

    private fun healMihomoCopyOrThrow(
        source: File,
        copy: File,
        expectedSha256: String,
        label: String,
    ): Boolean {
        if (copy.isFile && copy.length() > 0L) {
            val actual = runCatching { sha256Hex(copy) }.getOrNull()
            if (actual != null && actual.equals(expectedSha256, ignoreCase = true)) return false
        }
        // 主文件已通过 SHA256 校验：从主文件原子重装副本（写入临时文件 → 再校验 SHA256 → 替换）。
        installFromFile(source, copy, expectedSha256, label)
        return true
    }

    /** 设置页/状态展示（不联网、不做全量哈希）。 */
    fun status(context: Context): GeoDataStatus = status(context.filesDir, verifySha = false)

    internal fun status(filesDir: File, verifySha: Boolean = false): GeoDataStatus = synchronized(lock) {
        try {
            GeoDataTransaction.recover(filesDir)
        } catch (_: Exception) {
            return@synchronized GeoDataStatus(GeoDataState.INVALID, detail = "geodata 中断事务恢复失败，已保留备份，请重试更新")
        }
        statusLocked(filesDir, verifySha)
    }

    private fun statusLocked(filesDir: File, verifySha: Boolean): GeoDataStatus {
        val markerText = readMarkerText(filesDir)
        val meta = readMeta(filesDir)
        val targets = listOf(
            File(filesDir, GEOSITE_FILE),
            File(filesDir, GEOIP_FILE),
            File(File(filesDir, MIHOMO_DIR), GEOSITE_FILE),
            File(File(filesDir, MIHOMO_DIR), GEOIP_FILE),
        )
        val anyTarget = targets.any { it.isFile && it.length() > 0L }

        if (markerText.isEmpty()) {
            return if (!anyTarget) {
                GeoDataStatus(
                    GeoDataState.MISSING,
                    detail = "尚未下载（仅在配置引用 geosite/geoip 规则时需要联网更新；未引用可直接启动）",
                )
            } else {
                GeoDataStatus(GeoDataState.MISSING, detail = "geodata 版本标记缺失，需要重新更新")
            }
        }

        val version: String
        val dataDate: String?
        val updatedAt: Long?
        val geositeSha256: String
        val geoipSha256: String
        val source: String
        if (meta != null && meta.version == markerText) {
            version = meta.version
            dataDate = meta.dataDate
            updatedAt = meta.updatedAtMs
            geositeSha256 = meta.geositeSha256
            geoipSha256 = meta.geoipSha256
            source = if (meta.gfwSourceSha256 == null) "在线更新" else "在线更新（V2fly + MetaCubeX GFW）"
        } else if (markerText == VERSION) {
            version = VERSION
            dataDate = DATA_DATE
            updatedAt = null
            geositeSha256 = GEOSITE_SHA256
            geoipSha256 = GEOIP_SHA256
            source = "APK 内置（旧版升级数据）"
        } else {
            return GeoDataStatus(
                GeoDataState.INVALID,
                version = markerText,
                detail = "无法识别的 geodata 版本标记，请重新更新数据",
            )
        }

        val missing = targets.filter { !it.isFile || it.length() <= 0L }
        if (missing.isNotEmpty()) {
            return GeoDataStatus(
                GeoDataState.INVALID,
                version = version,
                dataDate = dataDate,
                updatedAtMs = updatedAt,
                source = source,
                detail = "geodata 文件缺失：${missing.joinToString("、") { it.name }}",
            )
        }
        if (verifySha) {
            try {
                verifyAll(filesDir, geositeSha256, geoipSha256)
            } catch (t: Throwable) {
                return GeoDataStatus(
                    GeoDataState.INVALID,
                    version = version,
                    dataDate = dataDate,
                    updatedAtMs = updatedAt,
                    source = source,
                    detail = t.message ?: "geodata SHA256 校验失败",
                )
            }
        }
        return GeoDataStatus(
            GeoDataState.READY,
            version = version,
            dataDate = dataDate,
            updatedAtMs = updatedAt,
            source = source,
        )
    }

    internal fun verifyAll(filesDir: File, geositeSha256: String, geoipSha256: String) {
        val mihomoDir = File(filesDir, MIHOMO_DIR)
        verifyOrThrow(File(filesDir, GEOSITE_FILE), geositeSha256, GEOSITE_FILE)
        verifyOrThrow(File(filesDir, GEOIP_FILE), geoipSha256, GEOIP_FILE)
        verifyOrThrow(File(mihomoDir, GEOSITE_FILE), geositeSha256, "$MIHOMO_DIR/$GEOSITE_FILE")
        verifyOrThrow(File(mihomoDir, GEOIP_FILE), geoipSha256, "$MIHOMO_DIR/$GEOIP_FILE")
    }

    internal fun sha256Hex(file: File, suffix: ByteArray? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        if (suffix != null) digest.update(suffix)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal fun verifyOrThrow(file: File, expectedSha256: String, label: String) {
        if (!file.isFile || file.length() <= 0L) {
            throw IllegalStateException("离线 geodata 缺失：$label（拒绝启动 Mihomo/Xray 绕过大陆）")
        }
        val actual = sha256Hex(file)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw IllegalStateException(
                "离线 geodata SHA256 校验失败：$label（期望 $expectedSha256，实际 $actual）；" +
                    "拒绝以损坏数据启动，请在设置页更新 geodata 或重装 APK",
            )
        }
    }

    /** 读取 `.geodata-version` 文本（缺失/读取失败按空串处理，等价于「无 marker」）。 */
    internal fun readMarkerText(filesDir: File): String = runCatching {
        val marker = File(filesDir, MARKER_FILE)
        if (marker.isFile) marker.readText().trim() else ""
    }.getOrNull().orEmpty()

    internal fun readMeta(filesDir: File): GeoDataMeta? {
        val file = File(filesDir, META_FILE)
        if (!file.isFile) return null
        return runCatching {
            val values = HashMap<String, String>()
            file.readLines(Charsets.UTF_8).forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) values[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
            val version = values["version"].orEmpty()
            val date = values["dataDate"].orEmpty()
            val updated = values["updatedAt"]?.toLongOrNull() ?: 0L
            val gs = values["geositeSha256"].orEmpty().lowercase()
            val gi = values["geoipSha256"].orEmpty().lowercase()
            val base = values["baseGeositeSha256"] ?: gs
            val gfw = values["gfwSourceSha256"]
            if (version.isEmpty() || date.isEmpty() || gs.length != 64 || gi.length != 64 || base.length != 64 ||
                (gfw != null && gfw.length != 64) || (gfw == null) != (values["baseGeositeSha256"] == null)) {
                null
            } else {
                GeoDataMeta(version, date, updated, gs, gi, base, gfw)
            }
        }.getOrNull()
    }

    internal fun writeMetaAtomically(filesDir: File, meta: GeoDataMeta) {
        val target = File(filesDir, META_FILE)
        if (!filesDir.isDirectory && !filesDir.mkdirs()) {
            throw IOException("无法创建目录：$filesDir")
        }
        val tmp = File.createTempFile("$META_FILE.", ".tmp", filesDir)
        try {
            val text = buildString {
                append("version=").append(meta.version).append('\n')
                append("dataDate=").append(meta.dataDate).append('\n')
                append("updatedAt=").append(meta.updatedAtMs).append('\n')
                append("geositeSha256=").append(meta.geositeSha256).append('\n')
                append("geoipSha256=").append(meta.geoipSha256).append('\n')
                if (meta.gfwSourceSha256 != null) {
                    append("baseGeositeSha256=").append(meta.baseGeositeSha256).append('\n')
                    append("gfwSourceSha256=").append(meta.gfwSourceSha256).append('\n')
                }
            }
            FileOutputStream(tmp).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            moveReplace(tmp, target)
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    internal fun writeMarkerAtomically(marker: File, version: String) {
        val parent = marker.parentFile ?: throw IOException("无法确定标记目录：$marker")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("无法创建目录：$parent")
        }
        val tmp = File.createTempFile("${marker.name}.", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(version.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            moveReplace(tmp, marker)
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    private fun installAsset(
        openAsset: (String) -> InputStream,
        assetPath: String,
        target: File,
        expectedSha256: String,
        label: String,
    ) {
        installAtomically(target, expectedSha256, label) { output ->
            openAsset(assetPath).use { input -> input.copyTo(output) }
        }
    }

    internal fun installFromFile(
        source: File,
        target: File,
        expectedSha256: String,
        label: String,
    ) {
        installAtomically(target, expectedSha256, label) { output ->
            source.inputStream().use { input -> input.copyTo(output) }
        }
    }

    private fun installAtomically(
        target: File,
        expectedSha256: String,
        label: String,
        write: (FileOutputStream) -> Unit,
    ) {
        val parent = target.parentFile ?: throw IOException("无法确定目标目录：$target")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("无法创建目录：$parent")
        }
        // 临时文件与目标同目录，保证后续 move 不跨文件系统且可原子替换；随机后缀避免与崩溃残留冲突。
        val tmp = File.createTempFile("${target.name}.", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { output ->
                write(output)
                output.flush()
                output.fd.sync()
            }
            verifyOrThrow(tmp, expectedSha256, label)
            moveReplace(tmp, target)
        } finally {
            // 只删本次创建的临时文件；move 成功后它已不存在，失败/校验不通过时也不会留下半截文件。
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    internal fun moveReplace(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun cleanupStaleTempFiles(dir: File) {
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (!name.endsWith(".tmp")) continue
            val mine = name.startsWith("$GEOSITE_FILE.") ||
                name.startsWith("$GEOIP_FILE.") ||
                name.startsWith("$MARKER_FILE.") ||
                name.startsWith("$META_FILE.")
            if (mine) runCatching { file.delete() }
        }
    }
}

/** The version, both primary data sets and the two Mihomo copies must describe one snapshot.
 * Call on IO. No network or file replacement is attempted to manufacture missing categories. */
internal fun availableGeoTags(filesDir: File): Set<String> = synchronized(GeoDataTransaction.lock) {
    val status = GeoDataProvisioner.status(filesDir, verifySha = true)
    check(status.state == GeoDataState.READY) { status.detail ?: "请先在设置中更新 GeoIP/GeoSite 数据" }
    buildSet {
        for ((kind, name) in listOf("geosite" to GeoDataProvisioner.GEOSITE_FILE, "geoip" to GeoDataProvisioner.GEOIP_FILE)) {
            val codes = GeoDataFormat.codes(File(filesDir, name))
            check(codes != null && "cn" in codes) { "$name 规则集索引不可用，请重新更新数据" }
            for (code in codes) add("$kind-$code")
        }
    }
}
