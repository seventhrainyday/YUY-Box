package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.ListenVerifyPath
import com.yuybox.app.engine.mihomo.ListenVerifyResult
import com.yuybox.app.engine.mihomo.LocalListenVerifier
import com.yuybox.app.logging.EngineTrace
import com.yuybox.core.model.AppSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 27：三核 start/reload/restore 统一的本地 mixed 入站监听后验。
 *
 * 启动前预检（[LocalMixedPortPreflight]）只能证明端口当时没被占用；内核启动后仍可能因为
 * 自身监听绑定失败而「启动成功但本地入站不可用」。因此引擎在 start/reload/restore 成功后
 * 必须做一次真实监听后验（/proc 优先，读不到回退 loopback connect），失败即抛错由服务层回滚
 * 旧会话，绝不能对外报「已连接」。
 *
 * 1.0.16 #7：lanShare（要求 0.0.0.0/:: 通配监听）时，/proc 不可读只能回退 loopback connect——
 * 那只证明「127.0.0.1:port 可连」，**通配绑定没有被校验**。三核必须统一明确提示：
 * - 结果里 `wildcardVerified=false`（`ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED`）；
 * - 引擎经 [verifyOrThrow]（带 tag 的重载）写 EngineTrace 并 WARN 提示「通配监听未校验」，
 *   绝不能只报成功而没有任何痕迹。ok 仍为 true（读不到 /proc 不能误回滚打断用户隧道）。
 *
 * 1.0.16 #5c：**禁止用配置子串匹配决定跳过后验**。旧实现用 `config.contains(port.toString())`
 * 猜测「配置里应该有本地入站」，端口数字可能只是某段 UUID/其它字段的子串，也可能配置压根没生成
 * 本地入站；两种情况都会被误判。现在按 [configDeclaresLocalMixed] 结构化解析配置：
 * localMixedEnabled=true 但生成的配置里没有该端口的本地 mixed 入站 → 直接判失败（不报已连接）。
 */
object LocalMixedPostcheck {
    const val DEFAULT_TIMEOUT_MS = 2_500L
    /**
     * 1.0.16 第三轮：lanShare 通配监听未校验时 UI 应用内横幅的固定文案（引擎以
     * [com.yuybox.app.engine.EngineEvent.Warning] 上报，Dashboard 显示；不只写日志 WARN）。
     */
    const val LAN_SHARE_WILDCARD_UNVERIFIED_BANNER =
        "lanShare 通配监听未校验（/proc 不可读，回退回环连接）"

    /** 三核统一的本地入站后验结果（含路径与通配校验状态，供引擎记录 WARN/trace）。 */
    internal data class Outcome(
        val ok: Boolean,
        val port: Int,
        val requireWildcard: Boolean,
        val wildcardVerified: Boolean,
        /** [ListenVerifyPath] 名称；跳过/端口无效时为空串。 */
        val path: String,
        val detail: String,
        /** 未启用本地入站（无需后验）。1.0.16 #5c 起配置缺失不再算 skipped，而是直接失败。 */
        val skipped: Boolean,
        /** 非 null 即失败时的用户可读错误信息。 */
        val failure: String?,
    ) {
        /** lanShare 要求通配，但 /proc 不可读只回退 loopback connect：必须留下 WARN/提示。 */
        val wildcardUnverified: Boolean get() = ok && !skipped && requireWildcard && !wildcardVerified
    }

    /** 默认探测：复用 mihomo 的 /proc + loopback connect 后验执行器（含路径与 wildcardVerified）。 */
    private fun defaultVerify(port: Int, requireWildcard: Boolean, timeoutMs: Long): ListenVerifyResult =
        LocalListenVerifier().verify(port, requireWildcard, timeoutMs)

