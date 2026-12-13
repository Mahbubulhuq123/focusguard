package com.focusguard.app

import com.focusguard.app.core.RelayClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class RelayClientTest {

    @Test
    fun relayClientRejectsPlainHttpForRemoteHosts() {
        val result = runCatching { RelayClient.validateRelayUrl("http://example.com") }
        assertTrue(result.isFailure)
        assertEquals(
            "https://focusguard-otp-relay.focusguard-app.workers.dev",
            RelayClient.validateRelayUrl("https://focusguard-otp-relay.focusguard-app.workers.dev/")
        )
    }

    @Test
    fun relayClientHandlesHealthPairAndOtpSend() {
        val received = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val reqLine = reader.readLine() ?: return@use
                    val path = reqLine.split(" ").getOrElse(1) { "/" }
                    var contentLength = 0
                    while (true) {
                        val hdr = reader.readLine() ?: break
                        if (hdr.isEmpty()) break
                        if (hdr.lowercase().startsWith("content-length:")) {
                            contentLength = hdr.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val bodyChars = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(bodyChars, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val reqBody = String(bodyChars, 0, read)
                    val respJson = when {
                        path == "/health" -> """{"ok":true,"botUsername":"AccountabilityCodebot"}"""
                        path == "/v1/telegram/pair-start" -> """{"ok":true,"pairCode":"FGPAIR9988","botUsername":"AccountabilityCodebot","inviteUrl":"https://t.me/AccountabilityCodebot?start=FGPAIR9988"}"""
                        path.startsWith("/v1/telegram/pair-status") -> """{"ok":true,"paired":true,"chatId":"99887766","name":"Partner","chatIdMasked":"****7766","partnerToken":"tok.hmac123"}"""
                        path == "/v1/otp/send" -> {
                            received.add(reqBody)
                            """{"ok":true}"""
                        }
                        else -> """{"error":"Not found"}"""
                    }
                    val bytes = respJson.toByteArray(Charsets.UTF_8)
                    val out = s.getOutputStream()
                    val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        try {
            val base = "http://127.0.0.1:${server.localPort}"
            assertTrue(RelayClient.checkHealth(base))

            val started = RelayClient.startTelegramPair(base)
            assertEquals("FGPAIR9988", started.pairCode)

            val st = RelayClient.checkTelegramPair(base, started.pairCode)
            assertTrue(st.paired)
            assertEquals("99887766", st.chatId)
            assertEquals("tok.hmac123", st.partnerToken)

            RelayClient.sendOtpOrAlert(
                relayUrl = base,
                provider = "email",
                target = "partner@example.com",
                kind = "approval_otp",
                action = "unlock",
                code = "482910",
                partnerName = "Partner"
            )
            assertEquals(1, received.size)
            val sentJson = JSONObject(received[0])
            assertEquals("email", sentJson.getString("provider"))
            assertEquals("482910", sentJson.getString("code"))
        } finally {
            server.close()
            worker.join(1000)
        }
    }
}
