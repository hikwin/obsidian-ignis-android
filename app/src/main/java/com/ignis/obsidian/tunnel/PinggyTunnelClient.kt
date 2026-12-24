package com.ignis.obsidian.tunnel

import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/**
 * 基于 Pinggy (SSH 443 远程端口转发) 的公网穿透客户端。
 * 使用无 PTY 模式 (等价 ssh -T) 获取纯文本域名输出，避免全屏 TUI 阻塞；
 * 免注册、无拦截页、支持 443 端口直连，60 分钟免费会话到期自动重连刷新。
 */
class PinggyTunnelClient(
    private val context: Context,
    private val localPort: Int
) : TunnelClient {

    companion object {
        private const val TAG = "PinggyTunnelClient"
        private const val HOST = "a.pinggy.io"
        private const val USER = "observer"
        // 匹配 Pinggy 分配的 HTTPS 公网地址（例如 https://xxxx.a.free.pinggy.link）
        private val URL_PATTERN = Pattern.compile("""(https://[a-zA-Z0-9\-]+\.[a-zA-Z0-9\-.]*pinggy\.(?:link|online|io))""")
        // 去除终端 ANSI 转义色码，防止干扰正则提取
        private val ANSI_ESCAPE_PATTERN = Pattern.compile("""\u001B\[[;?0-9]*[a-zA-Z]""")
        private val IGNORED_HOSTS = setOf("dashboard.pinggy.io", "www.pinggy.io", "docs.pinggy.io", "pinggy.io")
    }

    override var onStatusListener: ((status: TunnelStatus, url: String, message: String) -> Unit)? = null

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)

    private var clientScope: CoroutineScope? = null
    private var activeSession: Session? = null
    private var activeChannel: ChannelShell? = null
    private var currentUrl: String = ""

    override fun start() {
        if (isRunning.getAndSet(true)) {
            Log.d(TAG, "Pinggy tunnel client is already running.")
            return
        }

        isStopping.set(false)
        clientScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        clientScope?.launch {
            runTunnelLoop()
        }
    }

    override fun stop() {
        if (!isRunning.getAndSet(false)) return
        isStopping.set(true)

        Log.d(TAG, "Stopping Pinggy tunnel client...")
        try {
            clientScope?.cancel()
        } catch (_: Exception) {}

        disconnectSsh()
        currentUrl = ""
        notifyStatus(TunnelStatus.STOPPED, "", "服务已断开")
    }

    private suspend fun runTunnelLoop() {
        while (isRunning.get() && !isStopping.get()) {
            try {
                notifyStatus(TunnelStatus.CONNECTING, "", "正在连接 Pinggy (443 端口)...")
                connectAndForward()
            } catch (e: CancellationException) {
                break
            } catch (e: Exception) {
                if (!isRunning.get() || isStopping.get()) break
                Log.e(TAG, "Pinggy SSH Tunnel error", e)
                val msg = e.localizedMessage ?: "连接异常"
                notifyStatus(TunnelStatus.ERROR, "", "Pinggy 穿透失败: $msg")
                delay(5000)
            }
        }
    }

    private suspend fun connectAndForward() = withContext(Dispatchers.IO) {
        val jsch = JSch()
        setupSshIdentity(jsch)

        // 优先使用 443 端口（绕过运营商对 22 端口的拦截），失败回退 22
        val ports = intArrayOf(443, 22)
        var connectedSession: Session? = null
        var lastEx: Exception? = null

        for (port in ports) {
            if (!isRunning.get() || isStopping.get()) return@withContext
            try {
                notifyStatus(TunnelStatus.CONNECTING, "", "正在连接 Pinggy ($port 端口)...")
                Log.d(TAG, "Connecting to $HOST:$port...")
                val session = jsch.getSession(USER, HOST, port).apply {
                    setPassword("")
                    userInfo = object : UserInfo {
                        override fun getPassphrase(): String? = null
                        override fun getPassword(): String = ""
                        override fun promptPassword(message: String?): Boolean = true
                        override fun promptPassphrase(message: String?): Boolean = false
                        override fun promptYesNo(message: String?): Boolean = true
                        override fun showMessage(message: String?) {}
                    }
                    val config = Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", "none,password,keyboard-interactive,publickey")
                    }
                    setConfig(config)
                    timeout = 12000
                    serverAliveInterval = 25000
                    serverAliveCountMax = 3
                }
                session.connect(12000)
                connectedSession = session
                Log.i(TAG, "Successfully connected Pinggy SSH session on port $port")
                break
            } catch (e: Exception) {
                Log.w(TAG, "Failed to connect Pinggy on port $port: ${e.message}")
                lastEx = e
            }
        }

        if (connectedSession == null) {
            throw lastEx ?: RuntimeException("无法连接至 Pinggy 服务器")
        }

        activeSession = connectedSession
        notifyStatus(TunnelStatus.CONNECTING, "", "Pinggy SSH 已连接，正在申请公网域名...")

        // Pinggy 要求远程端口转发使用 0:127.0.0.1:localPort
        try {
            connectedSession.setPortForwardingR(0, "127.0.0.1", localPort)
            Log.i(TAG, "Pinggy remote port forwarding established: 0 -> 127.0.0.1:$localPort")
        } catch (e: Exception) {
            connectedSession.disconnect()
            throw e
        }

        // 禁用 PTY（等价 ssh -T），让 Pinggy 直接输出纯文本 URL 而非阻塞式全屏 TUI
        val channel = (connectedSession.openChannel("shell") as ChannelShell).apply {
            setPty(false)
        }
        activeChannel = channel

        val stdOut = channel.inputStream
        val stdErr = channel.extInputStream
        channel.connect(10000)

        val domainDetected = AtomicBoolean(false)

        fun scanChunk(chunkText: String) {
            val clean = ANSI_ESCAPE_PATTERN.matcher(chunkText).replaceAll("")
            Log.d(TAG, "[PINGGY] $clean")
            if (!domainDetected.get()) {
                val matcher = URL_PATTERN.matcher(clean)
                while (matcher.find()) {
                    val candidate = matcher.group(1) ?: continue
                    val host = candidate.removePrefix("https://").substringBefore("/")
                    if (host !in IGNORED_HOSTS) {
                        if (domainDetected.compareAndSet(false, true)) {
                            currentUrl = candidate
                            Log.i(TAG, "Assigned Pinggy Tunnel URL: $currentUrl")
                            notifyStatus(TunnelStatus.CONNECTED, currentUrl, "Pinggy 隧道已就绪")
                        }
                        break
                    }
                }
            }
        }

        // 同时监听 stderr，防止部分节点将 URL 输出到扩展错误流
        val errJob = launch(Dispatchers.IO) {
            readStreamChunks(stdErr, connectedSession, ::scanChunk)
        }

        try {
            readStreamChunks(stdOut, connectedSession, ::scanChunk)
        } finally {
            errJob.cancel()
        }

        disconnectSsh()
        if (isRunning.get() && !isStopping.get()) {
            throw RuntimeException("Pinggy 连接已断开，正在自动重连...")
        }
    }

    private fun readStreamChunks(
        stream: InputStream,
        session: Session,
        onText: (String) -> Unit
    ) {
        val buf = ByteArray(1024)
        val rolling = StringBuilder()
        try {
            while (isRunning.get() && !isStopping.get() && session.isConnected) {
                val n = stream.read(buf)
                if (n == -1) break
                if (n > 0) {
                    val chunk = String(buf, 0, n, Charsets.UTF_8)
                    rolling.append(chunk)
                    onText(rolling.toString())
                    if (rolling.length > 4096) {
                        rolling.delete(0, rolling.length - 1024)
                    }
                }
            }
        } catch (e: Exception) {
            if (isRunning.get() && !isStopping.get()) {
                Log.w(TAG, "Stream read ended: ${e.message}")
            }
        }
    }

    private fun setupSshIdentity(jsch: JSch) {
        try {
            val privFile = File(context.filesDir, "pinggy_id_rsa")
            val pubFile = File(context.filesDir, "pinggy_id_rsa.pub")

            if (!privFile.exists() || !pubFile.exists()) {
                val kpair = KeyPair.genKeyPair(jsch, KeyPair.RSA, 2048)
                kpair.writePrivateKey(privFile.absolutePath)
                kpair.writePublicKey(pubFile.absolutePath, "observer-android")
                kpair.dispose()
            }
            jsch.addIdentity(privFile.absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load/generate persistent SSH key, fallback to ephemeral key", e)
            try {
                val kpair = KeyPair.genKeyPair(jsch, KeyPair.RSA, 2048)
                val privOut = ByteArrayOutputStream()
                val pubOut = ByteArrayOutputStream()
                kpair.writePrivateKey(privOut)
                kpair.writePublicKey(pubOut, "observer-ephemeral")
                jsch.addIdentity("ephemeral", privOut.toByteArray(), pubOut.toByteArray(), null)
                kpair.dispose()
            } catch (err: Exception) {
                Log.e(TAG, "Ephemeral key generation failed", err)
            }
        }
    }

    private fun disconnectSsh() {
        try {
            activeChannel?.disconnect()
        } catch (_: Exception) {}
        activeChannel = null

        try {
            activeSession?.disconnect()
        } catch (_: Exception) {}
        activeSession = null
    }

    private fun notifyStatus(status: TunnelStatus, url: String, message: String) {
        onStatusListener?.invoke(status, url, message)
    }
}
