package com.yuybox.app

import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.logging.BuildIdentity
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildIdentityAndroidTest {
    @Test fun packagedIdentityMatchesRuntimeAndExportIdentity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val properties = context.assets.open("yuybox-build.properties").use { stream ->
            Properties().apply { load(stream) }
        }
        assertEquals(BuildConfig.SOURCE_REVISION, properties.getProperty("revision"))
        assertEquals(BuildConfig.SOURCE_DIRTY.toString(), properties.getProperty("dirty"))
        assertTrue(BuildIdentity.current.contains("revision=" + properties.getProperty("revision")))
        assertTrue(BuildIdentity.current.contains("buildType=" + BuildConfig.BUILD_TYPE))
    }
}
