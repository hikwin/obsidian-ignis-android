package com.ignis.obsidian.server

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.ignis.obsidian.MainActivity
import com.ignis.obsidian.R
import com.ignis.obsidian.tunnel.CloudflareTunnelClient
import com.ignis.obsidian.tunnel.PinggyTunnelClient
import com.ignis.obsidian.tunnel.TunnelClient
import com.ignis.obsidian.tunnel.TunnelProvider
import com.ignis.obsidian.tunnel.TunnelStatus
import com.ignis.obsidian.util.NetworkUtils

class IgnisServerService : Service() {

    companion object {
        const val ACTION_START = "com.ignis.obsidian.ACTION_START"
        const val ACTION_STOP = "com.ignis.obsidian.ACTION_STOP"
        const val ACTION_TOGGLE_TUNNEL = "com.ignis.obsidian.ACTION_TOGGLE_TUNNEL"
        const val ACTION_SET_TUNNEL_PROVIDER = "com.ignis.obsidian.ACTION_SET_TUNNEL_PROVIDER"
        const val CHANNEL_ID = "ignis_server_channel"
        const val NOTIFICATION_ID = 1001

        var isRunning: Boolean = false
            private set
        var currentPort: Int = 8080
            private set
        var currentUrl: String = ""
            private set
        var currentAccessCode: String = ""
            private set

        // 远程穿透状态 (Cloudflare / Pinggy)
        var isTunnelEnabled: Boolean = false
            private set
        var currentTunnelProvider: TunnelProvider = TunnelProvider.CLOUDFLARE
            private set
        var tunnelStatus: TunnelStatus = TunnelStatus.STOPPED
            private set
        var currentTunnelUrl: String = ""
            private set
        var currentTunnelMessage: String = ""
            private set

        var onStateChangeListener: ((Boolean, String) -> Unit)? = null
        var onTunnelStateChangeListener: ((TunnelStatus, String, String) -> Unit)? = null

        fun startService(
            context: Context,
            port: Int = 8080,
            accessCode: String = "",
            enableTunnel: Boolean = false,
            tunnelProvider: TunnelProvider = TunnelProvider.CLOUDFLARE
        ) {
            val intent = Intent(context, IgnisServerService::class.java).apply {
                action = ACTION_START
                putExtra("port", port)
                putExtra("access_code", accessCode)
                putExtra("enable_tunnel", enableTunnel)
                putExtra("tunnel_provider", tunnelProvider.id)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, IgnisServerService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setTunnelEnabled(
            context: Context,
            enabled: Boolean,
            tunnelProvider: TunnelProvider? = null
        ) {
            val intent = Intent(context, IgnisServerService::class.java).apply {
                action = ACTION_TOGGLE_TUNNEL
                putExtra("enable_tunnel", enabled)
                if (tunnelProvider != null) {
                    putExtra("tunnel_provider", tunnelProvider.id)
                }
            }
            context.startService(intent)
        }

        fun setTunnelProvider(context: Context, provider: TunnelProvider) {
            val intent = Intent(context, IgnisServerService::class.java).apply {
                action = ACTION_SET_TUNNEL_PROVIDER
                putExtra("tunnel_provider", provider.id)
            }
            context.startService(intent)
        }
    }

    private var server: IgnisHttpServer? = null
    private var tunnelClient: TunnelClient? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val prefs = getSharedPreferences("ignis_settings", Context.MODE_PRIVATE)

        if (action == ACTION_STOP) {
            stopServer()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_TOGGLE_TUNNEL) {
            val enable = intent?.getBooleanExtra("enable_tunnel", false) ?: false
            val providerId = intent?.getStringExtra("tunnel_provider")
                ?: prefs.getString("tunnel_provider", TunnelProvider.CLOUDFLARE.id)
            currentTunnelProvider = TunnelProvider.fromId(providerId)
            isTunnelEnabled = enable
            if (isRunning) {
                if (enable) {
                    startTunnel(currentPort, currentTunnelProvider)
                } else {
                    stopTunnel()
                }
            }
            return START_STICKY
        }

        if (action == ACTION_SET_TUNNEL_PROVIDER) {
            val providerId = intent?.getStringExtra("tunnel_provider")
                ?: prefs.getString("tunnel_provider", TunnelProvider.CLOUDFLARE.id)
            val newProvider = TunnelProvider.fromId(providerId)
            val changed = newProvider != currentTunnelProvider
            currentTunnelProvider = newProvider
            if (isRunning && isTunnelEnabled && (changed || tunnelClient == null)) {
                startTunnel(currentPort, currentTunnelProvider)
            }
            return START_STICKY
        }

        val port = intent?.getIntExtra("port", 8080) ?: 8080
        val accessCode = intent?.getStringExtra("access_code")
            ?: prefs.getString("server_access_code", "") ?: ""
        val enableTunnel = intent?.getBooleanExtra("enable_tunnel", false)
            ?: prefs.getBoolean("tunnel_enabled", false)
        val providerId = intent?.getStringExtra("tunnel_provider")
            ?: prefs.getString("tunnel_provider", TunnelProvider.CLOUDFLARE.id)
        val provider = TunnelProvider.fromId(providerId)

        startServer(port, accessCode, enableTunnel, provider)

        return START_STICKY
    }

    private fun startServer(
        port: Int,
        accessCode: String = "",
        enableTunnel: Boolean = false,
        provider: TunnelProvider = TunnelProvider.CLOUDFLARE
    ) {
        if (isRunning) return

        try {
            currentPort = port
            currentAccessCode = accessCode
            isTunnelEnabled = enableTunnel
            currentTunnelProvider = provider

            server = IgnisHttpServer(this, port, accessCode).apply {
                start()
            }
            isRunning = true

            val ip = NetworkUtils.getLocalIpAddress()
            currentUrl = "http://$ip:$port"

            startForeground(NOTIFICATION_ID, buildNotification(currentUrl, currentTunnelUrl))
            onStateChangeListener?.invoke(true, currentUrl)

            if (enableTunnel) {
                startTunnel(port, provider)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            isRunning = false
            currentUrl = ""
            currentAccessCode = ""
            onStateChangeListener?.invoke(false, "")
            stopSelf()
        }
    }

    private fun startTunnel(port: Int, provider: TunnelProvider) {
        stopTunnel()
        val client: TunnelClient = when (provider) {
            TunnelProvider.CLOUDFLARE -> CloudflareTunnelClient(this, port)
            TunnelProvider.PINGGY -> PinggyTunnelClient(this, port)
        }
        tunnelClient = client.apply {
            onStatusListener = { status, url, message ->
                tunnelStatus = status
                currentTunnelUrl = url
                currentTunnelMessage = message
                updateNotification()
                onTunnelStateChangeListener?.invoke(status, url, message)
            }
            start()
        }
    }

    private fun stopTunnel() {
        tunnelClient?.stop()
        tunnelClient = null
        tunnelStatus = TunnelStatus.STOPPED
        currentTunnelUrl = ""
        currentTunnelMessage = ""
        updateNotification()
        onTunnelStateChangeListener?.invoke(TunnelStatus.STOPPED, "", "")
    }

    private fun updateNotification() {
        if (!isRunning) return
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(currentUrl, currentTunnelUrl))
    }

    private fun stopServer() {
        stopTunnel()
        server?.stop()
        server = null
        isRunning = false
        currentUrl = ""
        currentAccessCode = ""
        onStateChangeListener?.invoke(false, "")
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "OBServer Web 服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 OBServer 本地 Web 服务在后台正常运行"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(url: String, tunnelUrl: String = ""): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, IgnisServerService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStop = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (tunnelUrl.isNotBlank()) {
            "局域网: $url | 公网: $tunnelUrl"
        } else {
            "访问地址: $url"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OBServer Web 服务运行中")
            .setContentText(contentText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_media_pause, "停止服务", pendingStop)
            .setOngoing(true)
            .build()
    }
}
