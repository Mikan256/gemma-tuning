package com.mikan256.gemmachat

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class Message(
    val id: String? = null,
    val role: String = "assistant",
    val content: String = "",
    val createdAt: String? = null,
    val tokens: Int? = null
)

data class Session(
    val id: String = "",
    val title: String = "",
    val characterId: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val messageCount: Int? = null,
    val messages: List<Message> = emptyList()
)

data class Character(
    val id: String = "",
    val name: String = "",
    val systemPrompt: String = "",
    val userPersona: String = "",
    val createdAt: String? = null,
    val updatedAt: String? = null
)

data class Settings(
    val temperature: Double = 0.7,
    val topP: Double = 0.95,
    val topK: Int = 40,
    val minP: Double = 0.0,
    val repeatPenalty: Double = 1.1,
    val presencePenalty: Double = 0.0,
    val maxTokens: Int = 2048
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("temperature", temperature)
        put("top_p", topP)
        put("top_k", topK)
        put("min_p", minP)
        put("repeat_penalty", repeatPenalty)
        put("presence_penalty", presencePenalty)
        put("max_tokens", maxTokens)
    }
}

data class Status(
    val mode: String = "chat",
    val model: String = "",
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val generating: Boolean = false,
    val contextLength: Int? = null,
    val contextTokens: Int? = null,
    val activeSessionId: String? = null
)

sealed interface ChatStreamEvent {
    data class Delta(val text: String) : ChatStreamEvent
    data class Status(val text: String) : ChatStreamEvent
    data class Done(val message: Message? = null, val session: Session? = null) : ChatStreamEvent
    data class Error(val message: String) : ChatStreamEvent
}

// ---------------------------------------------------------------------------
// JSON helpers (org.json based, no serialization/annotation processor needed)
// ---------------------------------------------------------------------------

internal fun parseJsonText(text: String?): Any? {
    if (text.isNullOrBlank()) return null
    val cleaned = text.trim().trimStart('\uFEFF')
    if (cleaned.isEmpty()) return null
    return try {
        if (cleaned.startsWith("[")) JSONArray(cleaned) else JSONObject(cleaned)
    } catch (_: Exception) {
        null
    }
}

private fun joinTextArray(arr: JSONArray): String? {
    val sb = StringBuilder()
    for (i in 0 until arr.length()) {
        when (val v = arr.opt(i)) {
            is String -> sb.append(v)
            is JSONObject -> {
                val t = jStr(v, "text", "content", "message", "value")
                if (!t.isNullOrEmpty()) sb.append(t)
            }
            is Number, is Boolean -> sb.append(v.toString())
            else -> {}
        }
    }
    return if (sb.isEmpty()) null else sb.toString()
}

internal fun jStr(obj: JSONObject?, vararg keys: String): String? {
    if (obj == null) return null
    for (k in keys) {
        if (!obj.has(k) || obj.isNull(k)) continue
        val v = obj.opt(k)
        val result: String? = when (v) {
            is String -> v
            is Number, is Boolean -> v.toString()
            is JSONArray -> joinTextArray(v)
            is JSONObject -> jStr(v, "content", "text", "message", "value", "id", "name") ?: v.toString()
            else -> null
        }
        if (result != null) return result
    }
    return null
}

internal fun jInt(obj: JSONObject?, vararg keys: String): Int? {
    if (obj == null) return null
    for (k in keys) {
        if (!obj.has(k) || obj.isNull(k)) continue
        when (val v = obj.opt(k)) {
            is Number -> return v.toInt()
            is String -> {
                v.trim().toIntOrNull()?.let { return it }
                v.trim().toDoubleOrNull()?.let { return it.toInt() }
            }
            else -> {}
        }
    }
    return null
}

internal fun jDouble(obj: JSONObject?, vararg keys: String): Double? {
    if (obj == null) return null
    for (k in keys) {
        if (!obj.has(k) || obj.isNull(k)) continue
        when (val v = obj.opt(k)) {
            is Number -> return v.toDouble()
            is String -> v.trim().toDoubleOrNull()?.let { return it }
            else -> {}
        }
    }
    return null
}

