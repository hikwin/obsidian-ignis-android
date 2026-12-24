package com.ignis.obsidian.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 检查 hikwin/obsidian-ignis-android 的 GitHub Tags / Releases 更新，
 * 比较版本号并自动下载 Release Assets 中的 APK（直连失败时自动切换国内加速源）。
 */
class AppUpdateManager(private val context: Context) {

    data class UpdateInfo(
        val tagName: String,
        val versionName: String,
        val title: String,
        val releaseNotes: String,
        val apkName: String,
        val apkDownloadUrl: String
    )

    interface DownloadCallback {
        fun onLog(message: String)
        fun onProgress(percentage: Float, downloadedBytes: Long, totalBytes: Long, speed: String)
        fun onSuccess(apkFile: File)
        fun onError(error: String)
    }

    companion object {
        private const val REPO = "hikwin/obsidian-ignis-android"
        private const val API_RELEASES = "https://api.github.com/repos/$REPO/releases?per_page=10"
        private const val API_TAGS = "https://api.github.com/repos/$REPO/tags?per_page=20"
        private const val API_RELEASE_BY_TAG = "https://api.github.com/repos/$REPO/releases/tags/"
        private const val PAGE_RELEASES_LATEST = "https://github.com/$REPO/releases/latest"
        private const val PAGE_TAGS = "https://github.com/$REPO/tags"

        private val AUTO_DOWNLOAD_SOURCES = listOf(
            "GitHub 直连" to "",
            "gh-proxy 加速源" to "https://gh-proxy.com/",
            "ghproxy 加速源" to "https://ghproxy.net/",
            "hk.gh-proxy 加速源" to "https://hk.gh-proxy.com/"
        )

        private val MIRROR_FALLBACKS = listOf(
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
            "https://hk.gh-proxy.com/"
        )

        fun normalizeVersion(raw: String): String {
            return raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore("-")
                .substringBefore("+")
                .trim()
        }

        /**
         * 语义化版本号比较：remote > current 时返回 true
         */
        fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
            val remoteParts = parseVersionParts(remoteTag)
            val currentParts = parseVersionParts(currentVersion)
            if (remoteParts.isEmpty() || currentParts.isEmpty()) return false

            val maxLen = maxOf(remoteParts.size, currentParts.size)
            for (i in 0 until maxLen) {
                val r = remoteParts.getOrElse(i) { 0 }
                val c = currentParts.getOrElse(i) { 0 }
                if (r != c) return r > c
            }
            return false
        }

