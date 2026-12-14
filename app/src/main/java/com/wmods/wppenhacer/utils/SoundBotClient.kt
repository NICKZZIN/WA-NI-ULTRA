package com.wmods.wppenhacer.utils

import android.content.Context
import android.util.Base64
import com.wmods.wppenhacer.service.SoundStickerBotService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.min

/**
 * Raw TCP loopback client for the On-Demand Baileys Sticker & Sound-Sticker daemon (`127.0.0.1:39871`).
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

    /**
     * Checks saved `creds.json` across internal + shadow + external mirrors WITHOUT starting Node.js!
     * Allows `StickerBotActivity` to display `🟢 Sessão Salva (+55...) · Modo Sob Demanda (0% bateria)`
     * while `:soundbot` is completely hibernating!
     */
    @JvmStatic
    fun readSavedSessionFromDisk(context: Context): Pair<Boolean, String> {
        val candidates = ArrayList<File>(6).apply {
            add(File(context.filesDir, "soundbot_data/sessao/creds.json"))
            add(File(context.filesDir, "soundbot_data/sessao/creds.json.bak"))
            add(File(context.filesDir, "soundbot_data/sessao_mirror/creds.json"))
            for (ext in SoundStickerBotService.collectExternalSessionBackupDirs(context)) {
                add(File(ext, "creds.json"))
                add(File(ext, "creds.json.bak"))
            }
        }
        for (file in candidates) {
            if (!file.exists() || file.length() < 32L) continue
            val parsed = runCatching {
                val json = JSONObject(file.readText(Charsets.UTF_8))
                val hasAccount = json.has("account") && !json.isNull("account")
                val meId = json.optJSONObject("me")?.optString("id", "").orEmpty()
                if (hasAccount && meId.contains(":")) {
                    val phone = meId.substringBefore(':').substringBefore('@').filter { it.isDigit() }
                    Pair(true, phone)
                } else {
                    null
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return Pair(false, "")
    }

    @JvmStatic
    fun getStatus(timeoutMs: Int = 1500, keepAwake: Boolean = false): StatusResult? {
        val path = if (keepAwake) "/status?keepAwake=1" else "/status"
        val resp = rawHttpRequest("GET", path, null, timeoutMs, timeoutMs) ?: return null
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
    fun pokeNetwork(): Boolean {
        val resp = rawHttpRequest("POST", "/poke-network", "{}", 800, 1500) ?: return false
        return resp.first == 200
    }

    @JvmStatic
    fun requestPairingCode(phone: String): PairResult {
        val body = JSONObject().apply { put("phone", phone) }.toString()
        val resp = rawHttpRequest("POST", "/pair", body, 2500, 18_000)
            ?: return PairResult(
                ok = false,
                error = "O motor do bot ainda está acordando (aguarde 3 segundos e toque novamente)."
            )
        val json = runCatching { JSONObject(resp.second) }.getOrNull()
            ?: return PairResult(ok = false, error = "Resposta inválida do motor do bot.")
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
    fun sendPlainSticker(
        chatJid: String,
        isSelfChat: Boolean,
        keyId: String?,
        webpBytes: ByteArray,
        isAnimated: Boolean,
        packName: String,
        author: String
    ): SendResult {
        val prefix = buildString(256) {
            append("{\"chatJid\":")
            append(JSONObject.quote(chatJid))
            append(",\"isSelfChat\":")
            append(isSelfChat)
            if (!keyId.isNullOrBlank()) {
                append(",\"keyId\":")
                append(JSONObject.quote(keyId))
            }
            append(",\"isAnimated\":")
            append(isAnimated)
            append(",\"packName\":")
            append(JSONObject.quote(packName))
            append(",\"author\":")
            append(JSONObject.quote(author))
            append(",\"webpBase64\":\"")
        }.toByteArray(Charsets.UTF_8)
        val suffix = "\"}".toByteArray(Charsets.UTF_8)
        val contentLength = prefix.size.toLong() + base64Len(webpBytes.size) + suffix.size

        val resp = rawHttpStreamingPost("/send-sticker", contentLength, 3500, 75_000) { out ->
            out.write(prefix)
            writeStreamedBase64(out, webpBytes)
            out.write(suffix)
        } ?: return SendResult(
            ok = false,
            error = "Não foi possível acordar o motor do bot. Abra o WA-NI-ULTRA › Painel do Bot e verifique a conexão."
        )
        val json = runCatching { JSONObject(resp.second) }.getOrNull()
            ?: return SendResult(ok = false, error = "Resposta inválida do motor do bot.")
        return if (json.optBoolean("ok", false)) {
            SendResult(ok = true, messageId = json.optString("messageId", ""))
        } else {
            SendResult(ok = false, error = json.optString("error", "Falha no envio da figurinha"))
        }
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
        val prefix = buildString(256) {
            append("{\"chatJid\":")
            append(JSONObject.quote(chatJid))
            append(",\"isSelfChat\":")
            append(isSelfChat)
            if (!keyId.isNullOrBlank()) {
                append(",\"keyId\":")
                append(JSONObject.quote(keyId))
            }
            append(",\"durationMs\":")
            append(durationMs)
            append(",\"isAnimated\":")
            append(isAnimated)
            append(",\"packName\":")
            append(JSONObject.quote(packName))
            append(",\"author\":")
            append(JSONObject.quote(author))
            append(",\"webpBase64\":\"")
        }.toByteArray(Charsets.UTF_8)
        val mid = "\",\"opusBase64\":\"".toByteArray(Charsets.UTF_8)
        val suffix = "\"}".toByteArray(Charsets.UTF_8)
        val contentLength = prefix.size.toLong() +
            base64Len(webpBytes.size) +
            mid.size +
            base64Len(opusBytes.size) +
            suffix.size

        val resp = rawHttpStreamingPost("/send-sound-sticker", contentLength, 3500, 85_000) { out ->
            out.write(prefix)
            writeStreamedBase64(out, webpBytes)
            out.write(mid)
            writeStreamedBase64(out, opusBytes)
            out.write(suffix)
        } ?: return SendResult(
            ok = false,
            error = "Não foi possível acordar o motor do bot. Abra o WA-NI-ULTRA › Painel do Bot e verifique a conexão."
        )
        val json = runCatching { JSONObject(resp.second) }.getOrNull()
            ?: return SendResult(ok = false, error = "Resposta inválida do motor do bot.")
        return if (json.optBoolean("ok", false)) {
            SendResult(ok = true, messageId = json.optString("messageId", ""))
        } else {
            SendResult(ok = false, error = json.optString("error", "Falha no envio da figurinha sonora"))
        }
    }

    private fun base64Len(rawBytes: Int): Long =
        if (rawBytes <= 0) 0L else ((rawBytes.toLong() + 2L) / 3L) * 4L

    /**
     * Encodes [raw] as `Base64.NO_WRAP` in 24 KB (`3 * 8192`) chunks directly to [out],
     * using < 40 KB of Java heap instead of ~12 MB of temporary JSON/Base64 strings inside `com.whatsapp`.
     */
    private fun writeStreamedBase64(out: OutputStream, raw: ByteArray) {
        if (raw.isEmpty()) return
        val chunkMultOf3 = 24 * 1024 // 24,576 is divisible by 3 -> zero mid-stream '=' padding!
        var offset = 0
        while (offset < raw.size) {
            val len = min(chunkMultOf3, raw.size - offset)
            val encodedChunk = Base64.encode(raw, offset, len, Base64.NO_WRAP)
            out.write(encodedChunk)
            offset += len
        }
    }

    private fun rawHttpStreamingPost(
        path: String,
        contentLength: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        writeBody: (OutputStream) -> Unit
    ): Pair<Int, String>? {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(HOST, PORT), connectTimeoutMs)
                sock.soTimeout = readTimeoutMs
                val header = buildString(192) {
                    append("POST $path HTTP/1.1\r\n")
                    append("Host: $HOST:$PORT\r\n")
                    append("Connection: close\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: $contentLength\r\n\r\n")
                }
                val out = sock.getOutputStream()
                out.write(header.toByteArray(Charsets.UTF_8))
                writeBody(out)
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
