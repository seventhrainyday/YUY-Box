package com.yuybox.core.config.root

import com.yuybox.core.config.*
import com.yuybox.core.model.*
import kotlinx.serialization.json.*

/** Compile the same routing policy for native transparent, native TUN and SOCKS bridge sessions. */
object RootConfigCompiler {
    fun generate(request: ConfigRequest, plan: RootUidPlan): ConfigResult {
        val engine = EngineSelection.resolve(request)
        val settings = RootPolicy.sessionSettings(request.settings)
        val mode = settings.serviceMode
        RootPolicy.validate(settings, engine)
        if (plan.channelUids.size > RootPolicy.MAX_UIDS) throw RootFailure(RootError.ROOT_TOO_MANY_UIDS)
        if (!RootPolicy.preservesUid(mode) && plan.channelUids.isNotEmpty()) {
            throw RootFailure(RootError.ROOT_APP_RULE_UNSUPPORTED)
        }
        val tags = plan.tags.toSet()
        val activeRules = RootAppRules.specialize(settings, request.rules, plan) { pkg ->
            plan.packageUids[pkg] ?: throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED)
        }
        val transformed = activeRules.map { rule ->
            if (!rule.enabled) rule else when (rule.type) {
                RuleType.PACKAGE, RuleType.UID -> {
                    val ids = RuleValues.split(rule.type, rule.value).map { token ->
                        if (rule.type == RuleType.PACKAGE) plan.packageUids[token]
                            ?: throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED)
                        else token.toIntOrNull() ?: throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED)
                    }
                    rule.copy(type = RuleType.INBOUND, value = ids.joinToString(",") { RootPolicy.tag(it) })
                }
                RuleType.INBOUND -> rule.copy(value = RuleValues.split(rule.type, rule.value).flatMap {
                    when (it) {
                        "tun-in" -> plan.tags
                        "mixed-in", RouteProbeListener.TAG -> throw RootFailure(RootError.ROOT_COMBINATION_UNSUPPORTED)
                        else -> listOf(it)
                    }
                }.joinToString(","))
                else -> rule
            }
        }
        // This copy selects the shared generators' outbound/routing code. Root owns every
        // listener, UID policy, DNS interception and route; no Android VPN or user mixed listener is opened.
        val coreRequest = request.copy(
            settings = settings.copy(serviceMode = ServiceMode.PROXY_ONLY, perAppVpnEnabled = false),
            rules = transformed,
            platform = request.platform.copy(
                isAndroid = false, tunAvailable = false, ipv6Available = false,
                androidProcessLookupAvailable = false, excludedAppUids = emptySet(), routeProbe = null,
            ),
            packageUidMap = emptyMap(),
        )
        val generated = when (engine) {
            KernelEngine.SING_BOX -> singBox(coreRequest, plan, mode)
            KernelEngine.MIHOMO -> MihomoConfigGenerator.generateRoot(
                coreRequest, tags, mihomoOverrides(settings, plan, mode), "127.0.0.1:${RootPolicy.DNS_PORT}",
            ).configResult()
            KernelEngine.XRAY -> xray(coreRequest, plan, mode)
        }
        if (generated !is ConfigResult.Success) return generated
        val warnings = generated.warnings.filterNot { it.code == "PROXY_ONLY_SYSTEM_DNS" }.toMutableList()
        if (activeRules != request.rules && settings.routeMode == RouteMode.RULE) warnings += ConfigMessage(
            "ROOT_APP_RULE_SCOPE_SPECIALIZED", "rules",
            "已按本次应用截流范围等价计算恒真或恒假的应用出站规则；用户保存的规则未修改",
        )
        if (mode == ServiceMode.ROOT_TUN && engine == KernelEngine.XRAY) warnings += ConfigMessage(
            "ROOT_TUN_USES_SOCKS_BRIDGE", "settings.serviceMode",
            "Xray 的 TUN(ROOT) 使用 TUN2SOCKS 桥接到本地 SOCKS 入站",
        )
        if (mode == ServiceMode.ROOT_REDIRECT) warnings += ConfigMessage(
            "ROOT_REDIRECT_UDP_BLOCKED", "settings.serviceMode",
            "REDIRECT(ROOT) 只代理 TCP；DNS 的 TCP/UDP 53 由独立 DNS 处理，其余受管 UDP 被阻断",
        )
        return generated.copy(warnings = warnings.distinct())
    }

    private fun singBox(request: ConfigRequest, plan: RootUidPlan, mode: ServiceMode): ConfigResult {
        val generated = ConfigGenerator.generateRoot(request, plan.tags.toSet())
        if (generated !is ConfigResult.Success) return generated
        val root = AppJson.parseToJsonElement(generated.json).jsonObject.toMutableMap()
        root["inbounds"] = buildJsonArray {
            if (RootPolicy.usesNativeTun(mode, KernelEngine.SING_BOX)) {
                add(buildJsonObject {
                    put("type", "tun"); put("tag", RootPolicy.DEFAULT_TAG)
                    put("interface_name", RootPolicy.TUN_NAME)
                    putJsonArray("address") { add(RootPolicy.TUN_ADDRESS) }
                    put("mtu", request.settings.tunMtu); put("stack", request.settings.tunStack.wire)
                    put("auto_route", false); put("auto_redirect", false); put("dns_mode", "disabled")
                })
            } else {
                val type = when {
                    RootPolicy.usesBridge(mode, KernelEngine.SING_BOX) -> "socks"
                    mode == ServiceMode.ROOT_REDIRECT -> "redirect"
                    else -> "tproxy"
                }
                plan.tags.forEachIndexed { index, tag -> add(buildJsonObject {
                    put("type", type); put("tag", tag)
                    put("listen", "127.0.0.1"); put("listen_port", plan.ports[index])
                }) }
            }
            // The first route sends this exact TCP/UDP listener to the built-in DNS.
            add(buildJsonObject {
                put("type", "direct"); put("tag", RootPolicy.DNS_TAG)
                put("listen", "127.0.0.1"); put("listen_port", RootPolicy.DNS_PORT)
            })
        }
        val route = root.getValue("route").jsonObject.toMutableMap()
        route.remove("find_process")
        route["rules"] = buildJsonArray {
            add(buildJsonObject {
                putJsonArray("inbound") { add(RootPolicy.DNS_TAG) }
                put("action", "hijack-dns")
            })
            route.getValue("rules").jsonArray.forEach { add(it) }
        }
        root["route"] = JsonObject(route)
        root["log"] = buildJsonObject { put("disabled", true) }
        root.remove("experimental")
        return generated.copy(json = encode(root))
    }

    private fun mihomoOverrides(settings: AppSettings, plan: RootUidPlan, mode: ServiceMode): Map<String, Any?> {
        val listeners = if (RootPolicy.usesNativeTun(mode, KernelEngine.MIHOMO)) listOf(linkedMapOf<String, Any?>(
            "name" to RootPolicy.DEFAULT_TAG, "type" to "tun",
            "device" to RootPolicy.TUN_NAME, "inet4-address" to listOf(RootPolicy.TUN_ADDRESS),
            "mtu" to settings.tunMtu, "stack" to settings.tunStack.wire,
            "auto-route" to false, "auto-redirect" to false, "auto-detect-interface" to false,
            "dns-mode" to "disabled", "dns-hijack" to listOf("any:53"),
        )) else {
            val type = when {
                RootPolicy.usesBridge(mode, KernelEngine.MIHOMO) -> "socks"
                mode == ServiceMode.ROOT_REDIRECT -> "redir"
                else -> "tproxy"
            }
            plan.tags.mapIndexed { index, tag -> linkedMapOf<String, Any?>(
                "name" to tag, "type" to type, "listen" to "127.0.0.1", "port" to plan.ports[index],
            ).apply { if (type != "redir") put("udp", true) } }
        }
        return linkedMapOf(
            "listeners" to listeners, "log-level" to "silent", "find-process-mode" to "off",
            "allow-lan" to false, "bind-address" to "127.0.0.1",
        )
    }

    private fun xray(request: ConfigRequest, plan: RootUidPlan, mode: ServiceMode): ConfigResult {
        val generated = XrayConfigGenerator.generateRoot(request, plan.tags.toSet()).configResult()
        if (generated !is ConfigResult.Success) return generated
        val root = AppJson.parseToJsonElement(generated.json).jsonObject.toMutableMap()
        val bridge = RootPolicy.usesBridge(mode, KernelEngine.XRAY)
        root["inbounds"] = buildJsonArray {
            plan.tags.forEachIndexed { index, tag -> add(buildJsonObject {
                put("tag", tag); put("listen", "127.0.0.1"); put("port", plan.ports[index])
                put("protocol", if (bridge) "socks" else "dokodemo-door")
                putJsonObject("settings") {
                    if (bridge) {
                        put("auth", "noauth"); put("udp", true); put("ip", "127.0.0.1")
                    } else {
                        put("network", if (mode == ServiceMode.ROOT_REDIRECT) "tcp" else "tcp,udp")
                        put("followRedirect", true)
                    }
                }
                if (!bridge) putJsonObject("streamSettings") {
                    putJsonObject("sockopt") { put("tproxy", if (mode == ServiceMode.ROOT_REDIRECT) "redirect" else "tproxy") }
                }
                if (request.settings.sniffEnabled) putJsonObject("sniffing") {
                    put("enabled", true)
                    putJsonArray("destOverride") { add("http"); add("tls"); add("quic") }
                    put("metadataOnly", false); put("routeOnly", false)
                }
            }) }
            add(buildJsonObject {
                put("tag", RootPolicy.DNS_TAG); put("protocol", "dokodemo-door")
                put("listen", "127.0.0.1"); put("port", RootPolicy.DNS_PORT)
                putJsonObject("settings") {
                    put("network", "tcp,udp"); put("address", "127.0.0.1"); put("port", 53)
                }
            })
        }
        val routing = root.getValue("routing").jsonObject.toMutableMap()
        routing["rules"] = buildJsonArray {
            add(buildJsonObject {
                put("type", "field"); putJsonArray("inboundTag") { add(RootPolicy.DNS_TAG) }
                put("outboundTag", "dns")
            })
            routing.getValue("rules").jsonArray.forEach { add(it) }
        }
        root["routing"] = JsonObject(routing)
        // Also stop intercepted AAAA queries: per-query options can override DNS queryStrategy.
        root["outbounds"] = buildJsonArray {
            root.getValue("outbounds").jsonArray.forEach { outbound ->
                if (outbound.jsonObject["tag"]?.jsonPrimitive?.content != "dns") add(outbound) else {
                    val dns = outbound.jsonObject.toMutableMap()
                    dns["settings"] = buildJsonObject {
                        putJsonArray("rules") {
                            add(buildJsonObject { put("action", "return"); put("qType", "28"); put("rCode", 0) })
                            add(buildJsonObject { put("action", "hijack"); put("qType", "1") })
                            add(buildJsonObject { put("action", "return"); put("rCode", 0) })
                        }
                    }
                    add(JsonObject(dns))
                }
            }
        }
        root["log"] = buildJsonObject { put("access", "none"); put("error", "none"); put("loglevel", "none") }
        return generated.copy(json = encode(root))
    }

    private fun EngineConfigResult.configResult(): ConfigResult = when (this) {
        is EngineConfigResult.Failure -> ConfigResult.Failure(errors)
        is EngineConfigResult.Success -> ConfigResult.Success(
            json = content, warnings = warnings, profileTags = profileTags, groupTags = groupTags,
            finalTag = finalTag, ruleSetFiles = ruleSetFiles, chainHopTags = chainHopTags, chainHopProfiles = chainHopProfiles,
        )
    }

    private fun encode(root: Map<String, JsonElement>): String =
        PrettyJson.encodeToString(JsonObject.serializer(), JsonObject(root))
}
