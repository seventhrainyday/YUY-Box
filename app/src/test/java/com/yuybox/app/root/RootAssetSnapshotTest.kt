package com.yuybox.app.root

import com.yuybox.app.system.GeoDataProvisioner
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class RootAssetSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aRunningSnapshotRetainsTheCapturedRulesAfterTheSharedCacheChanges() {
        val root = temporary.newFolder("root")
        val cache = temporary.newFile("cache.srs").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val first = RootAssetSnapshot.create(root)
        first.ruleSet("geosite-cn", cache.readBytes())
        cache.writeBytes(byteArrayOf(4, 5, 6))
        val second = RootAssetSnapshot.create(root)
        second.ruleSet("geosite-cn", cache.readBytes())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(first.ruleSetDirectory, "geosite-cn.srs").readBytes())
        assertArrayEquals(byteArrayOf(4, 5, 6), File(second.ruleSetDirectory, "geosite-cn.srs").readBytes())
        assertNotEquals(first.directory, second.directory)
    }

    @Test fun aChangedGeoFileCannotReplaceTheVerifiedSnapshot() {
        val source = temporary.newFolder("shared")
        File(source, "geosite.dat").writeText("site snapshot")
        val ip = File(source, "geoip.dat").apply { writeText("ip snapshot") }
        val siteHash = GeoDataProvisioner.sha256Hex(File(source, "geosite.dat"))
        val ipHash = GeoDataProvisioner.sha256Hex(ip)
        val first = RootAssetSnapshot.create(temporary.newFolder("root"))
        first.geoData(source, siteHash, ipHash)
        ip.writeText("changed after validation")
        assertTrue(runCatching { first.geoData(source, siteHash, ipHash) }.isFailure)
        assertEquals("ip snapshot", File(first.directory, "geoip.dat").readText())
        assertEquals(ipHash, GeoDataProvisioner.sha256Hex(File(first.directory, "geoip.dat")))
    }

    @Test fun oldSnapshotCleanupPreservesTheNewSnapshotAndDoesNotFollowSymlinks() {
        val root = temporary.newFolder("root")
        val old = RootAssetSnapshot.create(root)
        val keep = RootAssetSnapshot.create(root)
        val unrelated = File(root, "unrelated").apply { mkdir() }
        val outside = temporary.newFolder("outside")
        val data = File(outside, "retain").apply { writeText("keep") }
        Files.createSymbolicLink(File(old.directory, "link").toPath(), outside.toPath())
        RootAssetSnapshot.discardOthers(root, keep.directory)
        assertFalse(old.directory.exists())
        assertTrue(keep.directory.isDirectory)
        assertTrue(unrelated.isDirectory)
        assertEquals("keep", data.readText())
    }

    @Test fun rulesetNamesCannotEscapeThePrivateSnapshot() {
        val snapshot = RootAssetSnapshot.create(temporary.newFolder("root"))
        assertTrue(runCatching { snapshot.ruleSet("../../outside", byteArrayOf(1)) }.isFailure)
        assertTrue(runCatching { snapshot.ruleSet("geosite-cn/../../outside", byteArrayOf(1)) }.isFailure)
        assertFalse(snapshot.ruleSetDirectory.exists())
    }
}
