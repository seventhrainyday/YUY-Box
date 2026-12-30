package com.yuybox.core.model

/** sing-box 内核版本（写入关于页、启动日志与生成配置的注释性元数据）。 */
const val KERNEL_VERSION: String = "1.14.12"

/** Mihomo 内核版本（与 scripts/build-mihomo.sh 的 MIHOMO_TAG、BuildConfig.MIHOMO_VERSION 对齐，CI 断言）。 */
const val MIHOMO_VERSION: String = "1.19.36"

/** Xray 内核版本（与 scripts/build-xray.sh 的 XRAY_TAG、BuildConfig.XRAY_VERSION 对齐，CI 断言）。 */
const val XRAY_VERSION: String = "26.12.22"

/**
 * 支持的协议类型标识（与 sing-box outbound / endpoint 的 type 字段保持一致）。
 * 节点配置本身不包含 direct/block/dns，它们只作为路由出站引用出现。
 */
object Protocols {
    const val SHADOWSOCKS = "shadowsocks"
    const val VMESS = "vmess"
    const val VLESS = "vless"
    const val TROJAN = "trojan"
    const val HYSTERIA = "hysteria"
    const val HYSTERIA2 = "hysteria2"
    const val TUIC = "tuic"
    const val WIREGUARD = "wireguard"
    const val ANYTLS = "anytls"
    const val NAIVE = "naive"
    const val SSH = "ssh"
    const val SOCKS = "socks"
    const val HTTP = "http"
    const val DIRECT = "direct"
    const val BLOCK = "block"
    const val DNS = "dns"

    /** 预留扩展端点类型，等待从用户私有 NekoBox 分支移植实现。 */
    const val TSUBASA = "tsubasa"

    val profileTypes: List<String> = listOf(
        SHADOWSOCKS, VMESS, VLESS, TROJAN, HYSTERIA, HYSTERIA2, TUIC,
        WIREGUARD, ANYTLS, NAIVE, SSH, SOCKS, HTTP,
    )

    fun isEndpoint(type: String): Boolean = type == WIREGUARD || type == TSUBASA

    fun isConnectable(type: String): Boolean = type in profileTypes || type == TSUBASA

    fun displayName(type: String): String = when (type.lowercase()) {
        SHADOWSOCKS -> "Shadowsocks"
        VMESS -> "VMess"
        VLESS -> "VLESS"
        TROJAN -> "Trojan"
        HYSTERIA -> "Hysteria"
        HYSTERIA2 -> "Hysteria2"
        TUIC -> "TUIC"
        WIREGUARD -> "WireGuard"
        ANYTLS -> "AnyTLS"
        NAIVE -> "Naive"
        SSH -> "SSH"
        SOCKS -> "SOCKS"
        HTTP -> "HTTP"
        TSUBASA -> "Tsubasa (预留)"
        else -> type
    }

    /** 该协议是否有 TLS 层字段（用于编辑器显示高级 TLS 选项）。 */
    fun supportsTls(type: String): Boolean = when (type) {
        VMESS, VLESS, TROJAN, HYSTERIA2, TUIC, ANYTLS, NAIVE, HTTP, HYSTERIA -> true
        else -> false
    }
}

