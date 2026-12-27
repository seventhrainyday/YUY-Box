package com.yuybox.app.engine

import android.content.ContextWrapper

/** JVM 单测用的最小 Context（allowlist 工厂不访问 Context 内容）。 */
internal class TestContext : ContextWrapper(null) {
    override fun getApplicationContext(): android.content.Context? = null
}
