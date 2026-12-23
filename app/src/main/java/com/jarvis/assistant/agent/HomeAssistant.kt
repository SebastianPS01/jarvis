package com.jarvis.assistant.agent

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** A Home Assistant problem with a message safe to speak or show, in Spanish. Never carries the token. */
class HaException(message: String) : Exception(message)

/**
 * Home Assistant over its REST API with a long-lived access token.
 * HTTP is only allowed to private/local/Tailscale hosts; anything public must be HTTPS,
 * so the token never crosses the internet in clear text. Android's cleartext policy blocks
 * plain HTTP even on the LAN, so private HTTP goes through a small socket client scoped to
 * hosts [isPrivateHost] accepts; HTTPS uses OkHttp as everywhere else in the app.
 */
class HomeAssistantClient(
    baseUrl: String,
    private val token: String,
    private val transport: ((method: String, url: String, token: String, body: String?) -> Pair<Int, String>)? = null,
) {
    val base: String = normalizeBase(baseUrl)

    init {
        if (token.isBlank()) throw HaException("Falta el token de Home Assistant. Agrégalo en Ajustes, sección Home Assistant.")
    }

    /** GET /api/config: proves address and token, returns a line for the settings screen. */
    fun test(): String {
        val config = JSONObject(request("GET", "/api/config", null))
        val name = config.optString("location_name").ifBlank { "Home Assistant" }
        val version = config.optString("version")
        return if (version.isBlank()) "Conexión correcta con $name." else "Conexión correcta con $name (versión $version)."
    }

    /** One entity by id, or a search over entity ids and friendly names when [query] is given. */
    fun state(entityId: String?, query: String?): String {
        if (!entityId.isNullOrBlank()) {
            val id = entityId.trim().lowercase()
            if (!ENTITY_ID.matches(id)) throw HaException("Ese no parece un entity_id válido: $entityId")
            val o = JSONObject(request("GET", "/api/states/" + URLEncoder.encode(id, "UTF-8"), null))
            return describe(o)
        }
        val all = JSONArray(request("GET", "/api/states", null))
        val q = query.orEmpty().trim().lowercase()
        val hits = mutableListOf<String>()
        for (i in 0 until all.length()) {
            val o = all.getJSONObject(i)
            val id = o.optString("entity_id")
            val friendly = o.optJSONObject("attributes")?.optString("friendly_name").orEmpty()
            if (q.isEmpty() || q.split(Regex("\\s+")).all { it in id.lowercase() || it in friendly.lowercase() }) {
                hits += describe(o)
                if (hits.size >= 30) break
            }
        }
        if (hits.isEmpty()) return "No encontré entidades de Home Assistant que coincidan con \"$query\"."
        return hits.joinToString("\n")
    }

    /** Calls an allow-listed service. Returns the entities Home Assistant says changed. */
    fun callService(domain: String, service: String, entityId: String, dataJson: String?): String {
        val payload = servicePayload(domain, service, entityId, dataJson)
        val changed = JSONArray(request("POST", "/api/services/$domain/$service", payload.toString()))
        if (changed.length() == 0) return "Home Assistant aceptó $domain.$service para $entityId, sin cambios de estado reportados."
        val lines = (0 until minOf(changed.length(), 10)).map { describe(changed.getJSONObject(it)) }
        return "Listo, $domain.$service en $entityId. Ahora: " + lines.joinToString("; ")
    }

    private fun describe(o: JSONObject): String {
        val friendly = o.optJSONObject("attributes")?.optString("friendly_name").orEmpty()
        val unit = o.optJSONObject("attributes")?.optString("unit_of_measurement").orEmpty()
        val state = o.optString("state") + if (unit.isBlank()) "" else " $unit"
        return if (friendly.isBlank()) "${o.optString("entity_id")} = $state"
        else "${o.optString("entity_id")} ($friendly) = $state"
    }

    private fun request(method: String, path: String, body: String?): String {
        val url = base + path
        val (code, text) = try {
            transport?.invoke(method, url, token, body) ?: realTransport(method, url, token, body)
        } catch (e: SocketTimeoutException) {
            throw HaException("Home Assistant no respondió a tiempo. Revisa que esté encendido y que la dirección sea correcta.")
        } catch (e: ConnectException) {
            throw HaException("No pude conectar con Home Assistant en $base. Revisa la dirección y que el teléfono esté en la misma red o en Tailscale.")
        } catch (e: HaException) {
            throw e
        } catch (e: Exception) {
            throw HaException("No pude hablar con Home Assistant: ${e.message ?: "error de red"}")
        }
        return when (code) {
            in 200..299 -> text
            401, 403 -> throw HaException("Home Assistant rechazó el token (HTTP $code). Crea un token de larga duración nuevo y pégalo en Ajustes.")
            404 -> throw HaException("Home Assistant no encontró eso (HTTP 404). Revisa la dirección, la entidad o el servicio.")
            else -> throw HaException("Home Assistant respondió HTTP $code. ${text.take(160)}")
        }
    }

    private fun realTransport(method: String, url: String, token: String, body: String?): Pair<Int, String> {
        val uri = URI(url)
        return if (uri.scheme == "https") httpsTransport(method, url, token, body)
        else socketTransport(method, uri, token, body)
    }

    private fun httpsTransport(method: String, url: String, token: String, body: String?): Pair<Int, String> {
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .apply {
                if (method == "POST") post((body ?: "{}").toRequestBody("application/json".toMediaType()))
                else get()
            }.build()
        httpsClient.newCall(request).execute().use { response ->
            return response.code to (response.body?.string().orEmpty())
        }
    }

    /** Minimal HTTP/1.1 for private hosts only; [normalizeBase] has already rejected public HTTP. */
    private fun socketTransport(method: String, uri: URI, token: String, body: String?): Pair<Int, String> {
        val host = uri.host ?: throw HaException("La dirección de Home Assistant no tiene servidor válido.")
        val port = if (uri.port > 0) uri.port else 80
        val path = (uri.rawPath.ifBlank { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
        val payload = (body ?: "").toByteArray(Charsets.UTF_8)
        // A name like localhost or olimpo.local can resolve to IPv6 first while Home Assistant
        // listens on IPv4, so try every address until one connects. A Socket whose connect()
        // failed cannot be reused, so each attempt gets a fresh one.
        var socket: Socket? = null
        var lastError: Exception? = null
        for (address in InetAddress.getAllByName(host)) {
            val candidate = Socket()
            try {
                candidate.connect(InetSocketAddress(address, port), 5_000)
                socket = candidate
                lastError = null
                break
            } catch (e: Exception) {
                lastError = e
                runCatching { candidate.close() }
            }
        }
        if (socket == null) throw lastError ?: HaException("No pude conectar con Home Assistant en $host:$port.")
        socket.use { socket ->
            socket.soTimeout = 15_000
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: $host:$port\r\n")
                append("Authorization: Bearer $token\r\n")
                append("Accept: application/json\r\n")
                if (method == "POST") {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${payload.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply { write(head.toByteArray(Charsets.UTF_8)); write(payload); flush() }
            val raw = readHttpResponse(BufferedInputStream(socket.getInputStream()))
            return parseHttpResponse(raw)
        }
    }

    /**
     * Reads one HTTP response without waiting for the server to close: keep-alive servers
     * (and MockWebServer in tests) may hold the socket open after a complete response, so
     * reading to EOF would hang until the socket timeout despite having the full body.
     * Stops at Content-Length, at the terminal chunk, or at EOF when neither is given.
     */
    private fun readHttpResponse(input: BufferedInputStream): ByteArray {
        val raw = ByteArrayOutputStream()
        val headerEnd = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        var matched = 0
        while (matched < headerEnd.size) {
            val b = input.read()
            if (b < 0) return raw.toByteArray()
            raw.write(b)
            matched = if (b.toByte() == headerEnd[matched]) matched + 1
            else if (b.toByte() == headerEnd[0]) 1 else 0
            if (raw.size() > 65_536) throw HaException("Home Assistant respondió algo que no entiendo.")
        }
        val head = String(raw.toByteArray(), Charsets.ISO_8859_1)
        val headers = head.lineSequence().drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        fun readFully(count: Int) {
            var remaining = count
            val buffer = ByteArray(8192)
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) return
                raw.write(buffer, 0, read)
                remaining -= read
            }
        }
        fun readLine(): String? {
            val line = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (line.size() == 0) null else String(line.toByteArray(), Charsets.ISO_8859_1)
                raw.write(b)
                if (b == '\n'.code) return String(line.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
                line.write(b)
            }
        }
        when {
            headers["transfer-encoding"]?.contains("chunked", true) == true -> {
                while (true) {
                    val sizeLine = readLine() ?: break
                    val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                    if (size == 0) {
                        // Trailer headers end with an empty line.
                        while (true) {
                            val trailer = readLine()
                            if (trailer.isNullOrEmpty()) break
                        }
                        break
                    }
                    readFully(size)
                    readLine() // CRLF after the chunk data
                }
            }
            headers["content-length"]?.toIntOrNull() != null ->
                readFully(headers.getValue("content-length").toInt())
            else -> {
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    raw.write(buffer, 0, read)
                }
            }
        }
        return raw.toByteArray()
    }

    companion object {
        private val ENTITY_ID = Regex("[a-z0-9_]+\\.[a-z0-9_]+")
        private val httpsClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()

        /** Services Yuki may call, by domain. Anything else is refused before it reaches Home Assistant. */
        val ALLOWED_SERVICES: Map<String, Set<String>> = mapOf(
            "light" to setOf("turn_on", "turn_off", "toggle"),
            "switch" to setOf("turn_on", "turn_off", "toggle"),
            "input_boolean" to setOf("turn_on", "turn_off", "toggle"),
            "fan" to setOf("turn_on", "turn_off", "toggle", "set_percentage", "set_preset_mode"),
            "climate" to setOf("turn_on", "turn_off", "set_temperature", "set_hvac_mode", "set_fan_mode"),
            "media_player" to setOf(
                "turn_on", "turn_off", "media_play", "media_pause", "media_stop", "media_next_track",
                "media_previous_track", "volume_set", "volume_up", "volume_down", "volume_mute", "select_source",
            ),
            "cover" to setOf("open_cover", "close_cover", "stop_cover", "set_cover_position"),
            "lock" to setOf("lock", "unlock"),
            "scene" to setOf("turn_on"),
            "script" to setOf("turn_on"),
            "automation" to setOf("turn_on", "turn_off", "trigger"),
            "vacuum" to setOf("start", "pause", "stop", "return_to_base"),
            "humidifier" to setOf("turn_on", "turn_off", "set_humidity", "set_mode"),
            "water_heater" to setOf("turn_on", "turn_off", "set_temperature", "set_operation_mode"),
        )

        /** Actions that open the house or can do anything (scripts): they need Sebastián's spoken yes. */
        fun isRisky(domain: String, service: String): Boolean =
            (domain == "lock" && service == "unlock") ||
                (domain == "cover" && service in setOf("open_cover", "set_cover_position")) ||
                (domain == "script" && service == "turn_on")

        /** Validates domain/service/entity and builds the JSON body, without touching the network. */
        fun servicePayload(domain: String, service: String, entityId: String, dataJson: String?): JSONObject {
            val allowed = ALLOWED_SERVICES[domain]
                ?: throw HaException("Dominio no permitido para Yuki: $domain. Permitidos: ${ALLOWED_SERVICES.keys.sorted().joinToString(", ")}.")
            if (service !in allowed) {
                throw HaException("Servicio no permitido: $domain.$service. Permitidos: ${allowed.sorted().joinToString(", ")}.")
            }
            val id = entityId.trim().lowercase()
            if (!ENTITY_ID.matches(id)) throw HaException("Ese no parece un entity_id válido: $entityId")
            if (!id.startsWith("$domain.")) throw HaException("La entidad $id no pertenece al dominio $domain.")
            val payload = if (dataJson.isNullOrBlank()) JSONObject() else try {
                JSONObject(dataJson)
            } catch (e: Exception) {
                throw HaException("Los datos extra no son JSON válido: $dataJson")
            }
            payload.put("entity_id", id)
            return payload
        }

        /**
         * Normalizes what the user typed: adds a scheme when missing (HTTP for private hosts,
         * HTTPS otherwise), drops the trailing slash, and refuses public HTTP or embedded credentials.
         */
        fun normalizeBase(raw: String): String {
            var text = raw.trim()
            if (text.isEmpty()) throw HaException("Falta la dirección de Home Assistant, por ejemplo http://192.168.1.20:8123")
            if ("://" !in text) {
                val hostPart = text.substringBefore('/').substringBefore(':')
                text = (if (isPrivateHost(hostPart) && !hostPart.lowercase().endsWith(".ts.net")) "http://" else "https://") + text
            }
            val uri = try {
                URI(text)
            } catch (e: Exception) {
                throw HaException("La dirección de Home Assistant no es válida: $raw")
            }
            val host = uri.host?.lowercase()
                ?: throw HaException("La dirección de Home Assistant no tiene servidor válido: $raw")
            if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                throw HaException("La dirección debe ser solo servidor y puerto, sin usuario, contraseña ni parámetros.")
            }
            when (uri.scheme?.lowercase()) {
                "https" -> Unit
                "http" -> if (!isPrivateHost(host)) {
                    throw HaException("Por seguridad, HTTP solo se permite en red local o Tailscale. Para una dirección pública usa HTTPS.")
                }
                else -> throw HaException("La dirección debe empezar con http:// o https://")
            }
            val port = if (uri.port > 0) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val shownHost = if (host.contains(':')) "[$host]" else host
            return "${uri.scheme.lowercase()}://$shownHost$port$path"
        }

        /** LAN, loopback, Tailscale (100.64.0.0/10 and *.ts.net) and mDNS/internal names. */
        fun isPrivateHost(host: String): Boolean {
            val h = host.trim().lowercase().removeSurrounding("[", "]")
            if (h == "localhost" || h == "::1") return true
            if (h.endsWith(".local") || h.endsWith(".ts.net") || h.endsWith(".lan") ||
                h.endsWith(".home") || h.endsWith(".internal")
            ) return true
            if (h.contains(':')) return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
            val parts = h.split('.').map { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it == null || it !in 0..255 }) return false
            val (a, b) = parts[0]!! to parts[1]!!
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
                (a == 100 && b in 64..127) || (a == 169 && b == 254)
        }

        /** Splits a raw HTTP response into status code and body, decoding chunked transfer. */
        fun parseHttpResponse(raw: ByteArray): Pair<Int, String> {
            val text = String(raw, Charsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            if (split < 0) throw HaException("Home Assistant respondió algo que no entiendo.")
            val head = text.substring(0, split)
            val code = head.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull()
                ?: throw HaException("Home Assistant respondió algo que no entiendo.")
            val bodyBytes = raw.copyOfRange(split + 4, raw.size)
            val chunked = head.lineSequence().any {
                it.startsWith("transfer-encoding:", true) && it.contains("chunked", true)
            }
            val body = if (chunked) decodeChunked(bodyBytes) else bodyBytes
            return code to String(body, Charsets.UTF_8)
        }

        fun decodeChunked(raw: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var pos = 0
            while (pos < raw.size) {
                val lineEnd = indexOfCrlf(raw, pos)
                if (lineEnd < 0) break
                val size = String(raw, pos, lineEnd - pos, Charsets.ISO_8859_1)
                    .substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size == 0) break
                val start = lineEnd + 2
                val end = minOf(start + size, raw.size)
                out.write(raw, start, end - start)
                pos = end + 2
            }
            return out.toByteArray()
        }

        private fun indexOfCrlf(raw: ByteArray, from: Int): Int {
            for (i in from until raw.size - 1) if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) return i
            return -1
        }
    }
}