/** 协议扩展字段键。用字符串 Map 存储，便于所有协议共用一套编辑器/导入导出/备份格式。 */
object FieldKeys {
    const val PASSWORD = "password"
    const val USERNAME = "username"
    const val UUID = "uuid"
    const val ALTER_ID = "alterId"
    const val METHOD = "method"
    const val FLOW = "flow"
    const val SECURITY = "security"
    const val ENCRYPTION = "encryption"
    const val NETWORK = "network" // tcp / ws / grpc / http / httpupgrade / xhttp / quic
    const val HEADER_TYPE = "headerType"
    const val HOST = "host"
    const val PATH = "path"
    const val SERVICE_NAME = "serviceName"
    const val MODE = "mode"
    const val TLS = "tls"
    const val SNI = "sni"
    const val ALPN = "alpn"
    const val FINGERPRINT = "fingerprint"
    const val CERT_PIN_SHA256 = "certPinSha256"
    const val INSECURE = "insecure"
    const val ALLOW_INSECURE = "allowInsecure"
    const val REALITY = "reality"
    const val PUBLIC_KEY = "publicKey"
    const val SHORT_ID = "shortId"
    const val SPIDER_X = "spiderX"
    const val ECH_CONFIG = "echConfig"
    const val ECH_QUERY_SERVER_NAME = "echQueryServerName"
    const val PLUGIN = "plugin"
    const val PLUGIN_OPTS = "pluginOpts"
    const val OBFS = "obfs"
    const val OBFS_PASSWORD = "obfsPassword"
    const val UP_MBPS = "upMbps"
    const val DOWN_MBPS = "downMbps"
    const val CONGESTION_CONTROL = "congestionControl"
    const val UDP_RELAY_MODE = "udpRelayMode"
    const val ZERO_RTT = "zeroRtt"
    const val HEARTBEAT = "heartbeat"
    const val AUTH = "auth"
    const val SERVER_PORTS = "serverPorts"
    const val HOP_INTERVAL = "hopInterval"
    const val BBR_PROFILE = "bbrProfile"
    const val PRIVATE_KEY = "privateKey"
    const val PEER_PUBLIC_KEY = "peerPublicKey"
    const val PRE_SHARED_KEY = "preSharedKey"
    const val LOCAL_ADDRESS = "localAddress"
    const val MTU = "mtu"
    const val RESERVED = "reserved"
    const val PERSISTENT_KEEPALIVE = "persistentKeepalive"
    const val SSH_PRIVATE_KEY = "sshPrivateKey"
    const val SSH_PRIVATE_KEY_PASSPHRASE = "sshPrivateKeyPassphrase"
    const val HOST_KEY = "hostKey"
    const val CLIENT_VERSION = "clientVersion"
    const val MUX = "mux" // "" / smux / yamux / h2mux
    const val MUX_MAX_STREAMS = "muxMaxStreams"
    const val MUX_MIN_STREAMS = "muxMinStreams"
    const val MUX_PADDING = "muxPadding"
    const val PACKET_ENCODING = "packetEncoding"
    const val IDLE_SESSION_TIMEOUT = "idleSessionTimeout"
    const val IDLE_SESSION_CHECK_INTERVAL = "idleSessionCheckInterval"
    const val MIN_IDLE_SESSION = "minIdleSession"
    const val QUIC = "quic"
    const val EXTRA_HEADERS = "extraHeaders"
    const val QUIC_CONGESTION_CONTROL = "quicCongestionControl"
    const val UDP_OVER_TCP = "udpOverTcp"
    const val UDP_OVER_TCP_VERSION = "udpOverTcpVersion"
    const val SOCKS_VERSION = "socksVersion"
    const val TSUBASA_ENDPOINT = "tsubasaEndpoint"
}

object OutboundRefs {
    const val DIRECT = "direct"
    const val BLOCK = "block"
    const val DNS = "dns"
    const val PROXY = "proxy"
    private const val PROFILE_PREFIX = "profile:"
    private const val GROUP_PREFIX = "group:"

    fun profile(id: String): String = PROFILE_PREFIX + id
    fun group(id: String): String = GROUP_PREFIX + id
    fun isProfile(ref: String): Boolean = ref.startsWith(PROFILE_PREFIX)
    fun isGroup(ref: String): Boolean = ref.startsWith(GROUP_PREFIX)
    fun profileId(ref: String): String = ref.removePrefix(PROFILE_PREFIX)
    fun groupId(ref: String): String = ref.removePrefix(GROUP_PREFIX)
    fun isBuiltIn(ref: String): Boolean = ref == DIRECT || ref == BLOCK || ref == DNS || ref == PROXY
    fun validFixedRefs(): Set<String> = setOf(DIRECT, BLOCK, DNS, PROXY)
}
