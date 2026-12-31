package com.yuybox.core.config.root

import com.yuybox.core.config.*
import com.yuybox.core.model.*
import kotlinx.serialization.json.*

/** Convert identity conditions before normal validation, preserving ordering and logical inversion. */
object RootConfigCompiler {
    fun generate(request: ConfigRequest, plan: RootUidPlan): ConfigResult {
        val engine = EngineSelection.resolve(request)
        RootPolicy.validate(request.settings, engine)
        if (request.profiles.any { it.enabled && (it.engineOverride?.let { e -> e != KernelEngine.SING_BOX } == true || it.type.lowercase() in setOf("wireguard", "tailscale", "openvpn", "openconnect")) }) {
            throw RootFailure(RootError.ROOT_COMBINATION_UNSUPPORTED)
        }
        val transformed = (if (request.settings.routeMode == RouteMode.RULE) request.rules else emptyList()).map { rule ->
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
        val generated = ConfigGenerator.generateRoot(request.copy(
            settings = request.settings.copy(serviceMode = ServiceMode.PROXY_ONLY),
            rules = transformed,
            platform = request.platform.copy(isAndroid = false, tunAvailable = false, routeProbe = null),
            packageUidMap = emptyMap(),
        ), plan.tags.toSet())
        if (generated !is ConfigResult.Success) return generated
        val original = AppJson.parseToJsonElement(generated.json).jsonObject
        val root = original.toMutableMap()
        root["inbounds"] = buildJsonArray {
            plan.tags.forEachIndexed { index, tag -> add(buildJsonObject {
                put("type", "tproxy"); put("tag", tag)
                put("listen", "127.0.0.1"); put("listen_port", plan.ports[index])
            }) }
        }
        val route = root.getValue("route").jsonObject.toMutableMap()
        route.remove("find_process")
        root["route"] = JsonObject(route)
        // Root native stderr is private/discarded. Only the control plane emits fixed redacted status codes.
        root["log"] = buildJsonObject { put("disabled", true) }
        root.remove("experimental")
        return generated.copy(json = PrettyJson.encodeToString(JsonObject.serializer(), JsonObject(root)),
            warnings = generated.warnings.filterNot { it.code == "PROXY_ONLY_SYSTEM_DNS" })
    }
}