internal fun jBool(obj: JSONObject?, vararg keys: String): Boolean? {
    if (obj == null) return null
    for (k in keys) {
        if (!obj.has(k) || obj.isNull(k)) continue
        when (val v = obj.opt(k)) {
            is Boolean -> return v
            is Number -> return v.toInt() != 0
            is String -> {
                val s = v.trim().lowercase(Locale.ROOT)
                if (s == "true" || s == "1" || s == "yes" || s == "ok") return true
                if (s == "false" || s == "0" || s == "no") return false
            }
            else -> {}
        }
    }
    return null
}

/** Finds a nested object under one of [keys], unwrapping intermediate "data" objects. */
internal fun findObject(root: Any?, keys: List<String>): JSONObject? {
    var cur: Any? = root
    var depth = 0
    while (cur is JSONObject && depth < 4) {
        for (k in keys) {
            val v = cur.opt(k)
            if (v is JSONObject) return v
        }
        val data = cur.opt("data")
        if (data is JSONObject) {
            cur = data
            depth++
        } else {
            break
        }
    }
    return (cur as? JSONObject) ?: (root as? JSONObject)
}

internal fun findArray(root: Any?, keys: List<String>, depth: Int = 0): JSONArray? {
    if (root is JSONArray) return root
    if (root !is JSONObject || depth > 4) return null
    for (k in keys) {
        when (val v = root.opt(k)) {
            is JSONArray -> return v
            is JSONObject -> findArray(v, keys, depth + 1)?.let { return it }
            else -> {}
        }
    }
    val data = root.opt("data")
    if (data is JSONObject) return findArray(data, keys, depth + 1)
    return null
}

// ---------------------------------------------------------------------------
// Model parsers
// ---------------------------------------------------------------------------

private fun arrayObjects(arr: JSONArray): List<JSONObject> {
    val out = ArrayList<JSONObject>(arr.length())
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i)
        if (item != null) out.add(item)
    }
    return out
}

private fun normalizeRole(raw: String?): String {
    val r = raw?.trim()?.lowercase(Locale.ROOT) ?: return "assistant"
    return when {
        r == "user" || r == "human" -> "user"
        r == "system" -> "system"
        r == "assistant" || r == "model" || r == "ai" || r == "bot" || r == "gemma" -> "assistant"
        r.startsWith("assistant") -> "assistant"
        r.startsWith("user") -> "user"
        else -> r
    }
}

internal fun parseMessage(obj: JSONObject): Message {
    val role = normalizeRole(jStr(obj, "role", "sender", "author"))
    val content = jStr(obj, "content", "text", "message") ?: ""
    val id = jStr(obj, "id", "message_id", "messageId")
    val createdAt = jStr(obj, "created_at", "createdAt", "timestamp", "time")
    val tokens = jInt(obj, "tokens", "token_count", "tokenCount", "n_tokens")
    return Message(id = id, role = role, content = content, createdAt = createdAt, tokens = tokens)
}

internal fun parseMessagesArray(arr: JSONArray): List<Message> =
    arrayObjects(arr).map { parseMessage(it) }

private fun parseCharacterId(obj: JSONObject): String? {
    jStr(obj, "character_id", "characterId")?.let { if (it.isNotBlank()) return it }
    val ch = obj.optJSONObject("character")
    if (ch != null) {
        jStr(ch, "id", "character_id", "characterId")?.let { if (it.isNotBlank()) return it }
    }
    return null
}

internal fun parseSession(json: Any?): Session? {
    if (json == null) return null
    val obj = findObject(json, listOf("session")) ?: return null
    val id = jStr(obj, "id", "session_id", "sessionId", "uuid") ?: ""
    val title = jStr(obj, "title", "name", "summary") ?: ""
    val characterId = parseCharacterId(obj)
    val createdAt = jStr(obj, "created_at", "createdAt")
    val updatedAt = jStr(obj, "updated_at", "updatedAt")
    val messages = findArray(json, listOf("messages"))
        ?.let { parseMessagesArray(it) }
        ?: emptyList()
    val messageCount = jInt(obj, "message_count", "messageCount", "messages_count", "messagesCount")
        ?: messages.size.takeIf { messages.isNotEmpty() }
    return Session(
        id = id,
        title = title,
        characterId = characterId,
        createdAt = createdAt,
        updatedAt = updatedAt,
        messageCount = messageCount,
        messages = messages
    )
}