        private fun parseVersionParts(raw: String): List<Int> {
            val cleaned = normalizeVersion(raw)
            val match = Regex("""(\d+(?:\.\d+)*)""").find(cleaned) ?: return emptyList()
            return match.groupValues[1].split(".").mapNotNull { it.toIntOrNull() }
        }
    }

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun getCurrentVersionName(): String {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            pkgInfo.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    /**
     * 拉取 GitHub Tags / Releases 并返回最新版本信息
     */
    suspend fun checkUpdate(): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        // 策略 1: 请求 GitHub Releases API（同时拿到所有最新 Tag 和 APK Asset 下载地址）
        val fromReleases = fetchFromReleasesApi()
        if (fromReleases != null) {
            return@withContext Result.success(fromReleases)
        }

        // 策略 2: 请求 GitHub Tags API，取最高版本号 Tag 并查对应 Release Assets
        val fromTags = fetchFromTagsApi()
        if (fromTags != null) {
            return@withContext Result.success(fromTags)
        }

        // 策略 3: 国内网络无法访问 api.github.com 时，自动通过加速镜像解析最新 Release 与 APK 链接
        val fromMirrors = fetchFromMirrors()
        if (fromMirrors != null) {
            return@withContext Result.success(fromMirrors)
        }

        Result.failure(Exception("无法连接 GitHub 获取版本信息，请检查网络连接后重试"))
    }

    private fun fetchFromReleasesApi(): UpdateInfo? {
        return try {
            val req = Request.Builder()
                .url(API_RELEASES)
                .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                .header("Accept", "application/vnd.github.v3+json")
                .build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val arr = JsonParser.parseString(body).asJsonArray
                var best: UpdateInfo? = null
                for (elem in arr) {
                    val obj = elem.asJsonObject
                    if (obj.get("draft")?.asBoolean == true) continue
                    val candidate = parseReleaseJson(obj) ?: continue
                    if (best == null || isNewerVersion(candidate.tagName, best.tagName)) {
                        best = candidate
                    }
                }
                best
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchFromTagsApi(): UpdateInfo? {
        return try {
            val req = Request.Builder()
                .url(API_TAGS)
                .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                .header("Accept", "application/vnd.github.v3+json")
                .build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val arr = JsonParser.parseString(body).asJsonArray
                var bestTag: String? = null
                for (elem in arr) {
                    val name = elem.asJsonObject.get("name")?.asString ?: continue
                    if (parseVersionParts(name).isEmpty()) continue
                    if (bestTag == null || isNewerVersion(name, bestTag)) {
                        bestTag = name
                    }
                }
                if (bestTag == null) return null

                // 根据最高 Tag 查询对应 Release 的 Assets
                val encodedTag = URLEncoder.encode(bestTag, "UTF-8").replace("+", "%2B")
                val relReq = Request.Builder()
                    .url("$API_RELEASE_BY_TAG$encodedTag")
                    .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                    .header("Accept", "application/vnd.github.v3+json")
                    .build()
                apiClient.newCall(relReq).execute().use { relResp ->
                    if (relResp.isSuccessful) {
                        val relBody = relResp.body?.string()
                        if (!relBody.isNullOrBlank()) {
                            parseReleaseJson(JsonParser.parseString(relBody).asJsonObject)?.let { return it }
                        }
                    }
                }

                // 若该 Tag 尚未创建 Release 或无 Assets，返回仅含 Tag 的信息（无 APK 链接）
                UpdateInfo(
                    tagName = bestTag,
                    versionName = normalizeVersion(bestTag),
                    title = bestTag,
                    releaseNotes = "",
                    apkName = "",
                    apkDownloadUrl = ""
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchFromMirrors(): UpdateInfo? {
        for (mirror in MIRROR_FALLBACKS) {
            try {
                // 1. 先尝试通过镜像访问 /releases/latest 获取跳转后的 Tag
                val latestUrl = "$mirror$PAGE_RELEASES_LATEST"
                val req = Request.Builder()
                    .url(latestUrl)
                    .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                    .build()
                apiClient.newCall(req).execute().use { resp ->
                    val finalUrl = resp.request.url.toString()
                    val html = resp.body?.string() ?: ""

                    var tag = if (finalUrl.contains("/releases/tag/")) {
                        finalUrl.substringAfter("/releases/tag/").substringBefore("?").substringBefore("/")
                    } else {
                        Regex("""/$REPO/releases/tag/([^"'?#/\s]+)""").find(html)?.groupValues?.get(1) ?: ""
                    }

                    // 2. 如果 latest 页面未找到 Tag，退回解析 /tags 页面
                    if (tag.isBlank()) {
                        val tagsReq = Request.Builder()
                            .url("$mirror$PAGE_TAGS")
                            .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                            .build()
                        apiClient.newCall(tagsReq).execute().use { tagsResp ->
                            val tagsHtml = tagsResp.body?.string() ?: ""
                            val matches = Regex("""/$REPO/releases/tag/([^"'?#/\s]+)""").findAll(tagsHtml)
                            for (m in matches) {
                                val candidate = m.groupValues[1]
                                if (parseVersionParts(candidate).isNotEmpty()) {
                                    if (tag.isBlank() || isNewerVersion(candidate, tag)) {
                                        tag = candidate
                                    }
                                }
                            }
                        }
                    }

                    if (tag.isNotBlank()) {
                        // 3. 从 expanded_assets 页面提取该 Tag 下的 .apk 资产路径
                        var apkPath = Regex("""/$REPO/releases/download/[^"'?#\s]+\.apk""").find(html)?.value ?: ""
                        if (apkPath.isBlank()) {
                            val assetsPageUrl = "${mirror}https://github.com/$REPO/releases/expanded_assets/$tag"
                            val assetsReq = Request.Builder()
                                .url(assetsPageUrl)
                                .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                                .build()
                            apiClient.newCall(assetsReq).execute().use { assetsResp ->
                                val assetsHtml = assetsResp.body?.string() ?: ""
                                apkPath = Regex("""/$REPO/releases/download/[^"'?#\s]+\.apk""").find(assetsHtml)?.value ?: ""
                            }
                        }

                        val fullApkUrl = if (apkPath.isNotBlank()) "https://github.com$apkPath" else ""
                        val apkName = fullApkUrl.substringAfterLast("/", "")
                        return UpdateInfo(
                            tagName = tag,
                            versionName = normalizeVersion(tag),
                            title = tag,
                            releaseNotes = "",
                            apkName = apkName,
                            apkDownloadUrl = fullApkUrl
                        )
                    }
                }
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    private fun parseReleaseJson(obj: JsonObject): UpdateInfo? {
        val tagName = obj.get("tag_name")?.asString?.trim() ?: return null
        if (tagName.isBlank()) return null

        val title = obj.get("name")?.asString?.takeIf { it.isNotBlank() } ?: tagName
        val notes = obj.get("body")?.asString?.trim() ?: ""

        var apkName = ""
        var apkUrl = ""
        val assets = obj.getAsJsonArray("assets")
        if (assets != null) {
            // 优先匹配 release apk，其次匹配任意 .apk
            for (item in assets) {
                val asset = item.asJsonObject
                val name = asset.get("name")?.asString ?: ""
                val url = asset.get("browser_download_url")?.asString ?: ""
                if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                    if (apkUrl.isBlank() || name.contains("release", ignoreCase = true)) {
                        apkName = name
                        apkUrl = url
                    }
                }
            }
        }

        return UpdateInfo(
            tagName = tagName,
            versionName = normalizeVersion(tagName),
            title = title,
            releaseNotes = notes,
            apkName = apkName,
            apkDownloadUrl = apkUrl
        )
    }

    /**
     * 自动下载 APK：优先直连 GitHub，失败或超时自动依次切换国内加速源
     */
    suspend fun downloadApk(
        updateInfo: UpdateInfo,
        callback: DownloadCallback
    ) = withContext(Dispatchers.IO) {
        if (updateInfo.apkDownloadUrl.isBlank()) {
            callback.onError("该版本 (${updateInfo.tagName}) 的 Release Assets 中未找到 APK 安装包")
            return@withContext
        }

        val updateDir = File(context.cacheDir, "apk_updates")
        if (!updateDir.exists()) updateDir.mkdirs()

        // 清理旧的缓存 APK
        updateDir.listFiles()?.forEach { old ->
            if (old.isFile && old.name.endsWith(".apk", ignoreCase = true)) {
                old.delete()
            }
        }

        val safeFileName = updateInfo.apkName.ifBlank { "OBServer-${updateInfo.tagName}.apk" }
            .replace(Regex("""[^a-zA-Z0-9._\-]"""), "_")
        val destFile = File(updateDir, safeFileName)
        var lastError = "所有下载源均失败"

        for ((sourceName, mirrorPrefix) in AUTO_DOWNLOAD_SOURCES) {
            val targetUrl = if (mirrorPrefix.isNotBlank()) {
                "$mirrorPrefix${updateInfo.apkDownloadUrl}"
            } else {
                updateInfo.apkDownloadUrl
            }

            callback.onLog("尝试使用 [$sourceName] 下载...")
            try {
                val request = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Android; Mobile) OBServer/1.0")
                    .build()

                downloadClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        lastError = "$sourceName 返回 HTTP ${response.code}"
                        callback.onLog("⚠️ $lastError，自动切换下一个加速节点...")
                        return@use
                    }

                    val body = response.body
                    if (body == null) {
                        lastError = "$sourceName 响应为空"
                        callback.onLog("⚠️ $lastError，自动切换下一个加速节点...")
                        return@use
                    }

                    val totalBytes = body.contentLength()
                    var downloadedBytes = 0L
                    val startTime = System.currentTimeMillis()
                    var lastUpdate = 0L

                    callback.onLog("正在从 [$sourceName] 下载 $safeFileName...")
                    body.byteStream().use { input ->
                        BufferedOutputStream(FileOutputStream(destFile)).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                output.write(buffer, 0, read)
                                downloadedBytes += read

                                val now = System.currentTimeMillis()
                                if (now - lastUpdate >= 250) {
                                    lastUpdate = now
                                    val elapsed = maxOf(0.001, (now - startTime) / 1000.0)
                                    val speedBytes = downloadedBytes / elapsed
                                    val speedStr = if (speedBytes >= 1024 * 1024) {
                                        String.format("%.2f MB/s", speedBytes / (1024 * 1024))
                                    } else {
                                        String.format("%.1f KB/s", speedBytes / 1024)
                                    }
                                    val pct = if (totalBytes > 0) (downloadedBytes.toFloat() / totalBytes * 100f) else 0f
                                    callback.onProgress(pct, downloadedBytes, totalBytes, speedStr)
                                }
                            }
                        }
                    }

                    // 校验是否为合法 APK (ZIP 魔数 PK\x03\x04) 且文件完整
                    if (isValidApkFile(destFile) && (totalBytes <= 0 || downloadedBytes >= totalBytes)) {
                        callback.onProgress(100f, downloadedBytes, downloadedBytes, "下载完成")
                        callback.onLog("✅ [$sourceName] 下载完成，准备唤起系统安装器...")
                        callback.onSuccess(destFile)
                        return@withContext
                    } else {
                        destFile.delete()
                        lastError = "$sourceName 下载的文件校验失败（可能返回了错误页面）"
                        callback.onLog("⚠️ $lastError，自动切换下一个加速节点...")
                    }
                }
            } catch (e: Exception) {
                destFile.delete()
                lastError = "$sourceName 连接失败: ${e.message}"
                callback.onLog("⚠️ $lastError，自动切换下一个加速节点...")
            }
        }

        callback.onError(lastError)
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1024) return false
        return try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(4)
                val read = fis.read(header)
                read == 4 &&
                    header[0] == 0x50.toByte() && // 'P'
                    header[1] == 0x4B.toByte() && // 'K'
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun buildInstallIntent(apkFile: File): Intent {
        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
