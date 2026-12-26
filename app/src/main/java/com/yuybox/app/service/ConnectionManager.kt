package com.yuybox.app.service

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.yuybox.app.YuyBoxApp
import com.yuybox.core.config.ConfigGenerator
import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.config.ConfigPlatform
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.ConfigResult
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.File

/**
 * 连接编排：从仓库/设置生成配置 → 生成期校验 → 内核 checkConfig 二次校验 → 原子写盘 → 启动/热重载服务。
 * 校验失败不会触碰正在运行的连接或旧配置。
 */
object ConnectionManager {
    sealed interface BuildOutcome {
        data class Success(
            val configJson: String,
            val warnings: List<ConfigMessage>,
            val profileTags: Map<String, String>,
            val groupTags: Map<String, String>,
            val finalTag: String,
            val profileName: String,
            val settings: AppSettings,
            val chainHopTags: Map<String, List<String>> = emptyMap(),
        ) : BuildOutcome

        data class Failure(val errors: List<ConfigMessage>) : BuildOutcome
    }

    private fun activeDir(app: YuyBoxApp): File = File(app.filesDir, YuyVpnService.ACTIVE_DIR).apply { mkdirs() }

    fun neededRuleSetTags(settings: AppSettings, rules: List<RouteRule>): Set<String> {
        val tags = LinkedHashSet<String>()
        if (settings.bypassCn) {
            tags += "geosite-cn"
            tags += "geoip-cn"
        }
        for (rule in rules) {
            if (!rule.enabled) continue
            val kind = when (rule.type) {
                RuleType.GEOSITE -> RuleSetKind.GEOSITE
                RuleType.GEOIP -> RuleSetKind.GEOIP
                else -> null
            } ?: continue
            val name = rule.value.trim()
            RuleSets.definition(kind, name)?.let { tags += it.tag }
        }
        return tags
    }

    /**
     * 生成配置并校验。ensureRuleSets=true 时先尝试补齐缺失规则集（失败则对应规则被跳过并产生警告）。
     * 不修改运行中的服务；调用方决定是否 start/reload。
     */
    suspend fun build(
        app: YuyBoxApp,
        ensureRuleSets: Boolean = true,
        kernelCheck: Boolean = true,
    ): BuildOutcome = withContext(Dispatchers.IO) {
        app.libboxInitError?.let {
            return@withContext BuildOutcome.Failure(
                listOf(ConfigMessage("KERNEL_INIT", "libbox", it, "请重新安装应用或查看关于页日志")),
            )
        }
        val settings = app.settingsRepository.current()
        val profiles = app.repository.snapshotProfiles()
        val groups = app.repository.snapshotGroups()
        val rules = app.repository.snapshotRules()
        val needed = neededRuleSetTags(settings, rules)
        if (ensureRuleSets && needed.isNotEmpty()) {
            val failed = app.ruleSetUpdater.ensureAvailable(needed)
            if (failed.isNotEmpty()) {
                Log.w(TAG, "rule sets unavailable (old cache kept): $failed")
            }
        }
        val request = ConfigRequest(
            profiles = profiles,
            groups = groups,
            rules = rules,
            selectedProfileId = settings.selectedProfileId,
            settings = settings,
            ruleSetDir = app.ruleSetUpdater.directoryPath(),
            availableRuleSets = app.ruleSetUpdater.cachedTags(),
            workingDir = app.filesDir.absolutePath,
            platform = ConfigPlatform(isAndroid = true, tunAvailable = true),
        )
        when (val result = ConfigGenerator.generate(request)) {
            is ConfigResult.Failure -> BuildOutcome.Failure(result.errors)
            is ConfigResult.Success -> {
                if (kernelCheck) {
                    val kernelError = runCatching { Libbox.checkConfig(result.json) }.exceptionOrNull()
                    if (kernelError != null) {
                        val raw = kernelError.message ?: kernelError.javaClass.simpleName
                        Log.w(TAG, "kernel rejected config: ${raw.take(500)}")
                        val readable = humanizeKernelError(raw)
                        return@withContext BuildOutcome.Failure(
                            listOf(
                                ConfigMessage(
                                    "KERNEL_REJECTED",
                                    "config",
                                    readable,
                                    "这是内核返回的最终校验结果；请对照「配置预览」检查相邻字段，或反馈该错误。",
                                ),
                            ),
                        )
                    }
                }
                val selected = profiles.firstOrNull { it.id == settings.selectedProfileId }
                val finalGroup = groups.firstOrNull { result.groupTags[it.id] == result.finalTag }
                val profileName = when {
                    selected == null && finalGroup != null && finalGroup.type == com.yuybox.core.model.GroupType.CHAIN -> finalGroup.name
                    finalGroup != null && selected?.groupId == finalGroup.id -> finalGroup.name
                    selected != null -> selected.name
                    else -> result.finalTag
                }
                BuildOutcome.Success(
                    configJson = result.json,
                    warnings = result.warnings,
                    profileTags = result.profileTags,
                    groupTags = result.groupTags,
                    finalTag = result.finalTag,
                    profileName = profileName,
                    settings = settings,
                    chainHopTags = result.chainHopTags,
                )
            }
        }
    }