internal fun parseSessionResponse(text: String): Session? = parseSession(parseJsonText(text))

internal fun parseSessions(json: Any?): List<Session> {
    val arr = findArray(json, listOf("sessions", "items", "data")) ?: return emptyList()
    return arrayObjects(arr).mapNotNull { item ->
        parseSession(item)?.takeIf {
            it.id.isNotBlank() || it.title.isNotBlank() || it.messages.isNotEmpty()
        }
    }
}

internal fun parseSessionsResponse(text: String): List<Session> = parseSessions(parseJsonText(text))

internal fun parseCharacter(json: Any?): Character? {
    if (json == null) return null
    val obj = findObject(json, listOf("character")) ?: return null
    val id = jStr(obj, "id", "character_id", "characterId") ?: ""
    val name = jStr(obj, "name", "title") ?: ""
    val systemPrompt = jStr(obj, "system_prompt", "systemPrompt", "prompt", "system") ?: ""
    val userPersona = jStr(obj, "user_persona", "userPersona", "persona", "user") ?: ""
    val createdAt = jStr(obj, "created_at", "createdAt")
    val updatedAt = jStr(obj, "updated_at", "updatedAt")
    return Character(
        id = id,
        name = name,
        systemPrompt = systemPrompt,
        userPersona = userPersona,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

internal fun parseCharacterResponse(text: String): Character? = parseCharacter(parseJsonText(text))

internal fun parseCharacters(json: Any?): List<Character> {
    val arr = findArray(json, listOf("characters", "items", "data")) ?: return emptyList()
    return arrayObjects(arr).mapNotNull { parseCharacter(it) }
}

internal fun parseCharactersResponse(text: String): List<Character> = parseCharacters(parseJsonText(text))

private val SETTINGS_KEYS = listOf(
    "temperature", "temp", "top_p", "topP", "top_k", "topK",
    "min_p", "minP", "repeat_penalty", "repeatPenalty", "repeat",
    "presence_penalty", "presencePenalty", "presence",
    "max_tokens", "maxTokens", "n_predict"
)

internal fun parseSettingsOrNull(json: Any?): Settings? {
    val obj = findObject(json, listOf("settings")) ?: return null
    if (SETTINGS_KEYS.none { obj.has(it) }) return null
    val d = Settings()
    return Settings(
        temperature = jDouble(obj, "temperature", "temp") ?: d.temperature,
        topP = jDouble(obj, "top_p", "topP") ?: d.topP,
        topK = jInt(obj, "top_k", "topK") ?: d.topK,
        minP = jDouble(obj, "min_p", "minP") ?: d.minP,
        repeatPenalty = jDouble(obj, "repeat_penalty", "repeatPenalty", "repeat") ?: d.repeatPenalty,
        presencePenalty = jDouble(obj, "presence_penalty", "presencePenalty", "presence") ?: d.presencePenalty,
        maxTokens = jInt(obj, "max_tokens", "maxTokens", "n_predict") ?: d.maxTokens
    )
}

internal fun parseSettingsResponse(text: String): Settings? = parseSettingsOrNull(parseJsonText(text))

private val STATUS_KEYS = listOf(
    "mode", "chat_mode", "model", "loaded", "model_loaded", "ready",
    "busy", "generating", "is_generating", "context_length", "n_ctx",
    "context_tokens", "tokens_used", "active_session_id", "current_session_id"
)

internal fun parseStatusOrNull(json: Any?): Status? {
    val obj = findObject(json, listOf("status")) ?: return null
    if (STATUS_KEYS.none { obj.has(it) }) return null
    val busy = jBool(obj, "busy", "is_busy") ?: false
    val generating = jBool(obj, "generating", "is_generating", "streaming") ?: busy
    return Status(
        mode = jStr(obj, "mode", "chat_mode", "api_mode") ?: "chat",
        model = jStr(obj, "model", "model_name", "model_path") ?: "",
        loaded = jBool(obj, "loaded", "model_loaded", "is_loaded", "ready", "model_ready") ?: false,
        busy = busy || generating,
        generating = generating,
        contextLength = jInt(obj, "context_length", "contextLength", "n_ctx", "max_context", "context_size"),
        contextTokens = jInt(obj, "context_tokens", "contextTokens", "tokens_used", "used_tokens", "context_used", "prompt_tokens"),
        activeSessionId = jStr(obj, "active_session_id", "current_session_id", "streaming_session_id", "session_id")
    )
}

internal fun parseStatusResponse(text: String): Status? = parseStatusOrNull(parseJsonText(text))

internal fun parseTokenCount(text: String): Int {
    val root = parseJsonText(text) ?: return 0
    if (root is JSONArray) return root.length()
    val obj = findObject(root, listOf("result")) ?: return 0
    jInt(obj, "count", "token_count", "tokens_count", "n_tokens")?.let { return it }
    obj.optJSONArray("tokens")?.let { return it.length() }
    obj.optJSONArray("token_ids")?.let { return it.length() }
    return 0
}

/** Extracts a human readable error message from a JSON error payload / raw response body. */
internal fun parseErrorMessage(body: String?, code: Int): String {
    val fallback = if (!body.isNullOrBlank() && body.length <= 300) body.trim() else "HTTP $code エラー"
    if (body.isNullOrBlank()) return "HTTP $code エラー"
    val root = parseJsonText(body) ?: return fallback
    val obj = root as? JSONObject ?: return fallback
    when (val detail = obj.opt("detail")) {
        is String -> if (detail.isNotBlank()) return detail
        is JSONArray -> {
            val msgs = ArrayList<String>()
            for (i in 0 until detail.length()) {
                val d = detail.optJSONObject(i)
                if (d != null) jStr(d, "msg", "message", "detail")?.let { msgs.add(it) }
                else if (detail.opt(i) is String) msgs.add(detail.optString(i))
            }
            if (msgs.isNotEmpty()) return msgs.joinToString("; ")
        }
        else -> {}
    }
    when (val err = obj.opt("error")) {
        is String -> if (err.isNotBlank()) return err
        is JSONObject -> jStr(err, "message", "detail", "error")?.let { return it }
        else -> {}
    }
    jStr(obj, "message", "error_message", "msg", "error")?.let { if (it.isNotBlank()) return it }
    return fallback
}

// ---------------------------------------------------------------------------
// SSE event parsing
// ---------------------------------------------------------------------------

private fun extractDeltaText(obj: JSONObject): String? {
    val direct = jStr(obj, "delta", "content", "text", "token")
    if (direct != null) return direct
    val msg = obj.optJSONObject("message")
    if (msg != null) return jStr(msg, "content", "text")
    val response = obj.optJSONObject("response")
    if (response != null) return jStr(response, "content", "text")
    val choices = obj.optJSONArray("choices")
    if (choices != null && choices.length() > 0) {
        val c = choices.optJSONObject(0) ?: return null
        val delta = c.optJSONObject("delta")
        if (delta != null) {
            jStr(delta, "content", "text")?.let { return it }
        }
        val m = c.optJSONObject("message")
        if (m != null) {
            jStr(m, "content", "text")?.let { return it }
        }
        c.optString("text").takeIf { it.isNotEmpty() }?.let { return it }
    }
    return null
}

private fun parseDoneMessage(obj: JSONObject): Message? {
    val msgObj = obj.optJSONObject("message")
        ?: obj.optJSONObject("assistant_message")
        ?: obj.optJSONObject("response")
    if (msgObj != null) {
        val parsed = parseMessage(msgObj)
        if (parsed.content.isNotEmpty() || parsed.id != null) return parsed
    }
    val content = jStr(obj, "content", "text", "answer", "response")
    if (!content.isNullOrEmpty()) {
        return Message(
            id = jStr(obj, "message_id", "id", "messageId"),
            role = "assistant",
            content = content,
            createdAt = jStr(obj, "created_at", "createdAt"),
            tokens = jInt(obj, "tokens", "token_count", "tokenCount")
        )
    }
    val sessionObj = obj.optJSONObject("session")
    if (sessionObj != null) {
        val msgs = sessionObj.optJSONArray("messages")
        if (msgs != null && msgs.length() > 0) {
            val last = msgs.optJSONObject(msgs.length() - 1)
            if (last != null) return parseMessage(last)
        }
    }
    return null
}

internal fun parseStreamEvent(obj: JSONObject, eventName: String?): ChatStreamEvent {
    val type = (jStr(obj, "type", "event", "kind") ?: eventName ?: "").trim().lowercase(Locale.ROOT)
    val hasError = obj.has("error") && !obj.isNull("error")
    val hasDelta = obj.has("delta") && !obj.isNull("delta")
    val hasDone = obj.has("done") && jBool(obj, "done") == true
    val hasFinished = obj.has("finished") && jBool(obj, "finished") == true

    if (type in setOf("error", "failed", "fail", "exception")) {
        return ChatStreamEvent.Error(extractErrorFromPayload(obj))
    }
    if (hasError && type.isEmpty()) {
        return ChatStreamEvent.Error(extractErrorFromPayload(obj))
    }
    if (type in setOf("delta", "token", "chunk", "text", "message_delta", "content_delta")) {
        return ChatStreamEvent.Delta(extractDeltaText(obj) ?: "")
    }
    if (type in setOf("status", "info", "progress", "state", "heartbeat", "ping")) {
        val text = jStr(obj, "status", "message", "text", "detail", "content", "state") ?: ""
        return ChatStreamEvent.Status(text)
    }
    if (type in setOf("done", "end", "complete", "completed", "finish", "finished", "stop")) {
        val message = parseDoneMessage(obj)
        val session = obj.optJSONObject("session")?.let { parseSession(it) }
        return ChatStreamEvent.Done(message, session)
    }
    if (type in setOf("message", "full", "final")) {
        val message = parseDoneMessage(obj)
        if (message != null) return ChatStreamEvent.Done(message, obj.optJSONObject("session")?.let { parseSession(it) })
        return ChatStreamEvent.Delta(extractDeltaText(obj) ?: "")
    }

    // Type missing/unknown: infer from payload fields.
    if (hasError) return ChatStreamEvent.Error(extractErrorFromPayload(obj))
    if (hasDelta) return ChatStreamEvent.Delta(extractDeltaText(obj) ?: "")
    if (hasDone || hasFinished) {
        return ChatStreamEvent.Done(
            parseDoneMessage(obj),
            obj.optJSONObject("session")?.let { parseSession(it) }
        )
    }
    if (obj.has("choices")) {
        val choices = obj.optJSONArray("choices")
        if (choices != null && choices.length() > 0) {
            val c = choices.optJSONObject(0)
            if (c != null) {
                val delta = c.optJSONObject("delta")
                val content = delta?.let { jStr(it, "content", "text") }
                    ?: c.optJSONObject("message")?.let { jStr(it, "content", "text") }
                if (!content.isNullOrEmpty()) return ChatStreamEvent.Delta(content)
                val finish = jStr(c, "finish_reason")
                if (!finish.isNullOrEmpty()) return ChatStreamEvent.Done(null, null)
            }
        }
    }
    if (obj.has("status")) return ChatStreamEvent.Status(jStr(obj, "status", "message") ?: "")
    if (obj.has("content") || obj.has("text") || obj.has("token")) {
        val text = jStr(obj, "content", "text", "token") ?: ""
        if (obj.has("role")) {
            // A complete message without an explicit type.
            return ChatStreamEvent.Done(parseMessage(obj), null)
        }
        return ChatStreamEvent.Delta(text)
    }
    if (obj.has("role") && obj.has("content")) {
        return ChatStreamEvent.Done(parseMessage(obj), null)
    }
    val fallbackText = jStr(obj, "message", "detail", "text") ?: ""
    if (fallbackText.isNotEmpty()) return ChatStreamEvent.Status(fallbackText)
    return ChatStreamEvent.Status(type)
}

private fun extractErrorFromPayload(obj: JSONObject): String {
    when (val err = obj.opt("error")) {
        is String -> if (err.isNotBlank()) return err
        is JSONObject -> jStr(err, "message", "detail", "error", "msg")?.let { return it }
        is JSONArray -> {
            val msgs = ArrayList<String>()
            for (i in 0 until err.length()) {
                val e = err.opt(i)
                if (e is String) msgs.add(e)
                else if (e is JSONObject) jStr(e, "message", "detail", "msg")?.let { msgs.add(it) }
            }
            if (msgs.isNotEmpty()) return msgs.joinToString("; ")
        }
        else -> {}
    }
    jStr(obj, "message", "detail", "error_message", "msg")?.let { if (it.isNotBlank()) return it }
    return "生成中にエラーが発生しました"
}
