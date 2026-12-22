package com.focusguard.app

import com.focusguard.app.core.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class UpdateCheckerTest {

    @Test
    fun semverComparisonAndDownloadUrlAllowlistWork() {
        assertEquals(BuildConfig.VERSION_NAME, UpdateChecker.CURRENT_APP_VERSION)
        assertEquals(1, UpdateChecker.compareSemver("v1.5.0", "1.4.12"))
        assertEquals(0, UpdateChecker.compareSemver("v1.4.12", "1.4.12"))
        assertEquals(-1, UpdateChecker.compareSemver("1.4.11", "1.4.12"))

        assertTrue(UpdateChecker.isAllowedDownloadUrl("https://github.com/Mahbubulhuq123/focusguard/releases/download/v1.2.0/FocusGuard-Android-v1.2.0-universal.apk"))
        assertTrue(UpdateChecker.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/apk"))
        assertFalse(UpdateChecker.isAllowedDownloadUrl("http://github.com/Mahbubulhuq123/focusguard/releases/download/v1.2.0/app.apk"))
        assertFalse(UpdateChecker.isAllowedDownloadUrl("https://evil.example.com/app.apk"))
    }

    @Test
    fun checkLatestReleaseAndDownloadApkWorkAgainstMockServer() {
        val payloadBytes = "FAKE_APK_BINARY_CONTENT".toByteArray(Charsets.UTF_8)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val reqLine = reader.readLine() ?: return@use
                    val path = reqLine.split(" ").getOrElse(1) { "/" }
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    if (path == "/latest") {
                        val json = """{"tag_name":"v1.2.0","assets":[{"name":"FocusGuard-Android-v1.2.0-universal.apk","browser_download_url":"$base/app.apk"}]}""".toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(json)
                    } else if (path == "/win-only") {
                        val json = """{"tag_name":"v1.4.4","assets":[{"name":"FocusGuard-Windows-v1.4.4.zip","browser_download_url":"$base/win.zip"},{"name":"FocusGuard-Android-v1.4.3-universal.apk","browser_download_url":"$base/app.apk"}]}""".toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(json)
                    } else if (path == "/no-apk") {
                        val json = """{"tag_name":"v1.5.0","assets":[{"name":"FocusGuard-Windows-v1.5.0.zip","browser_download_url":"$base/win.zip"}]}""".toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(json)
                    } else if (path == "/app.apk") {
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\nContent-Length: ${payloadBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(payloadBytes)
                    }
                    out.flush()
                }
            }
        }

        val tmpFile = File.createTempFile("fg-upd-test-", ".apk")
        try {
            val info = UpdateChecker.checkLatestRelease(
                currentVersion = "1.1.0",
                apiUrlOverride = "$base/latest"
            )
            assertTrue(info.updateAvailable)
            assertEquals("v1.2.0", info.latestVersion)
            assertEquals("$base/app.apk", info.downloadUrl)

            var lastPct = 0
            UpdateChecker.downloadApk(info.downloadUrl, tmpFile) { pct -> lastPct = pct }
            assertEquals(100, lastPct)
            assertEquals("FAKE_APK_BINARY_CONTENT", tmpFile.readText(Charsets.UTF_8))

            // Windows-only release tag (v1.4.4 carrying FocusGuard-Android-v1.4.3-universal.apk):
            // Android v1.4.3 must stay up-to-date (no reinstall loop), while Android v1.4.1 updates to v1.4.3.
            val sameAndroid = UpdateChecker.checkLatestRelease(
                currentVersion = "1.4.3",
                apiUrlOverride = "$base/win-only"
            )
            assertFalse(sameAndroid.updateAvailable)
            assertEquals("v1.4.3", sameAndroid.latestVersion)

            val olderAndroid = UpdateChecker.checkLatestRelease(
                currentVersion = "1.4.1",
                apiUrlOverride = "$base/win-only"
            )
            assertTrue(olderAndroid.updateAvailable)
            assertEquals("v1.4.3", olderAndroid.latestVersion)
            assertEquals("$base/app.apk", olderAndroid.downloadUrl)

            // Release tag without an APK asset attached yet must not claim updateAvailable
            val noApk = UpdateChecker.checkLatestRelease(
                currentVersion = "1.4.3",
                apiUrlOverride = "$base/no-apk"
            )
            assertFalse(noApk.updateAvailable)
        } finally {
            tmpFile.delete()
            server.close()
            worker.join(1000)
        }
    }
}
