package com.yuybox.app.logging

import org.junit.Assert.assertEquals
import org.junit.Test

class BuildIdentityTest {
    @Test fun sourceIdentityDistinguishesCleanModifiedAndUnverifiedBuilds() {
        val revision = "a".repeat(40)
        assertEquals("revision=$revision buildType=release source=clean",
            BuildIdentity.describe(revision, false, "release"))
        assertEquals("revision=$revision buildType=debug source=modified",
            BuildIdentity.describe(revision, true, "debug"))
        for (invalid in listOf("unknown", "a".repeat(7), "a".repeat(39), "g".repeat(40), "bad\nidentity")) {
            assertEquals("revision=unknown buildType=unknown source=unverified",
                BuildIdentity.describe(invalid, false, "unexpected\nvalue"))
        }
    }
}
