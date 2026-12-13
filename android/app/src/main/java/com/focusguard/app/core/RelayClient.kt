package com.focusguard.app.core

import com.focusguard.app.model.DEFAULT_RELAY_URL
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

data class PairStartResult(
    val pairCode: String,
    val botUsername: String,
    val inviteUrl: String
)

data class PairStatusResult(
    val paired: Boolean,
    val chatId: String = "",
    val name: String = "",
    val username: String = "",
    val chatIdMasked: String = "",
    val partnerToken: String = ""
)

object RelayClient {

    private const val TIMEOUT_MS = 12_000

    fun validateRelayUrl(rawUrl: String): String {
        val clean = rawUrl.trim().trimEnd('/')
        val uri = runCatching { URI(clean) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid Relay URL.")
        val scheme = uri.scheme?.lowercase() ?: ""
        val host = uri.host?.lowercase() ?: ""
        val isLocal = host == "127.0.0.1" || host == "localhost"
        if (scheme != "https" && !(scheme == "http" && isLocal)) {
            throw IllegalArgumentException("Relay URL must use https://")
        }
        return clean
    }

    fun checkHealth(relayUrl: String = DEFAULT_RELAY_URL): Boolean {
        val json = requestJson(relayUrl, "GET", "/health", null)
        return json.optBoolean("ok", false)
    }

    fun startTelegramPair(relayUrl: String = DEFAULT_RELAY_URL): PairStartResult {
        val json = requestJson(relayUrl, "POST", "/v1/telegram/pair-start", JSONObject())
        return PairStartResult(
            pairCode = json.getString("pairCode"),
            botUsername = json.optString("botUsername", ""),
            inviteUrl = json.getString("inviteUrl")
        )
    }

    fun checkTelegramPair(relayUrl: String = DEFAULT_RELAY_URL, pairCode: String): PairStatusResult {
        val clean = pairCode.trim().uppercase()
        require(clean.matches(Regex("^[A-Z0-9]{8,20}$"))) { "Invalid pairing code." }
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val json = requestJson(relayUrl, "GET", "/v1/telegram/pair-status?code=$encoded", null)
        return PairStatusResult(
            paired = json.optBoolean("paired", false),
            chatId = json.optString("chatId", ""),
            name = json.optString("name", "Partner"),
            username = json.optString("username", ""),
            chatIdMasked = json.optString("chatIdMasked", ""),
            partnerToken = json.optString("partnerToken", "")
        )
    }

    fun sendOtpOrAlert(
        relayUrl: String = DEFAULT_RELAY_URL,
        provider: String,
        target: String,
        partnerToken: String = "",
        kind: String,
        action: String,
        code: String = "",
        partnerName: String = "Partner"
    ) {
        val payload = JSONObject().apply {
            put("provider", provider)
            put("target", target)
            put("partnerToken", partnerToken)
            put("kind", kind)
            put("action", action)
            put("code", code)
            put("partnerName", partnerName)
        }
        requestJson(relayUrl, "POST", "/v1/otp/send", payload)
    }

    private fun requestJson(
        relayUrl: String,
        method: String,
        path: String,
        body: JSONObject?
    ): JSONObject {
        val base = validateRelayUrl(relayUrl)
        val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            val json = runCatching { JSONObject(text) }.getOrNull() ?: JSONObject()
            if (status !in 200..299) {
                val err = json.optString("error").ifBlank { "Relay request failed (HTTP $status)" }
                throw IllegalStateException(err)
            }
            return json
        } finally {
            conn.disconnect()
        }
    }
}
