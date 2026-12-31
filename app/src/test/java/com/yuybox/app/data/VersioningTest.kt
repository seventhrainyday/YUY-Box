package com.yuybox.app.data

import com.yuybox.core.model.Versioning
import org.junit.Assert.assertEquals
import org.junit.Test

/** Historical APK codes remain readable; current CI package versions are checked against actual manifests. */
class VersioningTest {
    @Test
    fun derivesVersionCodeFromVersionName() {
        assertEquals(10000, Versioning.versionCodeFor("1.0.0"))
        assertEquals(10001, Versioning.versionCodeFor("v1.0.1"))
        assertEquals(10002, Versioning.versionCodeFor("1.0.2"))
        assertEquals(10100, Versioning.versionCodeFor("1.1.0"))
        assertEquals(20103, Versioning.versionCodeFor("2.1.3"))
        assertEquals(10002, Versioning.versionCodeFor("1.0.2-debug"))
        assertEquals(1, Versioning.versionCodeFor(""))
        assertEquals(10000, Versioning.versionCodeFor("1"))
    }
}
