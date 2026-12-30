package com.yuybox.app.service

import android.content.Context
import android.os.Build
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.util.ProcFsSocketOwner
import com.yuybox.core.config.ConfigPlatform
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues

/** Snapshot only the packages referenced by active rules. Never pick the first package of a shared UID. */
internal data class AppRouteHost(
    val packageUids: Map<String, Int>,
    val platform: ConfigPlatform,
) {
    companion object {
        fun read(context: Context, rules: List<RouteRule>, settings: AppSettings, excludeSelf: Boolean): AppRouteHost {
            val pm = context.packageManager
            return resolve(
                rules, settings, context.applicationInfo.uid.takeIf { excludeSelf },
                lookupAvailable = { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || ProcFsSocketOwner.available() },
                uidForPackage = { pm.getPackageUid(it, 0) },
                packagesForUid = { pm.getPackagesForUid(it)?.toList().orEmpty() },
            )
        }

        internal fun resolve(
            rules: List<RouteRule>, settings: AppSettings, excludedSelf: Int?,
            lookupAvailable: () -> Boolean, uidForPackage: (String) -> Int, packagesForUid: (Int) -> List<String>,
        ): AppRouteHost {
            val uids = linkedSetOf<Int>()
            val packages = linkedMapOf<String, Int>()
            for (rule in rules) {
                if (!rule.enabled) continue
                when (rule.type) {
                    RuleType.PACKAGE -> for (pkg in RuleValues.split(rule.type, rule.value).distinct()) {
                        val uid = runCatching { uidForPackage(pkg) }.getOrNull() ?: continue
                        if (uid <= 0 || runCatching { packagesForUid(uid).singleOrNull() }.getOrNull() != pkg) continue
                        packages[pkg] = uid
                        uids += uid
                    }
                    RuleType.UID -> RuleValues.split(rule.type, rule.value).mapNotNullTo(uids) { it.toIntOrNull() }
                    else -> Unit
                }
            }
            val excluded = mutableSetOf<Int>()
            if (excludedSelf != null) excluded += excludedSelf
            if (settings.perAppVpnEnabled && uids.isNotEmpty()) {
                val listed = settings.perAppVpnPackages.map { it.trim() }.toSet()
                for (uid in uids) {
                    val names = runCatching { packagesForUid(uid) }.getOrNull()
                    if (names.isNullOrEmpty() || names.any { it in listed } != (settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST)) {
                        excluded += uid
                    }
                }
            }
            return AppRouteHost(packages, ConfigPlatform(
                androidProcessLookupAvailable = rules.none { it.enabled && (it.type == RuleType.PACKAGE || it.type == RuleType.UID) } || lookupAvailable(),
                excludedAppUids = excluded,
            ))
        }

        /** A reinstall can change a package's UID or reassign its old UID while a tunnel is alive. */
        fun owner(uid: Int, packages: List<String>, bindings: Map<String, Int>): SocketOwner? {
            if (uid <= 0) return null
            if (bindings.isNotEmpty()) {
                if (packages.isEmpty()) return null
                if (bindings.containsValue(uid) && packages.singleOrNull()?.let { bindings[it] } != uid) return null
                if (packages.any { it in bindings && bindings[it] != uid }) return null
            }
            return SocketOwner(userId = uid, userName = packages.singleOrNull().orEmpty(), packages = packages)
        }
    }
}
