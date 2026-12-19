package com.mikan256.gemmachat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : Exception(message)

/**
 * Holds the currently active streaming OkHttp call so that the UI can cancel it
 * from another thread while [ApiClient.streamChat] is blocked reading SSE lines.
 */
class StreamCall {
    @Volatile
    var call: Call? = null

    @Volatile
    var cancelled: Boolean = false

    fun attach(newCall: Call) {
        call = newCall
        if (cancelled) {
            try {
                newCall.cancel()
            } catch (_: Throwable) {
            }
        }
    }

    fun cancel() {
        cancelled = true
        try {
            call?.cancel()
        } catch (_: Throwable) {
        }
    }
}

/**
 * Plain OkHttp client for the mobile API.
 *
 * All endpoints are centralised here. Path variants are tried on 404/405 so
 * small routing prefix differences (e.g. /api/... vs /...) are tolerated.
 */
class ApiClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // -----------------------------------------------------------------------
    // Low-level helpers
    // -----------------------------------------------------------------------

    private fun buildRequest(
        method: String,
        url: String,
        token: String,
        body: JSONObject?,
        accept: String
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", accept)
        if (token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
            builder.header("X-API-Token", token)
            builder.header("X-API-Key", token)
            builder.header("X-Auth-Token", token)
        }
        val m = method.uppercase(Locale.ROOT)
        val jsonBody = (body ?: JSONObject()).toString().toRequestBody(JSON_MEDIA)
        return when (m) {
            "GET" -> builder.get().build()
            "HEAD" -> builder.head().build()
            "DELETE" -> builder.delete().build()
            "POST" -> builder.post(jsonBody).build()
            "PUT" -> builder.put(jsonBody).build()
            "PATCH" -> builder.patch(jsonBody).build()
            else -> builder.method(m, jsonBody).build()
        }
    }

    private fun executeWithFallback(
        baseUrl: String,
        token: String,
        variants: List<Pair<String, String>>,
        body: JSONObject? = null,
        accept: String = "application/json"
    ): Response {
        var last: Response? = null
        for ((method, path) in variants) {
            val request = buildRequest(method, fullUrl(baseUrl, path), token, body, accept)
            val response = client.newCall(request).execute()
            if (response.code == 404 || response.code == 405) {
                last?.close()
                last = response
                continue
            }
            last?.close()
            return response
        }
        return last ?: throw IOException("リクエスト先がありません")
    }

    private suspend fun requestJson(
        baseUrl: String,
        token: String,
        variants: List<Pair<String, String>>,
        body: JSONObject? = null,
        accept: String = "application/json"
    ): String = withContext(Dispatchers.IO) {
        val response = executeWithFallback(normalizeBaseUrl(baseUrl), token, variants, body, accept)
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, parseErrorMessage(text, resp.code))
            }
            text
        }
    }

    // -----------------------------------------------------------------------
    // Health / status / mode
    // -----------------------------------------------------------------------

    suspend fun health(baseUrl: String, token: String): String {
        val text = requestJson(
            baseUrl, token,
            listOf(
                "GET" to "api/health",
                "GET" to "health",
                "GET" to "api/ping",
                "GET" to "ping"
            )
        )
        val obj = parseJsonText(text) as? JSONObject
        if (obj != null) {
            return jStr(obj, "message", "status", "service", "version") ?: "OK"
        }
        return text.trim().ifBlank { "OK" }
    }

    suspend fun getStatus(baseUrl: String, token: String): Status {
        val text = requestJson(
            baseUrl, token,
            listOf("GET" to "api/status", "GET" to "status")
        )
        return parseStatusOrNull(parseJsonText(text))
            ?: throw ApiException(0, "ステータス応答を解析できませんでした")
    }

    suspend fun switchMode(baseUrl: String, token: String, mode: String): Status? {
        val body = JSONObject()
            .put("mode", mode)
            .put("chat_mode", mode)
        val text = requestJson(
            baseUrl, token,
            listOf(
                "POST" to "api/mode",
                "POST" to "api/status/mode",
                "POST" to "api/switch_mode",
                "POST" to "mode"
            ),
            body
        )
        return parseStatusOrNull(parseJsonText(text))
    }

    // -----------------------------------------------------------------------
    // Sessions
    // -----------------------------------------------------------------------

    suspend fun getSessions(baseUrl: String, token: String): List<Session> {
        val text = requestJson(
            baseUrl, token,
            listOf("GET" to "api/sessions", "GET" to "sessions")
        )
        return parseSessionsResponse(text)
    }

    suspend fun createSession(
        baseUrl: String,
        token: String,
        title: String? = null,
        characterId: String? = null
    ): Session? {
        val body = JSONObject()
        if (!title.isNullOrBlank()) body.put("title", title)
        if (!characterId.isNullOrBlank()) body.put("character_id", characterId)
        val text = requestJson(
            baseUrl, token,
            listOf("POST" to "api/sessions", "POST" to "sessions"),
            body
        )
        return parseSessionResponse(text)
    }

    suspend fun getSession(baseUrl: String, token: String, sessionId: String): Session {
        val id = encodePath(sessionId)
        val text = requestJson(
            baseUrl, token,
            listOf(
                "GET" to "api/sessions/$id",
                "GET" to "sessions/$id"
            )
        )
        return parseSessionResponse(text)?.let { session ->
            if (session.id.isBlank()) session.copy(id = sessionId) else session
        } ?: throw ApiException(0, "セッション応答を解析できませんでした")
    }

    suspend fun patchSession(
        baseUrl: String,
        token: String,
        sessionId: String,
        title: String? = null,
        characterId: String? = null,
        clearCharacter: Boolean = false
    ): Session? {
        val body = JSONObject()
        if (title != null) body.put("title", title)
        if (clearCharacter) {
            body.put("character_id", JSONObject.NULL)
        } else if (characterId != null) {
            body.put("character_id", characterId)
        }
        val id = encodePath(sessionId)
        val text = requestJson(
            baseUrl, token,
            listOf(
                "PATCH" to "api/sessions/$id",
                "PUT" to "api/sessions/$id",
                "PATCH" to "sessions/$id",
                "PUT" to "sessions/$id"
            ),
            body
        )
        return parseSessionResponse(text)
    }

    suspend fun deleteSession(baseUrl: String, token: String, sessionId: String) {
        val id = encodePath(sessionId)
        requestJson(
            baseUrl, token,
            listOf(
                "DELETE" to "api/sessions/$id",
                "DELETE" to "sessions/$id"
            )
        )
    }

    /**
     * Keeps only the first [keep] messages of a session.
     */
    suspend fun truncate(baseUrl: String, token: String, sessionId: String, keep: Int) {
        val id = encodePath(sessionId)
        val body = JSONObject()
            .put("keep", keep)
            .put("count", keep)
            .put("to", keep)
            .put("length", keep)
        requestJson(
            baseUrl, token,
            listOf(
                "POST" to "api/sessions/$id/truncate",
                "POST" to "api/sessions/$id/truncate_messages",
                "POST" to "sessions/$id/truncate"
            ),
            body
        )
    }

    suspend fun cancel(baseUrl: String, token: String, sessionId: String?) {
        val variants = ArrayList<Pair<String, String>>()
        val body = JSONObject()
        if (!sessionId.isNullOrBlank()) {
            val id = encodePath(sessionId)
            variants.add("POST" to "api/sessions/$id/cancel")
            variants.add("POST" to "api/sessions/$id/stop")
            body.put("session_id", sessionId)
            body.put("sessionId", sessionId)
        }
        variants.add("POST" to "api/cancel")
        variants.add("POST" to "cancel")
        val response = withContext(Dispatchers.IO) {
            executeWithFallback(normalizeBaseUrl(baseUrl), token, variants, body)
        }
        response.use { resp ->
            if (!resp.isSuccessful) {
                val text = resp.body?.string().orEmpty()
                throw ApiException(resp.code, parseErrorMessage(text, resp.code))
            }
        }
    }

    // -----------------------------------------------------------------------
    // Characters
    // -----------------------------------------------------------------------

    suspend fun getCharacters(baseUrl: String, token: String): List<Character> {
        val text = requestJson(
            baseUrl, token,
            listOf("GET" to "api/characters", "GET" to "characters")
        )
        return parseCharactersResponse(text)
    }

    private fun characterBody(character: Character): JSONObject = JSONObject()
        .put("name", character.name)
        .put("system_prompt", character.systemPrompt)
        .put("user_persona", character.userPersona)

    suspend fun createCharacter(baseUrl: String, token: String, character: Character): Character? {
        val text = requestJson(
            baseUrl, token,
            listOf("POST" to "api/characters", "POST" to "characters"),
            characterBody(character)
        )
        return parseCharacterResponse(text)
    }

    suspend fun updateCharacter(baseUrl: String, token: String, character: Character): Character? {
        val id = encodePath(character.id)
        val text = requestJson(
            baseUrl, token,
            listOf(
                "PATCH" to "api/characters/$id",
                "PUT" to "api/characters/$id",
                "PATCH" to "characters/$id",
                "PUT" to "characters/$id"
            ),
            characterBody(character)
        )
        return parseCharacterResponse(text)
    }

    suspend fun deleteCharacter(baseUrl: String, token: String, characterId: String) {
        val id = encodePath(characterId)
        requestJson(
            baseUrl, token,
            listOf(
                "DELETE" to "api/characters/$id",
                "DELETE" to "characters/$id"
            )
        )
    }

    // -----------------------------------------------------------------------
    // Settings / tokenize
    // -----------------------------------------------------------------------

    suspend fun getSettings(baseUrl: String, token: String): Settings {
        val text = requestJson(
            baseUrl, token,
            listOf("GET" to "api/settings", "GET" to "settings")
        )
        return parseSettingsResponse(text) ?: Settings()
    }

    suspend fun updateSettings(baseUrl: String, token: String, settings: Settings): Settings {
        val text = requestJson(
            baseUrl, token,
            listOf(
                "PUT" to "api/settings",
                "PATCH" to "api/settings",
                "POST" to "api/settings",
                "PUT" to "settings",
                "PATCH" to "settings"
            ),
            settings.toJson()
        )
        return parseSettingsResponse(text) ?: settings
    }

    suspend fun tokenize(baseUrl: String, token: String, text: String): Int {
        val body = JSONObject()
            .put("text", text)
            .put("content", text)
        val response = requestJson(
            baseUrl, token,
            listOf("POST" to "api/tokenize", "POST" to "tokenize"),
            body
        )
        return parseTokenCount(response)
    }

    // -----------------------------------------------------------------------
    // Streaming chat (SSE over plain OkHttp)
    // -----------------------------------------------------------------------

    suspend fun streamChat(
        baseUrl: String,
        token: String,
        sessionId: String,
        content: String,
        regenerate: Boolean,
        streamCall: StreamCall? = null,
        onEvent: suspend (ChatStreamEvent) -> Unit
    ) = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(baseUrl)
        val encoded = encodePath(sessionId)
        val body = JSONObject()
            .put("content", content)
            .put("regenerate", regenerate)
        val variants = listOf(
            "POST" to "api/sessions/$encoded/chat",
            "POST" to "api/sessions/$encoded/stream",
            "POST" to "api/sessions/$encoded/messages",
            "POST" to "api/chat/$encoded",
            "POST" to "sessions/$encoded/chat"
        )

        var response: Response? = null
        var activeCall: Call? = null
        for ((method, path) in variants) {
            val call = client.newCall(buildRequest(method, fullUrl(base, path), token, body, "text/event-stream"))
            streamCall?.attach(call)
            activeCall = call
            val r = try {
                call.execute()
            } catch (e: IOException) {
                if (streamCall?.cancelled == true || call.isCanceled()) return@withContext
                onEvent(ChatStreamEvent.Error(e.message ?: "通信エラーが発生しました"))
                return@withContext
            }
            if (r.code == 404 || r.code == 405) {
                r.close()
                continue
            }
            response = r
            break
        }

        val resp = response
        if (resp == null) {
            onEvent(ChatStreamEvent.Error("チャット送信用の API が見つかりません"))
            return@withContext
        }

        try {
            if (!resp.isSuccessful) {
                val errText = resp.body?.string().orEmpty()
                onEvent(ChatStreamEvent.Error(parseErrorMessage(errText, resp.code)))
                return@withContext
            }
            val responseBody = resp.body
            if (responseBody == null) {
                onEvent(ChatStreamEvent.Error("レスポンスが空です"))
                return@withContext
            }
            val source = responseBody.source()
            val dataBuf = StringBuilder()
            var eventName: String? = null
            var shouldStop = false

            while (!shouldStop) {
                val line = try {
                    source.readUtf8Line() ?: break
                } catch (e: IOException) {
                    if (streamCall?.cancelled == true || activeCall?.isCanceled() == true) {
                        return@withContext
                    }
                    onEvent(ChatStreamEvent.Error(e.message ?: "ストリームの読み込みに失敗しました"))
                    return@withContext
                }
                if (streamCall?.cancelled == true) return@withContext
                val lineText = line.trimEnd('\r')

                if (lineText.isEmpty()) {
                    if (dataBuf.length > 0) {
                        val payload = dataBuf.toString().trim()
                        dataBuf.setLength(0)
                        if (payload.isNotEmpty()) {
                            if (emitStreamPayload(payload, eventName, onEvent)) shouldStop = true
                        }
                    }
                    eventName = null
                    continue
                }

                when {
                    lineText.startsWith("event:") -> {
                        eventName = lineText.removePrefix("event:").trim()
                    }

                    lineText.startsWith("data:") -> {
                        val payload = lineText.removePrefix("data:").trim()
                        if (payload.isEmpty()) continue
                        if (payload == "[DONE]") {
                            dataBuf.setLength(0)
                            onEvent(ChatStreamEvent.Done(null, null))
                            shouldStop = true
                            continue
                        }
                        val parsed = parseJsonText(payload)
                        if (parsed is JSONObject) {
                            if (dataBuf.length > 0) {
                                val prev = dataBuf.toString().trim()
                                dataBuf.setLength(0)
                                if (prev.isNotEmpty() && emitStreamPayload(prev, eventName, onEvent)) {
                                    shouldStop = true
                                    continue
                                }
                            }
                            val ev = parseStreamEvent(parsed, eventName)
                            eventName = null
                            onEvent(ev)
                            if (ev is ChatStreamEvent.Done || ev is ChatStreamEvent.Error) shouldStop = true
                        } else {
                            if (dataBuf.length > 0) dataBuf.append('\n')
                            dataBuf.append(payload)
                        }
                    }

                    lineText.startsWith(":") || lineText.startsWith("id:") || lineText.startsWith("retry:") -> {
                        // SSE comment or metadata; ignore.
                    }

                    lineText.startsWith("{") -> {
                        // Support NDJSON / non-SSE JSON line streams as a fallback.
                        val parsed = parseJsonText(lineText)
                        if (parsed is JSONObject) {
                            val ev = parseStreamEvent(parsed, eventName)
                            eventName = null
                            onEvent(ev)
                            if (ev is ChatStreamEvent.Done || ev is ChatStreamEvent.Error) shouldStop = true
                        }
                    }

                    else -> {
                        // Unknown SSE field / keep-alive; ignore.
                    }
                }
            }

            if (!shouldStop && dataBuf.length > 0) {
                val payload = dataBuf.toString().trim()
                dataBuf.setLength(0)
                if (payload.isNotEmpty()) emitStreamPayload(payload, eventName, onEvent)
            }
        } finally {
            try {
                resp.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun emitStreamPayload(
        payload: String,
        eventName: String?,
        onEvent: suspend (ChatStreamEvent) -> Unit
    ): Boolean {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed == "[DONE]") {
            onEvent(ChatStreamEvent.Done(null, null))
            return true
        }
        val parsed = parseJsonText(trimmed)
        if (parsed is JSONObject) {
            val ev = parseStreamEvent(parsed, eventName)
            onEvent(ev)
            return ev is ChatStreamEvent.Done || ev is ChatStreamEvent.Error
        }
        if (parsed is JSONArray) {
            for (i in 0 until parsed.length()) {
                val item = parsed.optJSONObject(i) ?: continue
                val ev = parseStreamEvent(item, eventName)
                onEvent(ev)
                if (ev is ChatStreamEvent.Done || ev is ChatStreamEvent.Error) return true
            }
            return false
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            onEvent(ChatStreamEvent.Error("ストリーム応答の解析に失敗しました"))
            return true
        }
        // Raw text chunk fallback for non-JSON streaming servers.
        onEvent(ChatStreamEvent.Delta(trimmed))
        return false
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun normalizeBaseUrl(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
                s = "http://$s"
            }
            return s.trimEnd('/')
        }

        private fun fullUrl(base: String, path: String): String = base + "/" + path.trimStart('/')

        private fun encodePath(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
