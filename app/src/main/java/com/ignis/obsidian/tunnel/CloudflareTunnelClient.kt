package com.ignis.obsidian.tunnel

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/**
 * 基于 Cloudflare Quick Tunnel (cloudflared) 的公网穿透客户端。
 * - 内置 libcloudflared.so 已打补丁读取当前工作目录下的 ./my-resolv.conf，避免 Android 缺少 /etc/resolv.conf 导致回退 [::1]:53 失败。
 * - 强制使用 --protocol http2 (TCP 443) 与 IPv4，大幅提升中国大陆网络下的连通率。
 */
class CloudflareTunnelClient(
    private val context: Context,
    private val localPort: Int
) : TunnelClient {

    companion object {
        private const val TAG = "CloudflareTunnelClient"
        private const val RESOLV_CONF_NAME = "my-resolv.conf"
        private val URL_PATTERN = Pattern.compile("""(https://[a-zA-Z0-9\-]+\.trycloudflare\.com)""")
    }

    override var onStatusListener: ((status: TunnelStatus, url: String, message: String) -> Unit)? = null

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)

    private var clientScope: CoroutineScope? = null
    @Volatile
    private var activeProcess: Process? = null
    private var currentUrl: String = ""

    override fun start() {
        if (isRunning.getAndSet(true)) {
            Log.d(TAG, "Cloudflare tunnel client is already running.")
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

        Log.d(TAG, "Stopping Cloudflare tunnel client...")
        try {
            clientScope?.cancel()
        } catch (_: Exception) {}

        destroyProcess()
        currentUrl = ""
        notifyStatus(TunnelStatus.STOPPED, "", "服务已断开")
    }

    /**
     * 在 workDir (context.cacheDir) 生成 ./my-resolv.conf，供 libcloudflared.so 解析 DNS。
     * 优先写入当前系统活动网络的 IPv4 DNS，并追加国内/海外公共 DNS 兜底。
     */
    private fun writeResolvConf(workDir: File) {
        val dnsList = LinkedHashSet<String>()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val activeNetwork = cm.activeNetwork
                val linkProps = cm.getLinkProperties(activeNetwork)
                linkProps?.dnsServers?.forEach { addr ->
                    val host = addr.hostAddress
                    if (!host.isNullOrBlank() && addr is Inet4Address && !addr.isLoopbackAddress) {
                        dnsList.add(host)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read system DNS servers: ${e.message}")
        }

        // 兜底公共 DNS（阿里 DNS、腾讯 DNSPod、Cloudflare、Google）
        dnsList.add("223.5.5.5")
        dnsList.add("119.29.29.29")
        dnsList.add("1.1.1.1")
        dnsList.add("8.8.8.8")

        val content = dnsList.joinToString("\n") { "nameserver $it" } + "\n"
        val resolvFile = File(workDir, RESOLV_CONF_NAME)
        resolvFile.writeText(content, Charsets.UTF_8)
        Log.d(TAG, "Wrote ${resolvFile.absolutePath}:\n$content")
    }

    private suspend fun runTunnelLoop() {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")
        if (!binary.exists()) {
            notifyStatus(
                TunnelStatus.ERROR,
                "",
                "未找到内置 cloudflared（可能为非 arm64 设备），请切换为 Pinggy"
            )
            isRunning.set(false)
            return
        }

        while (isRunning.get() && !isStopping.get()) {
            try {
                writeResolvConf(context.cacheDir)
                notifyStatus(TunnelStatus.CONNECTING, "", "正在连接 Cloudflare (HTTP/2 443)...")
                runCloudflaredProcess(binary)
            } catch (e: CancellationException) {
                break
            } catch (e: Exception) {
                if (!isRunning.get() || isStopping.get()) break
                Log.e(TAG, "Cloudflare tunnel error", e)
                val msg = e.localizedMessage ?: "连接异常"
                notifyStatus(TunnelStatus.ERROR, "", "Cloudflare 穿透失败: $msg")
                delay(5000)
            }
        }
    }

    private suspend fun runCloudflaredProcess(binary: File) = withContext(Dispatchers.IO) {
        val cmd = listOf(
            binary.absolutePath,
            "tunnel",
            "--no-autoupdate",
            "--protocol", "http2",
            "--edge-ip-version", "4",
            "--url", "http://127.0.0.1:$localPort"
        )

        val pb = ProcessBuilder(cmd).apply {
            redirectErrorStream(true)
            directory(context.cacheDir)
            environment()["HOME"] = context.cacheDir.absolutePath
            environment()["TMPDIR"] = context.cacheDir.absolutePath
        }

        val process = pb.start()
        activeProcess = process

        var domainDetected = false
        var lastErrorLine = ""

        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (isRunning.get() && !isStopping.get()) {
                val line = reader.readLine() ?: break
                Log.d(TAG, "[CF] $line")

                if (line.contains("ERR", ignoreCase = true) || line.contains("failed", ignoreCase = true)) {
                    lastErrorLine = line
                }

                if (!domainDetected) {
                    val matcher = URL_PATTERN.matcher(line)
                    if (matcher.find()) {
                        currentUrl = matcher.group(1) ?: ""
                        domainDetected = true
                        Log.i(TAG, "Assigned Cloudflare Tunnel URL: $currentUrl")
                        notifyStatus(TunnelStatus.CONNECTED, currentUrl, "Cloudflare 隧道已就绪")
                    }
                }
            }
        }

        val exitCode = try {
            process.waitFor()
        } catch (_: InterruptedException) {
            -1
        }
        destroyProcess()

        if (isRunning.get() && !isStopping.get()) {
            val detail = if (lastErrorLine.isNotBlank()) {
                lastErrorLine.take(120)
            } else {
                "进程退出 (code=$exitCode)，正在重连..."
            }
            throw RuntimeException(detail)
        }
    }

    private fun destroyProcess() {
        val proc = activeProcess
        activeProcess = null
        if (proc != null) {
            try {
                proc.destroy()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && proc.isAlive) {
                    proc.destroyForcibly()
                }
            } catch (_: Exception) {}
        }
    }

    private fun notifyStatus(status: TunnelStatus, url: String, message: String) {
        onStatusListener?.invoke(status, url, message)
    }
}
