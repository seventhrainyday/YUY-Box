package com.yuybox.app

import com.yuybox.core.model.KERNEL_VERSION
import com.yuybox.core.model.MIHOMO_VERSION
import com.yuybox.core.model.XRAY_VERSION
import org.junit.Assert.assertEquals
import org.junit.Test

/** 三内核版本契约：BuildConfig 必须与 core-model 常量一致（CI 另有脚本级断言）。 */
class KernelVersionContractTest {
    @Test
    fun buildConfigKernelVersionsMatchCoreModel() {
        assertEquals(KERNEL_VERSION, BuildConfig.LIBBOX_VERSION)
        assertEquals(MIHOMO_VERSION, BuildConfig.MIHOMO_VERSION)
        assertEquals(XRAY_VERSION, BuildConfig.XRAY_VERSION)
    }
}
