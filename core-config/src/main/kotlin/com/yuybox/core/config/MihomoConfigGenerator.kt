package com.yuybox.core.config

import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode

/**
 * Mihomo v1.19.0 YAML 配置生成器（Clash Meta 配置格式）。
 *
 * 生成前运行 [EngineCapabilities.validate]；矩阵 error 或本生成器字段级错误一律 Failure，
 * 不静默丢弃节点/规则。遥测通过运行时注入的 127.0.0.1 随机端口 + 随机 secret 的 Clash API，
 * 生成配置不包含 external-controller / secret。
 */
object MihomoConfigGenerator : EngineConfigGenerator {
    override val engine: KernelEngine = KernelEngine.MIHOMO
    override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML

    private val SUPPORTED = setOf(
        Protocols.SHADOWSOCKS, Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN,
        Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC, Protocols.WIREGUARD,
        Protocols.SSH, Protocols.SOCKS, Protocols.HTTP,
    )
    private val VMESS_CIPHERS = setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb")
    private val PRIVATE_IPV4 = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24",
        "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3",
    )
    // bypassLan 不能把 FakeIP 段 198.18.0.0/15 直连（否则 FakeIP 连接被 DIRECT 抢走，再解析域名失败）；
    // 该段仅由 FakeIP 映射/规则处理。
    private val BYPASS_LAN_IPV4 = PRIVATE_IPV4.filterNot { it == "198.18.0.0/15" }
    private val PRIVATE_IPV6 = listOf("::/127", "fc00::/7", "fe80::/10", "ff00::/8")

    private fun safe(id: String) = MihomoFormats.sanitizeTagId(id)
    private fun pTag(id: String) = "p_" + safe(id)
    private fun gTag(id: String) = "g_" + safe(id)
    private fun split(raw: String) = MihomoFormats.splitValues(raw)

    private fun isIp(value: String) = MihomoFormats.isIpLiteral(value)

    override fun generate(request: ConfigRequest): EngineConfigResult {
        val issues = EngineCapabilities.validate(request, KernelEngine.MIHOMO)
        val errors = EngineCapabilities.errorsOf(issues).toMutableList()
        val warnings = EngineCapabilities.warningsOf(issues).toMutableList()
        fun err(code: String, path: String, message: String, hint: String = "") {
            errors += ConfigMessage(code, path, message, hint)
        }
        fun warn(code: String, path: String, message: String, hint: String = "") {
            warnings += ConfigMessage(code, path, message, hint)
        }

        val settings = request.settings.resolvedIpv6(request.platform.ipv6Available)
        val profiles = request.profiles
        val groups = request.groups
        val rules = request.rules
        val profileById = LinkedHashMap<String, ProxyProfile>()
        val profileIndex = LinkedHashMap<String, Int>()
        for ((i, p) in profiles.withIndex()) if (!profileById.containsKey(p.id)) { profileById[p.id] = p; profileIndex[p.id] = i }
        val groupById = LinkedHashMap<String, ProxyGroup>()
        val groupIndex = LinkedHashMap<String, Int>()
        for ((i, g) in groups.withIndex()) if (!groupById.containsKey(g.id)) { groupById[g.id] = g; groupIndex[g.id] = i }

        val skippedIds = warnings.filter { it.code == EngineCapabilities.CODE_PROFILE_SKIPPED }
            .mapNotNull { w -> Regex("^profiles\\[(\\d+)]$").find(w.path)?.groupValues?.get(1)?.toIntOrNull() }
            .mapNotNull { profiles.getOrNull(it)?.id }.toSet()

        fun effectiveEngine(p: ProxyProfile): KernelEngine = p.engineOverride ?: KernelEngine.MIHOMO
        fun usable(p: ProxyProfile, index: Int): Boolean =
            p.enabled && p.id !in skippedIds && index !in profiles.indices.filter { profiles[it].id in skippedIds } &&
                effectiveEngine(p) == KernelEngine.MIHOMO && p.type.lowercase() in SUPPORTED

        val isDirect = settings.routeMode == RouteMode.DIRECT
        val isRule = settings.routeMode == RouteMode.RULE
        val fakeIpActive = settings.dns.fakeIp
        val selectedId = request.selectedProfileId?.trim().orEmpty()
        var selectedProfile: ProxyProfile? = null
        var selectedGroup: ProxyGroup? = null
        var selectedChain: ProxyGroup? = null
        if (!isDirect) {
            if (selectedId.isEmpty()) {
                err("NO_ACTIVE_PROFILE", "selectedProfileId", "尚未选择节点", "在节点列表选择一个节点，或把路由模式切换为「直连」")
            } else {
                val p = profileById[selectedId]
                if (p != null) {
                    selectedProfile = p
                    if (!p.enabled) err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${p.name}」已被禁用", "启用该节点或选择其他节点")
                    val g = p.groupId?.let { groupById[it] }
                    if (g != null && g.type == GroupType.CHAIN) {
                        err("CHAIN_SELECTED_BY_MEMBER", "profiles[${profileIndex[p.id]}].groupId", "选中节点「${p.name}」的所属分组指向链式分组「${g.name}」，链式组不能通过成员节点选中", "直接选中链组 id 激活链路，或把节点移出链式分组")
                    } else if (g != null && g.type != GroupType.FOLDER) {
                        selectedGroup = g
                    }
                } else {
                    val g = groupById[selectedId]
                    when {
                        g == null -> err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点不存在（可能已被删除）", "重新选择一个节点")
                        g.type == GroupType.CHAIN -> selectedChain = g
                        g.type == GroupType.URL_TEST || g.type == GroupType.SELECTOR -> selectedGroup = g
                        else -> err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的分组「${g.name}」不能作为出站", "选择具体节点或链式组")
                    }
                }
            }
        }

        // 硬引用 / 内核一致性
        val hardProfileIds = LinkedHashSet<String>()
        val referencedChainIds = LinkedHashSet<String>()
        selectedProfile?.let { hardProfileIds += it.id }
        selectedGroup?.let { g -> profiles.filter { it.enabled && it.groupId == g.id }.forEach { hardProfileIds += it.id } }
        selectedChain?.let { referencedChainIds += it.id }
        fun addGroupRefs(group: ProxyGroup) {
            when (group.type) {
                GroupType.CHAIN -> group.members.forEach { raw ->
                    val m = raw.trim()
                    val pid = when {
                        m.startsWith("profile:") -> m.removePrefix("profile:")
                        m.startsWith("group:") -> null
                        else -> if (profileById.containsKey(m)) m else null
                    }
                    if (pid != null) hardProfileIds += pid
                    else groupById[m.removePrefix("group:")]?.let { nested ->
                        if (nested.type == GroupType.CHAIN) referencedChainIds += nested.id
                    }
                }
                GroupType.FOLDER -> Unit
                else -> profiles.filter { it.enabled && it.groupId == group.id }.forEach { hardProfileIds += it.id }
            }
        }
        if (isRule) {
            for (rule in rules) if (rule.enabled) {
                val ref = rule.outbound.trim()
                when {
                    OutboundRefs.isProfile(ref) -> hardProfileIds += OutboundRefs.profileId(ref)
                    OutboundRefs.isGroup(ref) -> groupById[OutboundRefs.groupId(ref)]?.let { g ->
                        if (g.type == GroupType.CHAIN) referencedChainIds += g.id
                        addGroupRefs(g)
                    }
                }
            }
        }
        selectedGroup?.let { addGroupRefs(it) }
        for (id in hardProfileIds) {
            val p = profileById[id] ?: continue
            if (effectiveEngine(p) != KernelEngine.MIHOMO) {
                err("ENGINE_MISMATCH", "profiles[${profileIndex[id]}].engineOverride", "节点「${p.name}」使用 ${effectiveEngine(p).wire} 内核，不能写入 Mihomo 配置", "把 engineOverride 改为 Mihomo 或跟随全局默认内核")
            }
        }

        // 字段级兜底（矩阵未覆盖的组合在这里显式报错/跳过）
        val invalidIds = LinkedHashSet<String>()
        fun fieldProblem(p: ProxyProfile, code: String, field: String, message: String, hint: String = "") {
            val idx = profileIndex[p.id] ?: return
            val path = "profiles[$idx].fields.$field"
            if (p.id in hardProfileIds) err(code, path, message, hint)
            else {
                invalidIds += p.id
                warn("PROFILE_SKIPPED", "profiles[$idx]", "节点「${p.name}」已跳过：$message", hint)
            }
        }
        for ((index, p) in profiles.withIndex()) {
            if (!p.enabled || p.id in skippedIds || effectiveEngine(p) != KernelEngine.MIHOMO) continue
            val type = p.type.lowercase()
            if (type !in SUPPORTED) continue
            if (p.server.isBlank()) fieldProblem(p, "MISSING_FIELD", "server", "节点缺少服务器地址")
            if (p.port !in 1..65535) fieldProblem(p, "INVALID_FIELD", "port", "端口必须在 1..65535")
            fun need(key: String, label: String) {
                if (p.field(key).isBlank()) fieldProblem(p, "MISSING_FIELD", key, "缺少$label")
            }
            when (type) {
                Protocols.SHADOWSOCKS -> { need(FieldKeys.METHOD, "加密方式"); need(FieldKeys.PASSWORD, "密码") }
                Protocols.VMESS, Protocols.VLESS -> need(FieldKeys.UUID, "UUID")
                Protocols.TROJAN, Protocols.HYSTERIA, Protocols.HYSTERIA2 -> need(FieldKeys.PASSWORD, "密码")
                Protocols.TUIC -> { need(FieldKeys.UUID, "UUID"); need(FieldKeys.PASSWORD, "密码") }
                Protocols.WIREGUARD -> {
                    need(FieldKeys.PRIVATE_KEY, "私钥"); need(FieldKeys.PEER_PUBLIC_KEY, "对端公钥"); need(FieldKeys.LOCAL_ADDRESS, "本地地址")
                    val addrs = split(p.field(FieldKeys.LOCAL_ADDRESS))
                    val v4 = addrs.filter { !it.contains(':') }
                    val v6 = addrs.filter { it.contains(':') }
                    if (v4.size > 1 || v6.size > 1) {
                        fieldProblem(p, "INVALID_FIELD", FieldKeys.LOCAL_ADDRESS, "Mihomo WireGuard 只支持一个 IPv4 和一个 IPv6 本地地址，当前配置会留下悬空引用")
                    }
                }
                Protocols.SOCKS -> {
                    val ver = p.field(FieldKeys.SOCKS_VERSION).trim()
                    if (ver.isNotBlank() && ver.lowercase() != "5") fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.SOCKS_VERSION, "Mihomo 只支持 SOCKS5")
                }
                Protocols.SSH -> {
                    if (p.field(FieldKeys.CLIENT_VERSION).isNotBlank()) fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.CLIENT_VERSION, "Mihomo SSH 出站不支持 client_version")
                }
            }
            if (p.field(FieldKeys.CERT_PIN_SHA256).isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.CERT_PIN_SHA256, "Mihomo 的 certificate pin 是证书 DER SHA-256，当前 SPKI pin 无法安全转换")
            }
            if (p.field(FieldKeys.ECH_CONFIG).isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.ECH_CONFIG, "Mihomo v1.19.0 不支持 ECH")
            }
            if (p.field(FieldKeys.REALITY).isNotBlank() || p.field("mldsa65Verify").isNotBlank()) {
                if (p.field("mldsa65Verify").isNotBlank()) fieldProblem(p, "UNSUPPORTED_FEATURE", "mldsa65Verify", "Mihomo v1.19.0 REALITY 仅支持 X25519，不支持 ML-DSA/ML-KEM")
            }
            if (type == Protocols.VLESS && p.field(FieldKeys.ENCRYPTION).isNotBlank() && !p.field(FieldKeys.ENCRYPTION).equals("none", true)) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.ENCRYPTION, "Mihomo v1.19.0 不支持 VLESS Encryption")
            }
            if (type != Protocols.HYSTERIA && type != Protocols.HYSTERIA2 && p.field(FieldKeys.HOP_INTERVAL).isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.HOP_INTERVAL, "只有 Hysteria/Hysteria2 支持 hop interval")
            }
            // udpOverTcp 可能是全局字段/解析默认值；只有明确启用（true/1/yes/on）且协议不支持时才报错，
            // 避免把非 SS 节点上默认写入的 "false" 当作启用。
            val udpOverTcpOn = p.field(FieldKeys.UDP_OVER_TCP).trim().lowercase().let { it == "true" || it == "1" || it == "yes" || it == "on" }
            if (udpOverTcpOn && type != Protocols.SHADOWSOCKS) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.UDP_OVER_TCP, "Mihomo 仅 Shadowsocks 出站支持 UDP over TCP")
            }
            if (type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) {
                val ports = p.field(FieldKeys.SERVER_PORTS)
                if (ports.isNotBlank() && MihomoFormats.normalizePortSpec(ports) == null) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.SERVER_PORTS, "端口跳跃格式不合法")
                }
                val hi = p.field(FieldKeys.HOP_INTERVAL)
                if (hi.isNotBlank() && MihomoFormats.parseDurationSeconds(hi) == null) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.HOP_INTERVAL, "hop_interval 格式不合法")
                }
            }
            if (p.field(FieldKeys.SERVER_PORTS).isNotBlank() && type != Protocols.HYSTERIA && type != Protocols.HYSTERIA2) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.SERVER_PORTS, "只有 Hysteria/Hysteria2 支持 serverPorts")
            }
        }

        // 链式解析（Mihomo 支持 dialer-proxy；这里只接受节点跳，组跳在 Mihomo 虽可指向组，但统一按显式节点链处理）
        val chainHops = LinkedHashMap<String, List<ProxyProfile>>()
        val chainHopTags = LinkedHashMap<String, List<String>>()
        fun resolveChain(group: ProxyGroup): List<ProxyProfile>? {
            val gIdx = groupIndex[group.id] ?: -1
            val path = if (gIdx >= 0) "groups[$gIdx].members" else "groups[id=${group.id}].members"
            if (group.members.isEmpty()) { err("CHAIN_EMPTY", path, "链式分组「${group.name}」没有任何跳", "至少添加两个节点跳"); return null }
            val hops = ArrayList<ProxyProfile>()
            val seen = LinkedHashSet<String>()
            var ok = true
            for ((j, raw) in group.members.withIndex()) {
                val m = raw.trim(); val mpath = "$path[$j]"
                if (m.isEmpty()) { err("CHAIN_HOP_MISSING", mpath, "链式分组第 ${j + 1} 跳为空", "删除空项或选择一个节点"); ok = false; continue }
                if (m.startsWith("group:")) { err("CHAIN_HOP_UNSUPPORTED", mpath, "Mihomo 链式组生成器暂不支持把分组作为跳", "把该跳改成具体节点"); ok = false; continue }
                val id = if (m.startsWith("profile:")) m.removePrefix("profile:") else m
                val p = profileById[id]
                if (p == null) { err("CHAIN_HOP_MISSING", mpath, "链式分组第 ${j + 1} 跳引用的节点不存在", "重新选择该跳"); ok = false; continue }
                if (!p.enabled) { err("CHAIN_HOP_DISABLED", mpath, "链式分组第 ${j + 1} 跳节点「${p.name}」已被禁用", "启用该节点或从链中移除"); ok = false; continue }
                if (effectiveEngine(p) != KernelEngine.MIHOMO) { err("CHAIN_HOP_UNSUPPORTED", mpath, "链跳节点「${p.name}」不是 Mihomo 内核节点", "选择 Mihomo 节点或调整 engineOverride"); ok = false; continue }
                if (p.type.lowercase() !in SUPPORTED) { err("CHAIN_HOP_UNSUPPORTED", mpath, "链跳节点「${p.name}」的协议不被 Mihomo 支持", "更换链跳节点"); ok = false; continue }
                if (!seen.add(p.id)) { err("CHAIN_DUPLICATE_HOP", mpath, "链式分组出现重复跳「${p.name}」", "移除重复的跳"); ok = false; continue }
                if (p.detourProfileId?.isNotBlank() == true) { err("CHAIN_HOP_DETOUR_CONFLICT", mpath, "链跳节点「${p.name}」自身设置了链式代理 detour，不能在链式组中重复挂接", "移除该节点的 detour 或从链中移除"); ok = false; continue }
                hops += p
            }
            if (hops.size < 2) { err("CHAIN_TOO_SHORT", path, "链式分组至少需要 2 跳", "添加至少两个节点跳"); ok = false }
            return if (ok) hops else null
        }
        for (chainId in referencedChainIds.toList()) {
            val g = groupById[chainId] ?: continue
            if (g.type == GroupType.CHAIN) resolveChain(g)?.let { chainHops[g.id] = it; chainHopTags[g.id] = ChainTags.hopTags(g.id, it.size) }
        }

        val validIds = profiles.withIndex().filter { (i, p) -> usable(p, i) && p.id !in invalidIds }.map { it.value.id }.toSet()

        // 构建 proxies
        val proxies = ArrayList<Map<String, Any?>>()
        val proxyTags = LinkedHashMap<String, String>()
        val groupTags = LinkedHashMap<String, String>()
        val proxyGroups = ArrayList<Map<String, Any?>>()

        fun tlsEnabled(p: ProxyProfile, type: String): Boolean {
            val security = p.field(FieldKeys.SECURITY).lowercase()
            val tlsFlag = p.field(FieldKeys.TLS).trim().lowercase()
            val reality = p.fieldBool(FieldKeys.REALITY) || security == "reality" || p.field(FieldKeys.PUBLIC_KEY).isNotBlank()
            val defaultTls = type == Protocols.TROJAN || type == Protocols.HYSTERIA2 || type == Protocols.TUIC || type == Protocols.HYSTERIA
            return reality || (tlsFlag != "false" && (tlsFlag == "true" || security == "tls" || defaultTls))
        }

        fun applyStream(m: MutableMap<String, Any?>, p: ProxyProfile, type: String) {
            val reality = p.fieldBool(FieldKeys.REALITY) || p.field(FieldKeys.SECURITY).equals("reality", true) || p.field(FieldKeys.PUBLIC_KEY).isNotBlank()
            val tls = tlsEnabled(p, type)
            if (tls && type in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) m["tls"] = true
            val sni = p.field(FieldKeys.SNI).ifBlank { if (isIp(p.server)) "" else p.server.trim() }
            if (sni.isNotBlank()) m[if (type == Protocols.TROJAN || type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2 || type == Protocols.TUIC || type == Protocols.SOCKS || type == Protocols.HTTP) "sni" else "servername"] = sni
            if (p.fieldBool(FieldKeys.INSECURE) || p.fieldBool(FieldKeys.ALLOW_INSECURE)) m["skip-cert-verify"] = true
            val alpn = split(p.field(FieldKeys.ALPN))
            if (alpn.isNotEmpty()) m["alpn"] = alpn
            val fp = p.field(FieldKeys.FINGERPRINT).trim().lowercase()
            if (fp.isNotBlank()) m["client-fingerprint"] = fp
            if (reality) {
                if (type == Protocols.TROJAN || type == Protocols.VMESS || type == Protocols.VLESS) {
                    m["reality-opts"] = linkedMapOf(
                        "public-key" to p.field(FieldKeys.PUBLIC_KEY),
                        "short-id" to p.field(FieldKeys.SHORT_ID),
                    )
                }
            }
            if (type !in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) return
            val networkRaw = p.field(FieldKeys.NETWORK).trim()
            var network = MihomoFormats.normalizeNetwork(networkRaw)
            if (network == "httpupgrade") network = "ws"
            if (network.isEmpty()) return
            if (network == "tcp") {
                if (p.field(FieldKeys.HEADER_TYPE).equals("http", true)) m["network"] = "http"
                return
            }
            if (network == "xhttp" || network == "kcp") {
                // 矩阵会报不支持；这里兜底，不让它静默变成 tcp
                return
            }
            m["network"] = network
            val path = p.field(FieldKeys.PATH).ifBlank { "/" }
            val host = p.field(FieldKeys.HOST)
            when (network) {
                "ws" -> {
                    val ws = LinkedHashMap<String, Any?>()
                    ws["path"] = path
                    if (host.isNotBlank()) ws["headers"] = linkedMapOf("Host" to host)
                    if (networkRaw.equals("httpupgrade", true)) ws["v2ray-http-upgrade"] = true
                    m["ws-opts"] = ws
                }
                "grpc" -> m["grpc-opts"] = linkedMapOf("grpc-service-name" to p.field(FieldKeys.SERVICE_NAME))
                "http" -> {
                    val http = LinkedHashMap<String, Any?>()
                    http["path"] = listOf(path)
                    if (host.isNotBlank()) http["headers"] = linkedMapOf("Host" to listOf(host))
                    m["http-opts"] = http
                }
                "h2" -> {
                    val h2 = LinkedHashMap<String, Any?>()
                    if (host.isNotBlank()) h2["host"] = listOf(host)
                    h2["path"] = path
                    m["h2-opts"] = h2
                }
            }
        }

        fun smuxMap(p: ProxyProfile): Map<String, Any?>? {
            val raw = p.field(FieldKeys.MUX).trim().lowercase()
            if (raw.isEmpty() || raw in setOf("none", "off", "false", "0")) return null
            val m = LinkedHashMap<String, Any?>()
            m["enabled"] = true
            m["protocol"] = raw
            p.field(FieldKeys.MUX_MAX_STREAMS).toIntOrNull()?.takeIf { it > 0 }?.let { m["max-streams"] = it }
            p.field(FieldKeys.MUX_MIN_STREAMS).toIntOrNull()?.takeIf { it > 0 }?.let { m["min-streams"] = it }
            if (p.fieldBool(FieldKeys.MUX_PADDING)) m["padding"] = true
            return m
        }

        fun addProxy(p: ProxyProfile, tag: String, dialerProxy: String?): Map<String, Any?>? {
            val type = p.type.lowercase()
            val server = p.server.trim().removePrefix("[").removeSuffix("]")
            val port = p.port
            fun f(key: String) = p.field(key)
            val m = LinkedHashMap<String, Any?>()
            m["name"] = tag
            m["server"] = server
            if (type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) {
                val ports = f(FieldKeys.SERVER_PORTS).takeIf { it.isNotBlank() }
                val portsNorm = ports?.let { MihomoFormats.normalizePortSpec(it) }
                if (portsNorm != null) m["ports"] = portsNorm else m["port"] = port
            } else {
                m["port"] = port
            }
            if (dialerProxy != null) m["dialer-proxy"] = dialerProxy
            when (type) {
                Protocols.SHADOWSOCKS -> {
                    m["type"] = "ss"
                    m["cipher"] = f(FieldKeys.METHOD).trim().lowercase()
                    m["password"] = f(FieldKeys.PASSWORD)
                    m["udp"] = true
                    if (f(FieldKeys.PLUGIN).isNotBlank()) {
                        m["plugin"] = f(FieldKeys.PLUGIN)
                        val opts = LinkedHashMap<String, Any?>()
                        MihomoFormats.optionPairs(f(FieldKeys.PLUGIN_OPTS)).forEach { (k, v) ->
                            opts[k] = when (v.lowercase()) {
                                "true" -> true; "false" -> false
                                else -> v
                            }
                        }
                        if (opts.isNotEmpty()) m["plugin-opts"] = opts
                    }
                    val udpOverTcpOn = f(FieldKeys.UDP_OVER_TCP).trim().lowercase().let { it == "true" || it == "1" || it == "yes" || it == "on" }
                    if (udpOverTcpOn) {
                        m["udp-over-tcp"] = true
                        f(FieldKeys.UDP_OVER_TCP_VERSION).toIntOrNull()?.let { m["udp-over-tcp-version"] = it }
                    }
                }
                Protocols.VMESS -> {
                    m["type"] = "vmess"
                    m["uuid"] = f(FieldKeys.UUID)
                    m["alterId"] = f(FieldKeys.ALTER_ID).toIntOrNull() ?: 0
                    val explicitCipher = f("cipher").trim().lowercase()
                    val security = f(FieldKeys.SECURITY).trim().lowercase()
                    m["cipher"] = when {
                        explicitCipher.isNotEmpty() -> explicitCipher.takeIf { it in VMESS_CIPHERS } ?: "auto"
                        security in VMESS_CIPHERS -> security
                        else -> "auto"
                    }
                    m["udp"] = true
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.VLESS -> {
                    m["type"] = "vless"
                    m["uuid"] = f(FieldKeys.UUID)
                    if (f(FieldKeys.FLOW).isNotBlank()) m["flow"] = f(FieldKeys.FLOW)
                    m["udp"] = true
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.TROJAN -> {
                    m["type"] = "trojan"
                    m["password"] = f(FieldKeys.PASSWORD)
                    m["udp"] = true
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.HYSTERIA -> {
                    m["type"] = "hysteria"
                    m["auth-str"] = f(FieldKeys.PASSWORD).ifBlank { f(FieldKeys.AUTH) }
                    m["up"] = (f(FieldKeys.UP_MBPS).toIntOrNull()?.takeIf { it > 0 } ?: 100).toString() + " Mbps"
                    m["down"] = (f(FieldKeys.DOWN_MBPS).toIntOrNull()?.takeIf { it > 0 } ?: 100).toString() + " Mbps"
                    if (f(FieldKeys.OBFS).isNotBlank()) m["obfs"] = f(FieldKeys.OBFS)
                    f(FieldKeys.HOP_INTERVAL).takeIf { it.isNotBlank() }?.let { hi ->
                        MihomoFormats.parseDurationSeconds(hi)?.let { m["hop-interval"] = it }
                    }
                    applyStream(m, p, type)
                }
                Protocols.HYSTERIA2 -> {
                    m["type"] = "hysteria2"
                    m["password"] = f(FieldKeys.PASSWORD)
                    if (f(FieldKeys.OBFS).isNotBlank()) {
                        m["obfs"] = f(FieldKeys.OBFS)
                        if (f(FieldKeys.OBFS_PASSWORD).isNotBlank()) m["obfs-password"] = f(FieldKeys.OBFS_PASSWORD)
                    }
                    f(FieldKeys.UP_MBPS).toIntOrNull()?.takeIf { it > 0 }?.let { m["up"] = "$it Mbps" }
                    f(FieldKeys.DOWN_MBPS).toIntOrNull()?.takeIf { it > 0 }?.let { m["down"] = "$it Mbps" }
                    f(FieldKeys.HOP_INTERVAL).takeIf { it.isNotBlank() }?.let { hi ->
                        MihomoFormats.parseDurationSeconds(hi)?.let { m["hop-interval"] = it }
                    }
                    applyStream(m, p, type)
                }
                Protocols.TUIC -> {
                    m["type"] = "tuic"
                    m["uuid"] = f(FieldKeys.UUID)
                    m["password"] = f(FieldKeys.PASSWORD)
                    f(FieldKeys.CONGESTION_CONTROL).takeIf { it.isNotBlank() }?.let { m["congestion-controller"] = it.trim().lowercase() }
                    f(FieldKeys.UDP_RELAY_MODE).takeIf { it.isNotBlank() }?.let { m["udp-relay-mode"] = it.trim().lowercase() }
                    if (p.fieldBool(FieldKeys.ZERO_RTT)) m["reduce-rtt"] = true
                    f(FieldKeys.HEARTBEAT).takeIf { it.isNotBlank() }?.let { hb ->
                        MihomoFormats.parseDurationSeconds(hb)?.let { m["heartbeat-interval"] = it }
                    }
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.WIREGUARD -> {
                    m["type"] = "wireguard"
                    val addrs = split(f(FieldKeys.LOCAL_ADDRESS))
                    val v4 = addrs.filter { !it.contains(':') }.map { if (it.contains('/')) it else "$it/32" }
                    val v6 = addrs.filter { it.contains(':') }.map { if (it.contains('/')) it else "$it/128" }
                    if (v4.size > 1 || v6.size > 1) return null
                    if (v4.size == 1) m["ip"] = v4.first()
                    if (v6.size == 1) m["ipv6"] = v6.first()
                    m["private-key"] = f(FieldKeys.PRIVATE_KEY)
                    m["public-key"] = f(FieldKeys.PEER_PUBLIC_KEY)
                    if (f(FieldKeys.PRE_SHARED_KEY).isNotBlank()) m["pre-shared-key"] = f(FieldKeys.PRE_SHARED_KEY)
                    val reserved = split(f(FieldKeys.RESERVED)).mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..255 } }
                    if (reserved.isNotEmpty()) m["reserved"] = reserved
                    f(FieldKeys.MTU).toIntOrNull()?.takeIf { it > 0 }?.let { m["mtu"] = it }
                    m["udp"] = true
                    f(FieldKeys.PERSISTENT_KEEPALIVE).toIntOrNull()?.takeIf { it > 0 }?.let { m["persistent-keepalive"] = it }
                }
                Protocols.SSH -> {
                    m["type"] = "ssh"
                    m["username"] = f(FieldKeys.USERNAME)
                    if (f(FieldKeys.PASSWORD).isNotBlank()) m["password"] = f(FieldKeys.PASSWORD)
                    if (f(FieldKeys.SSH_PRIVATE_KEY).isNotBlank()) {
                        m["private-key"] = f(FieldKeys.SSH_PRIVATE_KEY)
                        if (f(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE).isNotBlank()) m["private-key-passphrase"] = f(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE)
                    }
                    if (f(FieldKeys.HOST_KEY).isNotBlank()) m["host-key"] = split(f(FieldKeys.HOST_KEY))
                }
                Protocols.SOCKS -> {
                    m["type"] = "socks5"
                    if (f(FieldKeys.USERNAME).isNotBlank()) m["username"] = f(FieldKeys.USERNAME)
                    if (f(FieldKeys.PASSWORD).isNotBlank()) m["password"] = f(FieldKeys.PASSWORD)
                    m["udp"] = true
                    if (tlsEnabled(p, type)) {
                        m["tls"] = true
                        val sni = f(FieldKeys.SNI).ifBlank { if (isIp(server)) "" else server }
                        if (sni.isNotBlank()) m["sni"] = sni
                        if (p.fieldBool(FieldKeys.INSECURE) || p.fieldBool(FieldKeys.ALLOW_INSECURE)) m["skip-cert-verify"] = true
                        f(FieldKeys.FINGERPRINT).trim().lowercase().takeIf { it.isNotBlank() }?.let { m["fingerprint"] = it }
                    }
                }
                Protocols.HTTP -> {
                    m["type"] = "http"
                    if (f(FieldKeys.USERNAME).isNotBlank()) m["username"] = f(FieldKeys.USERNAME)
                    if (f(FieldKeys.PASSWORD).isNotBlank()) m["password"] = f(FieldKeys.PASSWORD)
                    if (tlsEnabled(p, type)) {
                        m["tls"] = true
                        val sni = f(FieldKeys.SNI).ifBlank { if (isIp(server)) "" else server }
                        if (sni.isNotBlank()) m["sni"] = sni
                        if (p.fieldBool(FieldKeys.INSECURE) || p.fieldBool(FieldKeys.ALLOW_INSECURE)) m["skip-cert-verify"] = true
                        f(FieldKeys.FINGERPRINT).trim().lowercase().takeIf { it.isNotBlank() }?.let { m["fingerprint"] = it }
                    }
                    val headers = parseHeaders(f(FieldKeys.EXTRA_HEADERS))
                    if (headers.isNotEmpty()) m["headers"] = headers
                }
                else -> return null
            }
            return m
        }

        for ((i, p) in profiles.withIndex()) {
            if (p.id !in validIds) continue
            val detour = p.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }?.let { profileById[it] }
            var dialer: String? = null
            if (detour != null) {
                if (detour.id !in validIds || effectiveEngine(detour) != KernelEngine.MIHOMO) {
                    val idx = profileIndex[p.id] ?: i
                    if (p.id in hardProfileIds) err("MISSING_DETOUR", "profiles[$idx].detourProfileId", "链式代理目标「${detour.name}」不可用", "修正或移除该节点的链式代理设置")
                    else warn("PROFILE_SKIPPED", "profiles[$idx]", "节点「${p.name}」的链式代理目标不可用，已跳过")
                    continue
                }
                dialer = pTag(detour.id)
            }
            val proxy = addProxy(p, pTag(p.id), dialer) ?: continue
            proxies += proxy
            proxyTags[p.id] = pTag(p.id)
        }

        // 组
        fun groupMembers(g: ProxyGroup): List<ProxyProfile> =
            profiles.withIndex().filter { (i, p) -> p.enabled && p.groupId == g.id && usable(p, i) && p.id !in invalidIds }
                .map { it.value }.sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))

        val referencedGroupIds = HashSet<String>()
        if (isRule) rules.filter { it.enabled }.forEach { r -> if (OutboundRefs.isGroup(r.outbound)) referencedGroupIds += OutboundRefs.groupId(r.outbound) }
        selectedGroup?.let { referencedGroupIds += it.id }
        for (g in groups) {
            if (g.type == GroupType.FOLDER || g.type == GroupType.CHAIN) continue
            val tags = groupMembers(g).mapNotNull { proxyTags[it.id] }.distinct()
            val referenced = g.id in referencedGroupIds
            if (tags.isEmpty()) {
                if (referenced) err("EMPTY_GROUP", "groups[${groupIndex[g.id]}].members", "分组「${g.name}」没有可用的 Mihomo 节点", "向分组添加可用节点或修改规则/选中项")
                else warn("EMPTY_GROUP_SKIPPED", "groups[${groupIndex[g.id]}]", "分组「${g.name}」没有可用节点，已跳过")
                continue
            }
            val name = gTag(g.id)
            groupTags[g.id] = name
            val m = LinkedHashMap<String, Any?>()
            m["name"] = name
            m["type"] = if (g.type == GroupType.URL_TEST) "url-test" else "select"
            m["proxies"] = tags
            if (g.type == GroupType.URL_TEST) {
                m["url"] = g.testUrl.ifBlank { settings.testUrl }.ifBlank { "https://www.gstatic.com/generate_204" }
                m["interval"] = g.testIntervalSeconds.coerceAtLeast(10)
                m["tolerance"] = g.toleranceMs.coerceAtLeast(0)
            }
            proxyGroups += m
        }

        // 链式 proxies
        for ((chainId, hops) in chainHops) {
            val tags = ChainTags.hopTags(chainId, hops.size)
            for ((i, hop) in hops.withIndex()) {
                if (hop.id !in validIds) {
                    err("CHAIN_HOP_INVALID", "groups[${groupIndex[chainId]}]", "链跳节点「${hop.name}」字段无效", "修正该节点字段或更换链跳")
                    continue
                }
                val dialer = if (i == 0) null else tags[i - 1]
                val proxy = addProxy(hop, tags[i], dialer)
                if (proxy != null) proxies += proxy
            }
            chainHopTags[chainId] = tags
            groupTags[chainId] = tags.last()
        }

        // 最终出站
        var finalTag = ""
        if (isDirect) {
            finalTag = "DIRECT"
        } else if (selectedChain != null) {
            val g = selectedChain
            val tag = groupTags[g.id]
            if (tag == null) {
                if (errors.none { it.path.startsWith("groups[${groupIndex[g.id]}]") }) {
                    err("CHAIN_NOT_READY", "groups[${groupIndex[g.id]}]", "链式分组「${g.name}」无法展开为出站链", "修正链跳后重试")
                }
            } else finalTag = tag
        } else if (selectedGroup != null) {
            val g = selectedGroup
            val tag = groupTags[g.id]
            if (tag == null) err("EMPTY_GROUP", "groups[${groupIndex[g.id]}].members", "选中的分组「${g.name}」没有可用节点", "向分组添加可用节点")
            else finalTag = tag
        } else if (selectedProfile != null) {
            val p = selectedProfile
            val tag = proxyTags[p.id]
            if (tag == null) {
                if (errors.none { it.code == "NO_ACTIVE_PROFILE" }) {
                    err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${p.name}」无法用于 Mihomo", "修正该节点或选择其他节点")
                }
            } else finalTag = tag
        }

        // GLOBAL 模式：显式生成 GLOBAL 选择组并把 finalTag 放首位，保证流量进来前就选中目标节点，
        // 不依赖引擎启动后通过 Clash API 第二次切换（避免先落到默认节点再切换的窗口）。
        // 1.0.11 起 GLOBAL 也写 mode: rule，流量通过 "MATCH,GLOBAL" 进入该组（组首项仍是 finalTag，
        // 默认选中即选中节点；组本身保留，兼容 Clash API 选择语义）。
        var globalGroupAdded = false
        if (settings.routeMode == RouteMode.GLOBAL && finalTag.isNotBlank() && finalTag != "DIRECT") {
            val names = LinkedHashSet<String>()
            names += finalTag
            for (proxy in proxies) {
                (proxy["name"] as? String)?.takeIf { it.isNotBlank() }?.let { names += it }
            }
            proxyGroups.add(0, linkedMapOf(
                "name" to "GLOBAL",
                "type" to "select",
                "proxies" to names.toList(),
            ))
            globalGroupAdded = true
        }

        // 规则
        val ruleLines = ArrayList<String>()
        fun resolveTarget(ref: String, path: String): String? {
            val r = ref.trim()
            return when {
                r == OutboundRefs.DIRECT -> "DIRECT"
                r == OutboundRefs.BLOCK -> "REJECT"
                r == OutboundRefs.DNS -> { err("UNSUPPORTED_RULE", "$path.outbound", "Mihomo 规则不能直接指向 DNS 出站", "改用 DNS 设置或其他出站"); null }
                r == OutboundRefs.PROXY -> {
                    if (finalTag.isBlank()) {
                        err("NO_ACTIVE_PROFILE", "$path.outbound", "规则默认出站 proxy 没有可用的选中节点", "先选择可用节点或切到直连")
                        null
                    } else finalTag
                }
                OutboundRefs.isProfile(r) -> {
                    val id = OutboundRefs.profileId(r)
                    proxyTags[id] ?: run {
                        err("MISSING_OUTBOUND", "$path.outbound", "规则引用的节点不存在、已禁用或不可用于 Mihomo", "重新选择规则出站")
                        null
                    }
                }
                OutboundRefs.isGroup(r) -> {
                    val id = OutboundRefs.groupId(r)
                    val g = groupById[id]
                    if (g == null) {
                        err("MISSING_OUTBOUND", "$path.outbound", "规则引用的分组不存在", "重新选择规则出站"); null
                    } else if (g.type == GroupType.FOLDER) {
                        err("GROUP_NOT_OUTBOUND", "$path.outbound", "分组「${g.name}」是普通文件夹，不能作为规则出站", "改为选择组/自动测速组或具体节点"); null
                    } else {
                        groupTags[id] ?: run {
                            err("MISSING_OUTBOUND", "$path.outbound", "规则引用的分组「${g.name}」没有可用 Mihomo 出站", "修正分组或选择其他出站"); null
                        }
                    }
                }
                else -> { err("MISSING_OUTBOUND", "$path.outbound", "不支持的规则出站「$ref」", "重新选择规则出站"); null }
            }
        }
        // FakeIP 段快速拒绝（规则/全局/直连三种模式、FakeIP 开/关都生效，永远排在第一条）。
        // 1.0.11：Mihomo 的 direct/global 模式会忽略 rules，所以 direct/global 也生成 mode: rule +
        // 仅安全规则 + MATCH（见下方 mode 与 MATCH 生成），否则 FakeIP 关闭/映射缺失时旧 198.18/15 缓存
        // 在 direct 下会被当真实 IP 直连拨号 5 秒超时、在 global 下会被交给 GLOBAL/节点。
        // FakeIP 开启时映射存在的连接在 Mihomo preHandleMetadata（tunnel/tunnel.go）里已还原成域名并清空
        // DstIP，本 IP 规则不会命中；映射缺失时内核直接返回 "fake DNS record missing" 快速失败
        // （未开启 sniffer，嗅探恢复失败后放弃连接），也不会走到本规则；FakeIP 关闭（redir-host）或
        // 跨内核残留的假 IP 则由本规则快速 REJECT，浏览器可重查 DNS。
        ruleLines += "IP-CIDR,198.18.0.0/15,REJECT,no-resolve"
        if (settings.ipv6Mode != Ipv6Mode.DISABLED) {
            ruleLines += "IP-CIDR6,fc00::/18,REJECT,no-resolve"
            ruleLines += "IP-CIDR6,2001:2::/48,REJECT,no-resolve"
        }
        // 内置：绕过局域网只在规则模式生效（全局模式语义是所有流量经 GLOBAL 组选中节点，不能因改用
        // mode: rule 后让此前被忽略的 LAN 直连规则突然生效）。
        if (isRule && settings.bypassLan) {
            for (cidr in BYPASS_LAN_IPV4) ruleLines += "IP-CIDR,$cidr,DIRECT,no-resolve"
            if (settings.ipv6Mode != Ipv6Mode.DISABLED) for (cidr in PRIVATE_IPV6) ruleLines += "IP-CIDR6,$cidr,DIRECT,no-resolve"
        }
        // 绕过大陆：Mihomo 使用内置离线 geodata（geosite.dat/geoip.dat），不读取 sing-box .srs。
        // 顺序：LAN 直连（上方） → GEOSITE,cn → GEOIP,cn → 用户规则 → MATCH 选中节点。
        if (isRule && settings.bypassCn) {
            ruleLines += "GEOSITE,cn,DIRECT"
            ruleLines += "GEOIP,cn,DIRECT,no-resolve"
        }
        if (isRule) {
            for ((index, rule) in rules.withIndex()) {
                if (!rule.enabled) continue
                val path = "rules[$index]"
                val values = split(rule.value)
                if (values.isEmpty()) { err("INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值"); continue }
                val target = resolveTarget(rule.outbound, path) ?: continue
                val type = when (rule.type) {
                    RuleType.DOMAIN -> "DOMAIN"
                    RuleType.DOMAIN_SUFFIX -> "DOMAIN-SUFFIX"
                    RuleType.DOMAIN_KEYWORD -> "DOMAIN-KEYWORD"
                    RuleType.DOMAIN_REGEX -> "DOMAIN-REGEX"
                    RuleType.IP_CIDR -> "IP-CIDR"
                    RuleType.PORT -> "DST-PORT"
                    RuleType.PROTOCOL -> "NETWORK"
                    RuleType.GEOSITE -> "GEOSITE"
                    RuleType.GEOIP -> "GEOIP"
                    RuleType.PACKAGE -> "PROCESS-NAME"
                    RuleType.UID -> "UID"
                    RuleType.INBOUND -> "IN-TYPE"
                }
                for (value in values) {
                    val v = if (rule.type == RuleType.INBOUND) {
                        when (value) {
                            "tun-in" -> "tun"
                            "mixed-in" -> "mixed"
                            else -> value
                        }
                    } else value
                    val body = "$type,$v"
                    if (rule.invert) ruleLines += "NOT,(($body)),$target" else ruleLines += "$body,$target"
                }
            }
        }
        // 最终出站：规则模式用选中节点/组，直连模式 MATCH DIRECT（全直连），全局模式 MATCH GLOBAL
        // （GLOBAL 组首项固定为选中出站，保留显式 GLOBAL 组及 Clash API 选择语义）。
        when (settings.routeMode) {
            RouteMode.DIRECT -> ruleLines += "MATCH,DIRECT"
            RouteMode.GLOBAL -> if (globalGroupAdded) {
                ruleLines += "MATCH,GLOBAL"
            } else if (finalTag.isNotBlank()) {
                ruleLines += "MATCH,$finalTag"
            }
            RouteMode.RULE -> if (finalTag.isNotBlank()) ruleLines += "MATCH,$finalTag"
        }

        // DNS
        val dns = settings.dns
        val remoteProxy = if (!isDirect) finalTag.takeIf { it.isNotBlank() && it != "DIRECT" } else null
        fun dnsServer(server: DnsServerConfig, detourProxy: String?): String? {
            if (server.host.isBlank()) return null
            val host = server.host.trim().removePrefix("[").removeSuffix("]")
            // URL 里的 IPv6 必须带方括号，否则 Mihomo 解析 udp://2400:...:53 会报端口错误。
            val urlHost = if (host.contains(':')) "[$host]" else host
            val scheme = when (server.protocol) {
                DnsProtocol.UDP -> "udp"
                DnsProtocol.TCP -> "tcp"
                DnsProtocol.TLS -> "tls"
                DnsProtocol.HTTPS -> "https"
                DnsProtocol.QUIC -> "quic"
            }
            val defaultPort = when (server.protocol) {
                DnsProtocol.TLS, DnsProtocol.QUIC -> 853
                DnsProtocol.HTTPS -> 443
                else -> 53
            }
            val base = if (server.protocol == DnsProtocol.HTTPS) {
                val path = server.path.ifBlank { "/dns-query" }
                "https://$urlHost:${server.port}$path"
            } else "$scheme://$urlHost:${server.port}"
            val withDefaults = base
            val suffix = detourProxy?.let { "#$it" } ?: ""
            return withDefaults + suffix
        }
        val remoteDns = dnsServer(dns.remote, if (dns.remote.detour.name == "PROXY") remoteProxy else null)
        val directDns = dnsServer(dns.direct, null)
        // 直连模式不得引用远程 DNS（包括用户 DNS 规则里的 REMOTE 目标）；统一落到直连 DNS。
        val remoteList = if (isDirect) emptyList() else listOfNotNull(remoteDns)
        val directList = listOfNotNull(directDns)
        val policy = LinkedHashMap<String, Any?>()
        for ((index, rule) in dns.rules.withIndex()) {
            if (!rule.enabled) continue
            val path = "settings.dns.rules[$index]"
            val values = split(rule.value)
            if (values.isEmpty()) { err("INVALID_RULE", "$path.value", "DNS 规则值为空", "填写域名或规则集名称"); continue }
            val servers = when (rule.target) {
                DnsTarget.REMOTE -> if (isDirect) directList else remoteList
                DnsTarget.DIRECT -> directList
                DnsTarget.REJECT -> { err("UNSUPPORTED_DNS_RULE", path, "Mihomo DNS 规则不支持 REJECT 目标", "改用其他目标或内核"); emptyList() }
            }
            if (servers.isEmpty()) continue
            val keys = when (rule.type) {
                DnsRuleType.DOMAIN -> values.map { it }
                DnsRuleType.DOMAIN_SUFFIX -> values.map { "+.$it" }
                DnsRuleType.DOMAIN_KEYWORD -> {
                    err("UNSUPPORTED_DNS_RULE", "$path.type", "Mihomo nameserver-policy 不支持 DOMAIN_KEYWORD 规则", "改用 DOMAIN/DOMAIN_SUFFIX 规则")
                    emptyList()
                }
                DnsRuleType.GEOSITE -> values.map { "geosite:$it" }
            }
            for (key in keys) policy[key] = servers
        }
        if (isRule && settings.bypassCn) {
            if (directList.isEmpty()) {
                err("UNSUPPORTED_DNS", "settings.bypassCn", "绕过大陆需要可用的直连 DNS 来解析国内域名，当前直连 DNS 为空", "配置直连 DNS 或关闭绕过大陆")
            } else {
                // 国内域名走直连 DNS，和 GEOSITE,cn,DIRECT 的路由保持一致，避免 DNS 走代理泄漏。
                policy["geosite:cn"] = directList
            }
        }
        // DIRECT 目标域名解析不能依赖走不通的远程 DoH；default-nameserver 必须用纯 IP 的 UDP/TCP 直连 DNS 做 bootstrap。
        // 三种路由模式都会生成 default-nameserver，因此 GLOBAL 也要校验，否则会在内核启动时才失败。
        val bootstrapHost = dns.direct.host.trim()
        val bootstrapOk = (dns.direct.protocol == DnsProtocol.UDP || dns.direct.protocol == DnsProtocol.TCP) && isIp(bootstrapHost)
        if (!bootstrapOk) {
            err(
                "DNS_BOOTSTRAP_INVALID",
                "settings.dns.direct",
                "Mihomo 的 default-nameserver 必须是纯 IP 的 UDP/TCP 直连 DNS 做 bootstrap（当前 dns.direct=${dns.direct.protocol.name} ${dns.direct.host}）",
                "把直连 DNS 改为如 udp://223.5.5.5:53，或关闭 DNS/改用其他内核",
            )
        }
        if (dns.resolveProxyDomainsVia == DnsTarget.REMOTE && remoteList.isNotEmpty()) {
            warn("DNS_PROXY_RESOLVE_DIRECT", "settings.dns.resolveProxyDomainsVia", "Mihomo 解析代理服务器域名使用直连 DNS(bootstrap) 以避免循环依赖，REMOTE 设置仅对普通 DNS 生效")
        }
        val dnsEnabled = remoteList.isNotEmpty() || directList.isNotEmpty()
        val dnsMap: Map<String, Any?>? = if (!dnsEnabled) null else LinkedHashMap<String, Any?>().apply {
            put("enable", true)
            put("ipv6", settings.ipv6Mode != Ipv6Mode.DISABLED)
            put("enhanced-mode", if (fakeIpActive) "fake-ip" else "redir-host")
            if (fakeIpActive) {
                put("fake-ip-range", "198.18.0.0/15")
                if (isRule && settings.bypassCn) {
                    // 国内域名不分配 FakeIP，走直连 DNS 解析；与 GEOSITE,cn,DIRECT 语义一致。
                    put("fake-ip-filter", listOf("geosite:cn"))
                }
            }
            val finalServers = if (isDirect) directList else when (dns.finalTarget) {
                DnsTarget.REMOTE -> remoteList
                DnsTarget.DIRECT -> directList
                DnsTarget.REJECT -> { err("UNSUPPORTED_DNS", "settings.dns.finalTarget", "Mihomo DNS 不支持 REJECT final", "改用远程或直连 DNS"); remoteList }
            }
            if (finalServers.isNotEmpty()) put("nameserver", finalServers)
            // 代理服务器域名解析只用直连 bootstrap，避免 remote 走代理时循环依赖；DIRECT 目标也用直连 DNS。
            if (directList.isNotEmpty()) {
                put("proxy-server-nameserver", directList)
                put("default-nameserver", directList)
            }
            if (policy.isNotEmpty()) put("nameserver-policy", policy)
        }

        // 入站 / TUN
        val root = LinkedHashMap<String, Any?>()
        // 1.0.11：三种路由模式统一写 mode: rule。Mihomo 的 direct/global 模式会完全忽略 rules，
        // 1.0.10 的 FakeIP 段 REJECT 在 direct/global 无法生效（旧缓存假 IP 直连 5 秒超时或被交给节点）。
        // direct 用 MATCH,DIRECT 保持全直连语义，global 用 MATCH,GLOBAL 保持显式 GLOBAL 组/选中语义，
        // 规则模式行为不变；安全规则（FakeIP 段 REJECT）在三种模式下都参与匹配。
        root["mode"] = "rule"
        root["log-level"] = when (settings.logLevel.wire) {
            "warn" -> "warning"
            else -> if (settings.logLevel.wire == "debug") "debug" else if (settings.logLevel.wire == "error") "error" else "info"
        }
        root["ipv6"] = settings.ipv6Mode != Ipv6Mode.DISABLED
        // geodata-mode:true -> GEOIP 规则使用随包 geoip.dat，而不是运行时下载/缺失的 MMDB。
        root["geodata-mode"] = true
        // 随 APK 离线 geodata：运行时禁止 Mihomo 自动在线更新，更新只能随发版（scripts/fetch-geodata.sh）。
        root["geo-auto-update"] = false
        // 持久化 FakeIP 映射（缓存文件在 homeDir/cache.db），重启/重载后旧 fakeip 连接可恢复。
        root["profile"] = linkedMapOf<String, Any?>(
            "store-selected" to false,
            "store-fake-ip" to settings.dns.fakeIp,
        )
        if (settings.localMixedEnabled) {
            root["mixed-port"] = settings.localSocksPort
            if (settings.lanShareEnabled) {
                root["allow-lan"] = true
                root["bind-address"] = "*"
                if (settings.lanUsername.isBlank() || settings.lanPassword.isBlank()) {
                    err("LAN_NO_AUTH", "settings.lanShareEnabled", "局域网共享需要设置用户名和密码", "填写局域网用户名/密码，或关闭局域网共享")
                } else {
                    root["authentication"] = listOf("${settings.lanUsername}:${settings.lanPassword}")
                }
            } else {
                root["allow-lan"] = false
                root["bind-address"] = "127.0.0.1"
            }
        }
        if (dnsMap != null) root["dns"] = dnsMap
        root["proxies"] = proxies
        if (proxyGroups.isNotEmpty()) root["proxy-groups"] = proxyGroups
        root["rules"] = ruleLines
        if (settings.serviceMode == ServiceMode.VPN) {
            root["tun"] = LinkedHashMap<String, Any?>().apply {
                put("enable", true)
                put("stack", when (settings.tunStack.wire) {
                    "system" -> "system"
                    "gvisor" -> "gvisor"
                    else -> "mixed"
                })
                put("auto-route", false)
                put("auto-detect-interface", false)
                put("mtu", settings.tunMtu)
                put("dns-hijack", listOf("any:53"))
                put("file-descriptor", 0)
            }
        }

        if (errors.isNotEmpty()) return EngineConfigResult.Failure(engine, errors.distinct())
        if (finalTag.isBlank()) {
            return EngineConfigResult.Failure(engine, listOf(ConfigMessage("NO_ACTIVE_PROFILE", "selectedProfileId", "没有可用的选中节点，无法确定默认出站", "先选择可用节点或切换到直连")))
        }
        return EngineConfigResult.Success(
            engine = engine,
            format = format,
            content = MihomoYaml.encode(root),
            warnings = warnings.distinct(),
            profileTags = proxyTags,
            groupTags = groupTags,
            finalTag = finalTag,
            ruleSetFiles = emptyList(),
            chainHopTags = chainHopTags,
            chainHopProfiles = chainHops.mapValues { (_, hops) -> hops.map { it.id } },
        )
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (line in raw.split('\n', '\r')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOf(':')
            if (idx > 0) {
                val name = trimmed.substring(0, idx).trim()
                val value = trimmed.substring(idx + 1).trim()
                if (name.isNotEmpty()) result[name] = value
            }
        }
        return result
    }
}
