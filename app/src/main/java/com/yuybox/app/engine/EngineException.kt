package com.yuybox.app.engine

/**
 * 引擎层可读错误（不支持的操作/启动失败），服务层按 Throwable 统一处理。
 * 目前由 Xray 引擎使用；其他引擎接入不支持的操作时也可复用。
 */
open class EngineException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * reload 失败时，如果引擎/守卫已经把旧配置保持在运行状态（未降级、未直连），
 * service 层不得再对 oldSession 做第二轮 reload（避免重复黑洞/闪断）。
 */
class EngineReloadException(
    message: String,
    cause: Throwable? = null,
    val oldConfigRestored: Boolean = false,
) : EngineException(message, cause)
