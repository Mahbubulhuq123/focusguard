package com.focusguard.app.core

import com.focusguard.app.BuildConfig
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val updateAvailable: Boolean,
    val downloadUrl: String,
    val releasePageUrl: String
)

object UpdateChecker {

    val CURRENT_APP_VERSION: String
        get() = BuildConfig.VERSION_NAME
    const val DEFAULT_GITHUB_REPO = "Mahbubulhuq123/focusguard"
    private const val TIMEOUT_MS = 12_000
    private val ANDROID_APK_VERSION_RE = Regex(
        "FocusGuard-Android-v?(\\d+\\.\\d+\\.\\d+)(?:-[A-Za-z0-9._-]+)?\\.apk",
        RegexOption.IGNORE_CASE
    )

    internal fun extractAndroidAssetVersion(assetName: String): String {
        val m = ANDROID_APK_VERSION_RE.find(assetName.trim()) ?: return ""
        return "v${m.groupValues[1]}"
    }

    fun compareSemver(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until 3) {
            val da = pa.getOrElse(i) { 0 }
            val db = pb.getOrElse(i) { 0 }
            if (da > db) return 1
            if (da < db) return -1
        }
        return 0
    }

    fun isAllowedDownloadUrl(rawUrl: String, repo: String = DEFAULT_GITHUB_REPO): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "127.0.0.1" || host == "localhost") {
            return scheme == "http" || scheme == "https"
        }
        if (scheme != "https") return false
        val cleanRepo = repo.trim().lowercase()
        if (host == "github.com") {
            return (uri.path?.lowercase() ?: "").startsWith("/$cleanRepo/releases/")
        }
        return host == "objects.githubusercontent.com" || host == "release-assets.githubusercontent.com"
    }

    fun checkLatestRelease(
        currentVersion: String = CURRENT_APP_VERSION,
        repo: String = DEFAULT_GITHUB_REPO,
        apiUrlOverride: String? = null
    ): UpdateInfo {
        val cleanRepo = repo.trim()
        val releasePageUrl = "https://github.com/$cleanRepo/releases/latest"
        val apiUrl = apiUrlOverride ?: "https://api.github.com/repos/$cleanRepo/releases/latest"

        var releaseTag = ""
        var latestVersion = ""
        var downloadUrl = ""

        runCatching {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", "FocusGuard-Android/$currentVersion")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            try {
                if (conn.responseCode in 200..299) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val json = JSONObject(body)
                    releaseTag = json.optString("tag_name", "").trim()
                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            val url = asset.optString("browser_download_url", "")
                            if (name.endsWith(".apk", ignoreCase = true) && isAllowedDownloadUrl(url, cleanRepo)) {
                                downloadUrl = url
                                latestVersion = extractAndroidAssetVersion(name).ifEmpty { releaseTag }
                                break
                            }
                        }
                    }
                    if (latestVersion.isEmpty()) {
                        latestVersion = releaseTag
                    }
                }
            } finally {
                conn.disconnect()
            }
        }

        // Fallback via HEAD /releases/latest redirect + public expanded_assets HTML when GitHub API rate-limits
        if (releaseTag.isEmpty() && apiUrlOverride == null) {
            runCatching {
                val conn = (URL(releasePageUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    instanceFollowRedirects = false
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("User-Agent", "FocusGuard-Android/$currentVersion")
                }
                try {
                    val loc = conn.getHeaderField("Location") ?: ""
                    val match = Regex("/releases/tag/([^/?#]+)", RegexOption.IGNORE_CASE).find(loc)
                    if (match != null) {
                        releaseTag = match.groupValues[1].trim()
                    }
                } finally {
                    conn.disconnect()
                }
            }

            if (releaseTag.isNotEmpty()) {
                runCatching {
                    val expUrl = "https://github.com/$cleanRepo/releases/expanded_assets/$releaseTag"
                    val expConn = (URL(expUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = TIMEOUT_MS
                        readTimeout = TIMEOUT_MS
                        setRequestProperty("User-Agent", "FocusGuard-Android/$currentVersion")
                    }
                    try {
                        if (expConn.responseCode in 200..299) {
                            val html = BufferedReader(InputStreamReader(expConn.inputStream, Charsets.UTF_8)).use { it.readText() }
                            val mApk = ANDROID_APK_VERSION_RE.find(html)
                            if (mApk != null) {
                                val apkName = mApk.value
                                val candidate = "https://github.com/$cleanRepo/releases/download/$releaseTag/$apkName"
                                if (isAllowedDownloadUrl(candidate, cleanRepo)) {
                                    downloadUrl = candidate
                                    latestVersion = "v${mApk.groupValues[1]}"
                                }
                            }
                        }
                    } finally {
                        expConn.disconnect()
                    }
                }

                if (downloadUrl.isEmpty()) {
                    val candidate = "https://github.com/$cleanRepo/releases/download/$releaseTag/FocusGuard-Android-$releaseTag-universal.apk"
                    if (isAllowedDownloadUrl(candidate, cleanRepo)) {
                        runCatching {
                            val headConn = (URL(candidate).openConnection() as HttpURLConnection).apply {
                                requestMethod = "HEAD"
                                instanceFollowRedirects = false
                                connectTimeout = TIMEOUT_MS
                                readTimeout = TIMEOUT_MS
                                setRequestProperty("User-Agent", "FocusGuard-Android/$currentVersion")
                            }
                            try {
                                if (headConn.responseCode in 200..399) {
                                    downloadUrl = candidate
                                    latestVersion = releaseTag
                                }
                            } finally {
                                headConn.disconnect()
                            }
                        }
                    }
                }
                if (latestVersion.isEmpty()) {
                    latestVersion = releaseTag
                }
            }
        }

        val resolvedLatest = latestVersion.ifEmpty { currentVersion }
        val updateAvailable = latestVersion.isNotEmpty() &&
            downloadUrl.isNotEmpty() &&
            compareSemver(latestVersion, currentVersion) > 0
        return UpdateInfo(
            currentVersion = currentVersion,
            latestVersion = resolvedLatest,
            updateAvailable = updateAvailable,
            downloadUrl = downloadUrl,
            releasePageUrl = releasePageUrl
        )
    }

    fun downloadApk(
        downloadUrl: String,
        destFile: File,
        repo: String = DEFAULT_GITHUB_REPO,
        onProgress: (Int) -> Unit = {}
    ): File {
        require(isAllowedDownloadUrl(downloadUrl, repo)) { "Untrusted APK download URL rejected." }
        destFile.parentFile?.mkdirs()
        var currentUrl = downloadUrl
        var redirects = 0
        while (redirects < 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = TIMEOUT_MS
                readTimeout = 60_000
                setRequestProperty("User-Agent", "FocusGuard-Android/$CURRENT_APP_VERSION")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirect without Location header.")
                    require(isAllowedDownloadUrl(loc, repo)) { "Untrusted redirect URL rejected." }
                    currentUrl = loc
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("APK download failed (HTTP $code).")
                }
                val total = conn.contentLengthLong
                val tmpFile = File(destFile.parentFile, destFile.name + ".tmp")
                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16_384)
                        var copied = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            copied += n
                            if (total > 0) {
                                onProgress(((copied * 100) / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
                onProgress(100)
                return destFile
            } finally {
                conn.disconnect()
            }
        }
        throw IllegalStateException("Too many redirects while downloading update APK.")
    }
}
