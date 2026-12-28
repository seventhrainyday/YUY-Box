package com.yuybox.app.service

/**
 * 当前活动 VPN 服务的 protect 入口（同进程共享）。
 *
 * 非引擎自建 socket（如 TcpTester 的裸 TCP 测速）在已连接 VPN 时必须先对其 fd 调用
 * [YuyVpnService.protectSocket]，让流量绕过 TUN；否则 socket 会进入 TUN 被本地栈
 * 建立/代答，测速得到远低于真实链路的延迟（例如大阪节点 6ms）。
 */
object VpnSocketProtector {
    @Volatile
    private var service: YuyVpnService? = null

    fun attach(service: YuyVpnService) {
        this.service = service
    }

    fun detach(service: YuyVpnService) {
        if (this.service === service) this.service = null
    }

    /** 对 fd 调用当前活动 VPN 服务的 protect；无活动服务或 protect 失败返回 false。 */
    fun protect(fd: Int): Boolean {
        val active = service ?: return false
        return runCatching { active.protectSocket(fd) }.getOrDefault(false)
    }
}