    /**
     * 1.0.16 #5c：结构化解析生成的配置，确认其中确实声明了监听端口为 [port] 的本地 mixed 入站。
     *
     * 绝不使用 `config.contains(port.toString())` / `config.contains("mixed-port")` 等子串匹配
     * （端口数字可能只是 UUID 或超时值的子串；配置里也可能根本没有生成入站）：
     * - mihomo YAML：顶层 `mixed-port: <port>`（允许引号与行尾注释）；
     * - sing-box / xray JSON：`inbounds[]` 内存在 `port`/`listen_port` == [port] 且
     *   `type`/`protocol` 为 mixed/socks/http 的入站。
     */
    internal fun configDeclaresLocalMixed(config: String, port: Int): Boolean {
        if (port !in 1..65535) return false
        val yamlMixed = Regex("""(?m)^mixed-port\s*:\s*["']?(\d+)["']?\s*(?:#.*)?$""").find(config)
        if (yamlMixed != null) return yamlMixed.groupValues[1].toIntOrNull() == port
        val root = runCatching { Json.parseToJsonElement(config) }.getOrNull() as? JsonObject ?: return false
        val inbounds = root["inbounds"] as? JsonArray ?: return false
        return inbounds.any { element ->
            val obj = element as? JsonObject ?: return@any false
            val declaredPort = ((obj["listen_port"] ?: obj["port"]) as? JsonPrimitive)?.intOrNull
            val kind = ((obj["type"] ?: obj["protocol"]) as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            declaredPort == port && kind != null && kind in LOCAL_INBOUND_KINDS
        }
    }

    private val LOCAL_INBOUND_KINDS = setOf("mixed", "socks", "http")

    /**
     * 返回结构化后验结果（三核统一）：未启用本地入站时 `skipped=true`；
     * 端口设置非法、配置未声明本地入站、或探测失败时 `ok=false` 且 [Outcome.failure] 非空；
     * lanShare + /proc 不可读回退 loopback connect 时 `ok=true` 但 `wildcardVerified=false`。
     */
    internal fun evaluate(
        settings: AppSettings,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        config: String? = null,
        probe: (port: Int, requireWildcard: Boolean, timeoutMs: Long) -> ListenVerifyResult = { p, w, t ->
            defaultVerify(p, w, t)
        },
    ): Outcome {
        if (!settings.localMixedEnabled) {
            return Outcome(
                ok = true, port = settings.localSocksPort, requireWildcard = false, wildcardVerified = false,
                path = "", detail = "", skipped = true, failure = null,
            )
        }
        val port = settings.localSocksPort
        val requireWildcard = settings.lanShareEnabled
        if (port !in 1..65535) {
            return Outcome(
                ok = false, port = port, requireWildcard = requireWildcard, wildcardVerified = false,
                path = "", detail = "", skipped = false,
                failure = "本地入站端口设置无效：$port（必须在 1 到 65535 之间），启动/重载后验失败",
            )
        }
        // 1.0.16 #5c：配置里必须真的声明了这个端口的本地 mixed 入站；缺失直接失败，
        // 不再因「配置文本里没出现端口数字」而跳过后验假报已连接。
        if (config != null && !configDeclaresLocalMixed(config, port)) {
            return Outcome(
                ok = false, port = port, requireWildcard = requireWildcard, wildcardVerified = false,
                path = "", detail = "config declares no local mixed inbound for port $port", skipped = false,
                failure = "本地入站配置缺失：localMixedEnabled=true，但生成的配置里未找到端口 $port 的本地 mixed 入站" +
                    "（已按配置结构校验，不再用子串匹配跳过）；本次启动/重载后验失败，不报已连接",
            )
        }
        val result = runCatching { probe(port, requireWildcard, timeoutMs) }.getOrElse { t ->
            ListenVerifyResult(
                ok = false,
                path = ListenVerifyPath.FAILED,
                detail = "probe threw ${t.javaClass.simpleName}",
            )
        }
        if (!result.ok) {
            return Outcome(
                ok = false, port = port, requireWildcard = requireWildcard, wildcardVerified = false,
                path = result.path.name, detail = result.detail, skipped = false,
                failure = "本地 mixed 入站监听后验失败：127.0.0.1:$port 未在超时 ${timeoutMs}ms 内确认监听" +
                    "（lanShare=$requireWildcard）；本次启动/重载不报已连接",
            )
        }
        return Outcome(
            ok = true, port = port, requireWildcard = requireWildcard,
            wildcardVerified = result.wildcardVerified,
            path = result.path.name, detail = result.detail, skipped = false, failure = null,
        )
    }

    /**
     * 返回错误信息；null 表示本地混合入站监听后验通过（或未启用本地入站）。
     * [probe] 可注入，便于 JVM 单测不依赖真实 /proc / 端口。
     */
    fun failureMessage(
        settings: AppSettings,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        /** 生成的配置文本：按结构解析确认其中确有本地 mixed 入站；缺失即报失败（不再跳过）。 */
        config: String? = null,
        probe: (port: Int, requireWildcard: Boolean, timeoutMs: Long) -> Boolean = { p, w, t ->
            defaultVerify(p, w, t).ok
        },
    ): String? = evaluate(settings, timeoutMs, config) { port, requireWildcard, timeout ->
        val ok = probe(port, requireWildcard, timeout)
        ListenVerifyResult(
            ok = ok,
            path = if (ok) ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT else ListenVerifyPath.FAILED,
            detail = "injected probe",
        )
    }.failure

    /** 引擎侧调用：后验失败直接抛异常（服务层 catch 后回滚旧会话，不报 STARTED）。 */
    fun verifyOrThrow(settings: AppSettings, config: String? = null, timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        evaluate(settings, timeoutMs, config).failure?.let { throw IllegalStateException(it) }
    }

    /**
     * 引擎侧调用（三核统一，带 tag 与提示回调）：
     * - 失败：写 EngineTrace.error 后抛异常（服务层回滚旧会话）；
     * - lanShare + /proc 不可读回退 loopback connect：写 trace + 调 [warn]（引擎落 WARN 日志/通知），
     *   文案统一为「通配监听未校验」，绝不无痕报成功；ok 仍为 true（不误回滚）；
     * - 其余成功路径写一条 verified trace。
     */
    internal fun verifyOrThrow(
        tag: String,
        settings: AppSettings,
        config: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        probe: (port: Int, requireWildcard: Boolean, timeoutMs: Long) -> ListenVerifyResult = { p, w, t ->
            defaultVerify(p, w, t)
        },
        warn: (String) -> Unit = {},
    ): Outcome {
        val outcome = evaluate(settings, timeoutMs, config, probe)
        outcome.failure?.let { message ->
            EngineTrace.error(
                tag,
                "local mixed listener postcheck failed",
                "port=${outcome.port} requireWildcard=${outcome.requireWildcard} path=${outcome.path} detail=${outcome.detail}",
            )
            throw IllegalStateException(message)
        }
        if (outcome.wildcardUnverified) {
            EngineTrace.step(
                tag,
                "local mixed listener unverified fallback (lanShare wildcard not confirmed)",
                "port=${outcome.port} requireWildcard=true path=${outcome.path} detail=${outcome.detail}",
            )
            warn(
                "本地混合入站监听后验：/proc 不可读，仅回退 127.0.0.1:${outcome.port} 连接成功，" +
                    "通配监听未校验（lanShare 要求的 0.0.0.0/:: 未确认，局域网设备可能连不上）",
            )
        } else if (!outcome.skipped) {
            EngineTrace.step(
                tag,
                "local mixed listener verified",
                "port=${outcome.port} requireWildcard=${outcome.requireWildcard} " +
                    "wildcardVerified=${outcome.wildcardVerified} path=${outcome.path} detail=${outcome.detail}",
            )
        }
        return outcome
    }
}
