package com.ignis.obsidian.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class ObsidianDownloader(private val context: Context) {

    interface DownloadCallback {
        fun onProgress(percentage: Float, downloadedBytes: Long, totalBytes: Long, speed: String)
        fun onExtractProgress(extracted: Int, total: Int, currentFile: String)
        fun onLog(message: String)
        fun onSuccess(version: String)
        fun onError(error: String)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val prefs = context.getSharedPreferences("obsidian_config", Context.MODE_PRIVATE)

    companion object {
        const val DEFAULT_VERSION = "v1.15.1"
        val PRESET_VERSIONS = listOf("v1.15.1", "v1.14.4", "v1.12.7", "v1.12.4", "v1.11.7", "v1.10.6")

        // 镜像加速源前缀（已移除失效的 ghfast；官方源失败时会自动依次切换其他镜像）
        val MIRROR_PRESETS = listOf(
            "官方直接连接 (失败自动切镜像)" to "",
            "gh-proxy 镜像源" to "https://gh-proxy.com/",
            "ghproxy 镜像源" to "https://ghproxy.net/",
            "hk.gh-proxy 镜像源" to "https://hk.gh-proxy.com/"
        )

        /**
         * 根据用户首选源生成有序候选下载源列表：首选源排第一，其余作为自动回退源。
         */
        fun buildCandidateSources(preferredMirrorPrefix: String): List<Pair<String, String>> {
            val normalizedPreferred = normalizeMirrorPrefix(preferredMirrorPrefix)
            val result = mutableListOf<Pair<String, String>>()
            val preferredEntry = MIRROR_PRESETS.firstOrNull { normalizeMirrorPrefix(it.second) == normalizedPreferred }
            if (preferredEntry != null) {
                result.add(preferredEntry)
            } else {
                val label = if (normalizedPreferred.isBlank()) "官方直接连接" else "自定义镜像"
                result.add(label to normalizedPreferred)
            }
            for (entry in MIRROR_PRESETS) {
                val norm = normalizeMirrorPrefix(entry.second)
                if (result.none { normalizeMirrorPrefix(it.second) == norm }) {
                    result.add(entry.first to norm)
                }
            }
            return result
        }

        fun normalizeMirrorPrefix(prefix: String): String {
            val trimmed = prefix.trim()
            if (trimmed.isBlank()) return ""
            return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        }
    }

    /**
     * 获取可供下载的 Obsidian 版本列表（优先置顶 Ignis 最新支持的适配版本）
     */
    fun getAvailableVersions(): List<String> {
        val ignisMgr = IgnisComponentManager(context)
        val supportedVer = ignisMgr.getSupportedObsidianVersion()
        val list = mutableListOf<String>()
        if (supportedVer.isNotBlank()) {
            list.add(supportedVer)
        }
        for (v in PRESET_VERSIONS) {
            if (!list.contains(v)) {
                list.add(v)
            }
        }
        return list
    }

    fun getObsidianDir(): File {
        val dir = File(context.filesDir, "obsidian_assets")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getTempDir(): File {
        val dir = File(context.cacheDir, "obsidian_temp")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun isInstalled(): Boolean {
        val dir = getObsidianDir()
        val appJs = File(dir, "app.js")
        val appCss = File(dir, "app.css")
        return appJs.exists() && appJs.length() > 0 && appCss.exists() && appCss.length() > 0
    }

    fun getInstalledVersion(): String {
        return prefs.getString("installed_version", null) ?: if (isInstalled()) "v1.14.4" else "未安装"
    }

    private fun setInstalledVersion(ver: String) {
        prefs.edit().putString("installed_version", ver).apply()
    }

    suspend fun downloadAndInstall(
        version: String = DEFAULT_VERSION,
        mirrorPrefix: String = "",
        callback: DownloadCallback
    ) = withContext(Dispatchers.IO) {
        val cleanVer = version.trim().substringBefore(" ").removePrefix("v").removePrefix("V").trim()
        val formattedVer = "v$cleanVer"
        val filename = "obsidian-$cleanVer.asar.gz"
        val rawUrl = "https://github.com/obsidianmd/obsidian-releases/releases/download/$formattedVer/$filename"

        val targetDir = getObsidianDir()
        val tempDir = getTempDir()
        val destGzFile = File(tempDir, filename)
        val candidates = buildCandidateSources(mirrorPrefix)
        var downloadedSuccess = false
        var lastError = "所有下载源均失败"

        try {
            for ((sourceName, prefix) in candidates) {
                val downloadUrl = if (prefix.isNotBlank()) "$prefix$rawUrl" else rawUrl
                callback.onLog("尝试使用 [$sourceName] 下载: $downloadUrl")

                try {
                    val request = Request.Builder()
                        .url(downloadUrl)
                        .header("User-Agent", "Mozilla/5.0 (Android; Mobile) ObsidianIgnis/1.0")
                        .build()

                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            lastError = "$sourceName 返回 HTTP ${response.code}"
                            callback.onLog("⚠️ $lastError，自动切换下一个下载源...")
                            return@use
                        }

                        val body = response.body
                        if (body == null) {
                            lastError = "$sourceName 响应正文为空"
                            callback.onLog("⚠️ $lastError，自动切换下一个下载源...")
                            return@use
                        }

                        val totalBytes = body.contentLength()
                        var downloadedBytes = 0L
                        val startTime = System.currentTimeMillis()
                        var lastUpdate = 0L

                        callback.onLog("正在从 [$sourceName] 下载核心文件（总大小: ${if (totalBytes > 0) "${totalBytes / 1024 / 1024} MB" else "未知"}）...")

                        body.byteStream().use { input ->
                            BufferedOutputStream(FileOutputStream(destGzFile)).use { output ->
                                val buffer = ByteArray(32 * 1024)
                                var read: Int
                                while (input.read(buffer).also { read = it } != -1) {
                                    output.write(buffer, 0, read)
                                    downloadedBytes += read

                                    val now = System.currentTimeMillis()
                                    if (now - lastUpdate >= 300) {
                                        lastUpdate = now
                                        val elapsed = maxOf(0.001, (now - startTime) / 1000.0)
                                        val speedBytes = downloadedBytes / elapsed
                                        val speedStr = if (speedBytes >= 1024 * 1024) {
                                            String.format("%.2f MB/s", speedBytes / (1024 * 1024))
                                        } else {
                                            String.format("%.1f KB/s", speedBytes / 1024)
                                        }
                                        val percentage = if (totalBytes > 0) (downloadedBytes.toFloat() / totalBytes * 100f) else 0f
                                        callback.onProgress(percentage, downloadedBytes, totalBytes, speedStr)
                                    }
                                }
                            }
                        }

                        // 校验 Gzip 魔数 (1F 8B)，防止失效镜像返回 HTML 错误页
                        if (isValidGzipFile(destGzFile) && (totalBytes <= 0 || downloadedBytes >= totalBytes)) {
                            callback.onProgress(100f, downloadedBytes, downloadedBytes, "下载完成")
                            callback.onLog("✅ [$sourceName] 下载完成，开始解压与部署...")
                            downloadedSuccess = true
                        } else {
                            destGzFile.delete()
                            lastError = "$sourceName 下载的文件校验失败（非有效 .gz 包）"
                            callback.onLog("⚠️ $lastError，自动切换下一个下载源...")
                        }
                    }
                } catch (e: Exception) {
                    destGzFile.delete()
                    lastError = "$sourceName 连接失败: ${e.message}"
                    callback.onLog("⚠️ $lastError，自动切换下一个下载源...")
                }

                if (downloadedSuccess) break
            }

            if (!downloadedSuccess) {
                callback.onError(lastError)
                return@withContext
            }

            // 解压与提取
            val extractSuccess = AsarExtractor.extractGzAsar(
                destGzFile,
                targetDir,
                tempDir,
                object : AsarExtractor.ExtractListener {
                    override fun onProgress(extractedFiles: Int, totalFiles: Int, currentFile: String) {
                        callback.onExtractProgress(extractedFiles, totalFiles, currentFile)
                    }

                    override fun onLog(message: String) {
                        callback.onLog(message)
                    }
                }
            )

            if (extractSuccess && isInstalled()) {
                val appJs = File(targetDir, "app.js")
                val appCss = File(targetDir, "app.css")
                val indexHtml = File(targetDir, "index.html")
                callback.onLog("核心校验成功: app.js (${appJs.length() / 1024} KB), app.css (${appCss.length() / 1024} KB), index.html 存在: ${indexHtml.exists()}")
                setInstalledVersion(formattedVer)
                callback.onLog("部署成功！Obsidian 核心版本: $formattedVer")
                callback.onSuccess(formattedVer)
            } else {
                callback.onError("核心文件解压后完整性校验失败，请重试")
            }

        } catch (e: Exception) {
            callback.onError("发生异常: ${e.message}")
            e.printStackTrace()
        } finally {
            if (destGzFile.exists()) {
                destGzFile.delete()
            }
        }
    }

    private fun isValidGzipFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1024) return false
        return try {
            java.io.FileInputStream(file).use { fis ->
                val header = ByteArray(2)
                val read = fis.read(header)
                read == 2 &&
                    header[0] == 0x1F.toByte() &&
                    header[1] == 0x8B.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }
}
