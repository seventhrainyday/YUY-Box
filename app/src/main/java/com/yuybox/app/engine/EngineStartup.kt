package com.yuybox.app.engine

import android.content.Context
import com.yuybox.core.model.KernelEngine

/**
 * 服务冷启动/系统重建时的引擎启动握手：必须先 ensureInitialized，再检查 initError，最后 create。
 * 以前某些入口直接 create 会在懒加载后报「内核尚未初始化」；纯逻辑可单测。
 */
object EngineStartup {
    fun ensureForStart(engine: KernelEngine, context: Context) {
        EngineRegistry.ensureInitialized(engine, context)
        EngineRegistry.initError(engine)?.let { throw IllegalStateException(it) }
    }

    fun createForStart(engine: KernelEngine, context: Context): Engine {
        ensureForStart(engine, context)
        return EngineRegistry.create(engine)
    }
}
