package com.wmods.wppenhacer.utils

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Raw TCP loopback client for the embedded Baileys Sound-Sticker daemon (127.0.0.1:39871).
 *
 * Uses `java.net.Socket` directly rather than `HttpURLConnection` so Android's
 * `NetworkSecurityPolicy` (`cleartextTrafficPermitted="false"` inside `com.whatsapp`)
 * never blocks localhost communication.
 */
object SoundBotClient {

    const val HOST = "127.0.0.1"
    const val PORT = 39871

    data class StatusResult(
        val running: Boolean,
        val state: String,
        val userJid: String,
        val userPhone: String,
        val pairingCode: String,
        val lastError: String,
        val logs: List<String>
    )

    data class PairResult(
        val ok: Boolean,
        val pairingCode: String = "",
        val alreadyConnected: Boolean = false,
        val userPhone: String = "",
        val error: String = ""
    )

    data class SendResult(
        val ok: Boolean,
        val messageId: String = "",
        val error: String = ""
    )

    @JvmStatic
    fun getStatus(timeoutMs: Int = 1800): StatusResult? {
        val resp = rawHttpRequest("GET", "/status", null, timeoutMs, timeoutMs) ?: return null
        val json = runCatching { JSONObject(resp.second) }.getOrNull() ?: return null
        val logsArr = json.optJSONArray("logs")
        val logs = ArrayList<String>(logsArr?.length() ?: 0)
        if (logsArr != null) {
            for (i in 0 until logsArr.length()) {
                logs.add(logsArr.optString(i))
            }
        }
        return StatusResult(
            running = true,
            state = json.optString("state", "starting"),
            userJid = json.optString("userJid", ""),
            userPhone = json.optString("userPhone", ""),
            pairingCode = json.optString("pairingCode", ""),
            lastError = json.optString("lastError", ""),
            logs = logs
        )
    }

    @JvmStatic
    fun requestPairingCode(phone: String): PairResult {
        val body = JSONObject().apply { put("phone", phone) }.toString()
        val resp = rawHttpRequest("POST", "/pair", body, 2500, 18_000)
            ?: return PairResult(
                ok = false,
                error = "O motor de som ainda está iniciando (aguarde 3 segundos e toque novamente)."
            )
        val json = runCatching { JSONObject(resp.second) }.getOrNull()
            ?: return PairResult(ok = false, error = "Resposta inválida do motor de som.")
        if (!json.optBoolean("ok", false)) {
            return PairResult(ok = false, error = json.optString("error", "Falha ao gerar código"))
        }
        return PairResult(
            ok = true,
            pairingCode = json.optString("pairingCode", ""),
            alreadyConnected = json.optBoolean("alreadyConnected", false),
            userPhone = json.optString("userPhone", "")
        )
    }

    @JvmStatic
    fun logout(): Boolean {
        val resp = rawHttpRequest("POST", "/logout", "{}", 2000, 8000) ?: return false
        return runCatching { JSONObject(resp.second).optBoolean("ok", false) }.getOrDefault(false)
    }

    @JvmStatic
    fun sendSoundSticker(
        chatJid: String,
        isSelfChat: Boolean,
        keyId: String?,
        webpBytes: ByteArray,
        opusBytes: ByteArray,
        durationMs: Long,
        isAnimated: Boolean,
        packName: String,
        author: String
    ): SendResult {
        val payload = JSONObject().apply {
            put("chatJid", chatJid)
            put("isSelfChat", isSelfChat)
            if (!keyId.isNullOrBlank()) put("keyId", keyId)
            put("webpBase64", Base64.encodeToString(webpBytes, Base64.NO_WRAP))
            put("opusBase64", Base64.encodeToString(opusBytes, Base64.NO_WRAP))
            put("durationMs", durationMs)
            put("isAnimated", isAnimated)
            put("packName", packName)
            put("author", author)
        }.toString()

        val resp = rawHttpRequest("POST", "/send-sound-sticker", payload, 3000, 65_000)
            ?: return SendResult(
                ok = false,
                error = "Motor de figurinhas com som está desligado. Ative a chave 'Ativar Figurinhas com Som' no Painel do Bot do WA-NI-ULTRA."
            )
        val json = runCatching { JSONObject(resp.second) }.getOrNull()
            ?: return SendResult(ok = false, error = "Resposta inválida do motor de som.")
        return if (json.optBoolean("ok", false)) {
            SendResult(ok = true, messageId = json.optString("messageId", ""))
        } else {
            SendResult(ok = false, error = json.optString("error", "Falha no envio da figurinha sonora"))
        }
    }

    @JvmStatic
    fun downloadMediaByKey(keyId: String): ByteArray? {
        if (keyId.isBlank()) return null
        val payload = JSONObject().apply { put("keyId", keyId) }.toString()
        val resp = rawHttpRequest("POST", "/download-media", payload, 2000, 45_000) ?: return null
        if (resp.first != 200) return null
        val b64 = runCatching { JSONObject(resp.second).optString("mediaBase64", "") }.getOrDefault("")
        if (b64.isEmpty()) return null
        return runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
    }

    private fun rawHttpRequest(
        method: String,
        path: String,
        jsonBody: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): Pair<Int, String>? {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(HOST, PORT), connectTimeoutMs)
                sock.soTimeout = readTimeoutMs
                val bodyBytes = jsonBody?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                val header = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: $HOST:$PORT\r\n")
                    append("Connection: close\r\n")
                    if (jsonBody != null) {
                        append("Content-Type: application/json; charset=utf-8\r\n")
                        append("Content-Length: ${bodyBytes.size}\r\n")
                    }
                    append("\r\n")
                }
                val out = sock.getOutputStream()
                out.write(header.toByteArray(Charsets.UTF_8))
                if (bodyBytes.isNotEmpty()) {
                    out.write(bodyBytes)
                }
                out.flush()

                val rawResp = readAllBytes(sock.getInputStream())
                val rawStr = String(rawResp, Charsets.UTF_8)
                val splitIdx = rawStr.indexOf("\r\n\r\n")
                if (splitIdx < 0) return null
                val headPart = rawStr.substring(0, splitIdx)
                val bodyPart = rawStr.substring(splitIdx + 4)
                val statusLine = headPart.lineSequence().firstOrNull().orEmpty()
                val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 500
                Pair(code, bodyPart)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(4096)
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
