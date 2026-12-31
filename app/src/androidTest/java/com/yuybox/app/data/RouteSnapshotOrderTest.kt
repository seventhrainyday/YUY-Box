package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.planRoutingRules
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RouteSnapshotOrderTest {
    private fun withRepository(test: suspend (YuyRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            test(YuyRepository(db, SecretCipher(context), SettingsRepository(store, SettingsCodec({ it }, { it }))))
        } finally {
            db.close()
            scope.cancel()
            file.delete()
        }
    }

    @Test fun tiedRulePrioritiesPreserveBackupOrderInBothFlowsAndConfig() = withRepository { repo ->
        val rows = listOf(
            RouteRule("z", RuleType.DOMAIN, "first.example.org", sortOrder = -1),
            RouteRule("B", RuleType.DOMAIN, "second.example.org", outbound = OutboundRefs.DIRECT),
            RouteRule("a", RuleType.DOMAIN, "third.example.org"),
            RouteRule("A", RuleType.DOMAIN, "last.example.org", sortOrder = 1),
        )
        // Old Room data has no backup index, so its tie-breaker must remain deterministic.
        for (rule in rows.reversed()) repo.saveRule(rule)
        assertEquals(rows, repo.snapshotRules())
        assertEquals(rows, repo.rules.first())

        for (input in listOf(rows.reversed(), rows)) {
            val backup = RepoSnapshot(
                profiles = listOf(ProxyProfile("p-z", Protocols.SOCKS, "Zulu", "z.example.org", 443)),
                rules = input,
            )
            repo.restoreAll(backup)
            val expected = input.sortedBy { it.sortOrder }.mapIndexed { i, rule -> rule.copy(sortOrder = i) }
            val snapshot = repo.snapshot()
            assertEquals(expected, snapshot.rules)
            assertEquals(expected, repo.rules.first())
            assertEquals(xrayConfig(backup), xrayConfig(snapshot))
        }
    }

    @Test fun appliedTemplateGeneratesIdenticalXrayConfigFromSnapshotAndFlows() = withRepository { repo ->
        // Insert in reverse display order. The middle rows tie on both sortOrder and NOCASE name.
        val rows = listOf(
            Triple("a", "Beta", 0), Triple("d", "ALPHA", 0),
            Triple("b", "alpha", 0), Triple("z", "Zulu", -1),
        )
        for ((id, name, order) in rows) {
            repo.saveGroup(ProxyGroup("g-$id", name, sortOrder = order))
            repo.saveProfile(ProxyProfile("p-$id", Protocols.SOCKS, name, "$id.example.org", 443,
                groupId = "g-$id", sortOrder = order))
        }
        val before = repo.snapshot()
        val plan = planRoutingRules(before.rules, RoutingTemplate.FEW,
            overrides = mapOf(RoutingCategory.TELEGRAM to OutboundRefs.profile("p-a")))
        repo.commitRuleBatch(before, plan.after)

        val connection = repo.snapshot()
        val editor = RepoSnapshot(repo.profiles.first(), repo.groups.first(), repo.rules.first())
        assertEquals(listOf("p-z", "p-b", "p-d", "p-a"), connection.profiles.map { it.id })
        assertEquals(listOf("g-z", "g-b", "g-d", "g-a"), connection.groups.map { it.id })
        assertEquals(plan.after, connection.rules)
        assertEquals(connection, editor)
        val applied = xrayConfig(connection)
        assertEquals(applied, xrayConfig(editor))
        // The old unordered snapshot reversed the selected and Telegram servers in dns-direct.domains.
        assertNotEquals(applied, xrayConfig(connection.copy(profiles = connection.profiles.reversed())))
    }

    private fun xrayConfig(snapshot: RepoSnapshot): String {
        val settings = AppSettings(defaultEngine = KernelEngine.XRAY, selectedProfileId = "p-z", localMixedEnabled = true)
        val request = ConfigRequest(snapshot.profiles, snapshot.groups, snapshot.rules, settings.selectedProfileId,
            settings, geoDataAvailable = true)
        return (EngineConfigs.generate(request, KernelEngine.XRAY) as EngineConfigResult.Success).content
    }
}
