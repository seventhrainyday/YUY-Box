package com.yuybox.app.engine.singbox

import com.yuybox.core.model.KERNEL_VERSION
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxFactoryTest {
    @Test
    fun onlyExactPinnedVersionCanStart() {
        assertTrue(SingBoxFactory.acceptsVersion(KERNEL_VERSION))
        for (version in listOf("", "unknown", "${KERNEL_VERSION}0", "$KERNEL_VERSION-rc.1", "$KERNEL_VERSION-beta.1")) {
            assertFalse(version, SingBoxFactory.acceptsVersion(version))
        }
    }
}
