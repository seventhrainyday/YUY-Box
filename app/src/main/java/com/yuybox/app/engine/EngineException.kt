package com.yuybox.app.engine

/**
 * 引擎层可读错误（不支持的操作/启动失败），服务层按 Throwable 统一处理。
 * 目前由 Xray 引擎使用；其他引擎接入不支持的操作时也可复用。
 */
class EngineException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
