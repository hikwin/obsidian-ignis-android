package com.ignis.obsidian.tunnel

enum class TunnelStatus {
    STOPPED,
    CONNECTING,
    CONNECTED,
    ERROR
}

enum class TunnelProvider(val id: String, val displayName: String) {
    CLOUDFLARE("cloudflare", "Cloudflare Quick Tunnel (推荐)"),
    PINGGY("pinggy", "Pinggy (443 端口 SSH)");

    companion object {
        fun fromId(id: String?): TunnelProvider {
            return entries.firstOrNull { it.id == id } ?: CLOUDFLARE
        }
    }
}

interface TunnelClient {
    var onStatusListener: ((status: TunnelStatus, url: String, message: String) -> Unit)?
    fun start()
    fun stop()
}