    /** 将构建结果写入 active 目录：config.json、meta.json（进程重建后恢复 tag 映射与名称）。 */
    fun persistActive(app: YuyBoxApp, outcome: BuildOutcome.Success) {
        val dir = activeDir(app)
        writeAtomic(File(dir, YuyVpnService.ACTIVE_CONFIG), outcome.configJson)
        val tagProfiles = outcome.profileTags.entries.associate { (profileId, tag) -> tag to profileId }
        val meta = ActiveMeta(
            profileTags = outcome.profileTags,
            tagProfiles = tagProfiles,
            finalTag = outcome.finalTag,
            profileName = outcome.profileName,
            mode = outcome.settings.serviceMode.name,
            chainHopTags = outcome.chainHopTags,
        )
        writeAtomic(File(dir, ACTIVE_META), AppJson.encodeToString(ActiveMeta.serializer(), meta))
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content)
        try {
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (t: Throwable) {
            java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** 启动或热重载服务。initial=true 时先置 STARTING，让 UI 立即反馈。 */
    fun startService(app: YuyBoxApp, outcome: BuildOutcome.Success, reload: Boolean = false) {
        persistActive(app, outcome)
        ServiceState.profileTags.value = outcome.profileTags
        ServiceState.tagProfiles.value = outcome.profileTags.entries.associate { it.value to it.key }
        ServiceState.chainHopTags.value = outcome.chainHopTags
        ServiceState.connectedProfileName.value = outcome.profileName
        ServiceState.serviceMode.value = outcome.settings.serviceMode
        if (!reload) {
            ServiceState.status.value = ConnectionStatus.STARTING
            ServiceState.error.value = null
        }
        val action = if (reload) YuyVpnService.ACTION_RELOAD else YuyVpnService.ACTION_START
        ContextCompat.startForegroundService(
            app,
            Intent(app, YuyVpnService::class.java).setAction(action),
        )
    }

    fun stopService(context: Context) {
        val intent = Intent(context, YuyVpnService::class.java).setAction(YuyVpnService.ACTION_STOP)
        if (ServiceState.status.value == ConnectionStatus.STOPPED) return
        runCatching { context.startService(intent) }
            .onFailure { runCatching { context.stopService(Intent(context, YuyVpnService::class.java)) } }
    }

    /** 把内核校验错误翻译成人能看懂的提示，并保留原始信息便于定位。 */
    fun humanizeKernelError(raw: String): String {
        val lower = raw.lowercase()
        val hint = when {
            "missing dns server" in lower || "dns server not found" in lower -> "DNS 规则引用了不存在的 DNS 服务器标签"
            "missing outbound" in lower || "outbound not found" in lower -> "规则或 detour 引用了不存在的出站"
            "missing rule_set" in lower || "rule-set not found" in lower -> "规则引用了尚未下载的规则集"
            "unknown field" in lower -> "生成的配置包含当前内核不认识的字段（可能是版本不匹配）"
            "unknown type" in lower -> "协议/出站/入站类型不被当前内核支持"
            "duplicate" in lower && "tag" in lower -> "出站/入站标签重复"
            "address" in lower || "invalid" in lower || "parse" in lower -> "字段格式非法（地址、端口或 CIDR 写法有误）"
            "json" in lower -> "配置 JSON 无法解析"
            else -> "内核配置校验未通过"
        }
        return "$hint：${raw.take(300)}"
    }

    const val ACTIVE_META = "meta.json"
    private const val TAG = "ConnectionManager"
}
