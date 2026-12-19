package com.mikan256.gemmachat

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val store = SessionStore(application)
    private val api = ApiClient()

    // Connection ------------------------------------------------------------
    var serverUrl by mutableStateOf(store.serverUrl)
        private set
    var token by mutableStateOf(store.token)
        private set
    var isConfigured by mutableStateOf(serverUrl.isNotBlank() && token.isNotBlank())
        private set
    var isConnecting by mutableStateOf(false)
        private set
    var connectionStatus by mutableStateOf(if (isConfigured) "接続済み" else "未接続")
        private set

    var errorMessage by mutableStateOf<String?>(null)
        private set

    // Server state ----------------------------------------------------------
    var status by mutableStateOf(Status())
        private set
    var settings by mutableStateOf(Settings())
        private set
    var characters by mutableStateOf<List<Character>>(emptyList())
        private set

    // Sessions --------------------------------------------------------------
    var sessions by mutableStateOf<List<Session>>(emptyList())
        private set
    var isLoadingSessions by mutableStateOf(false)
        private set

    var currentSessionId by mutableStateOf<String?>(null)
        private set
    var currentSession by mutableStateOf<Session?>(null)
        private set
    var isLoadingSession by mutableStateOf(false)
        private set
    val messages: List<Message>
        get() = currentSession?.messages ?: emptyList()

    // Streaming -------------------------------------------------------------
    var streamingText by mutableStateOf("")
        private set
    var streamStatusText by mutableStateOf("")
        private set
    var isGenerating by mutableStateOf(false)
        private set

    private var streamCall: StreamCall = StreamCall()
    private var streamJob: Job? = null
    private var streamSeq = 0
    private var openJob: Job? = null

    // -----------------------------------------------------------------------
    // Error helpers
    // -----------------------------------------------------------------------

    fun clearError() {
        errorMessage = null
    }

    fun showError(message: String) {
        errorMessage = message
    }

    private fun reportError(e: Throwable) {
        errorMessage = when (e) {
            is ApiException -> e.message ?: "API エラー (HTTP ${e.code})"
            is IOException -> "サーバーに接続できません: ${e.message ?: "ネットワークエラー"}"
            else -> e.message ?: "エラーが発生しました"
        }
    }

    // -----------------------------------------------------------------------
    // Connection / initial loads
    // -----------------------------------------------------------------------

    fun connect(url: String, inputToken: String, onSuccess: () -> Unit = {}) {
        if (isConnecting) return
        val normalized = ApiClient.normalizeBaseUrl(url)
        val tk = inputToken.trim()
        if (normalized.isBlank() || tk.isBlank()) {
            errorMessage = "サーバーURLとトークンを入力してください"
            return
        }
        if (isGenerating) stopGeneration()
        isConnecting = true
        connectionStatus = "接続中..."
        errorMessage = null
        viewModelScope.launch {
            try {
                val healthMsg = api.health(normalized, tk)
                store.save(normalized, tk)
                serverUrl = normalized
                token = tk
                isConfigured = true
                connectionStatus = if (healthMsg.isNotBlank()) {
                    "接続済み (${healthMsg.take(60)})"
                } else {
                    "接続済み"
                }
                isConnecting = false
                onSuccess()
                refreshStatus()
                refreshSettings()
                refreshCharacters()
                refreshSessions()
            } catch (e: CancellationException) {
                isConnecting = false
                throw e
            } catch (e: Exception) {
                isConnecting = false
                connectionStatus = if (isConfigured) "接続済み" else "未接続"
                reportError(e)
            }
        }
    }

    fun refreshStatus() {
        if (!isConfigured) return
        viewModelScope.launch {
            try {
                status = api.getStatus(serverUrl, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun refreshSettings() {
        if (!isConfigured) return
        viewModelScope.launch {
            try {
                settings = api.getSettings(serverUrl, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun refreshCharacters() {
        if (!isConfigured) return
        viewModelScope.launch {
            try {
                characters = api.getCharacters(serverUrl, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Sessions
    // -----------------------------------------------------------------------

    fun refreshSessions() {
        if (!isConfigured) return
        isLoadingSessions = true
        viewModelScope.launch {
            try {
                sessions = api.getSessions(serverUrl, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            } finally {
                isLoadingSessions = false
            }
        }
    }

    fun openSession(id: String) {
        if (id.isBlank()) return
        if (isGenerating) stopGeneration()
        currentSessionId = id
        streamSeq++
        streamingText = ""
        streamStatusText = ""
        errorMessage = null

        val placeholder = sessions.firstOrNull { it.id == id }
        currentSession = placeholder?.copy(messages = emptyList())
            ?: Session(id = id, title = "チャット")
        isLoadingSession = true

        openJob?.cancel()
        openJob = viewModelScope.launch {
            try {
                val fresh = api.getSession(serverUrl, token, id)
                if (currentSessionId == id) {
                    val base = currentSession
                    currentSession = fresh.copy(
                        id = fresh.id.ifBlank { id },
                        title = fresh.title.ifBlank { base?.title ?: "" },
                        characterId = if (fresh.characterId != null) fresh.characterId else base?.characterId,
                        messageCount = fresh.messageCount ?: fresh.messages.size,
                        messages = fresh.messages
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            } finally {
                if (currentSessionId == id) isLoadingSession = false
            }
        }
    }

    fun createSession(
        title: String? = null,
        characterId: String? = null,
        onCreated: (String) -> Unit = {}
    ) {
        if (!isConfigured) {
            showError("先にサーバーに接続してください")
            return
        }
        viewModelScope.launch {
            try {
                val beforeIds = sessions.map { it.id }.toSet()
                val created = api.createSession(serverUrl, token, title, characterId)
                val list = api.getSessions(serverUrl, token)
                sessions = list
                val newId = created?.id?.takeIf { it.isNotBlank() }
                    ?: sessions.firstOrNull { it.id !in beforeIds }?.id
                    ?: sessions.firstOrNull()?.id
                    ?: ""
                if (newId.isNotBlank()) {
                    onCreated(newId)
                } else {
                    showError("セッションを作成できませんでした")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun renameSession(id: String, title: String) {
        val newTitle = title.trim()
        if (newTitle.isEmpty()) {
            showError("タイトルを入力してください")
            return
        }
        viewModelScope.launch {
            try {
                val updated = api.patchSession(serverUrl, token, id, title = newTitle)
                val resolvedTitle = updated?.title?.takeIf { it.isNotBlank() } ?: newTitle
                sessions = sessions.map {
                    if (it.id == id) it.copy(title = resolvedTitle) else it
                }
                if (currentSessionId == id) {
                    currentSession = currentSession?.copy(title = resolvedTitle)
                }
                runCatching { sessions = api.getSessions(serverUrl, token) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun deleteSession(id: String) {
        viewModelScope.launch {
            try {
                api.deleteSession(serverUrl, token, id)
                if (currentSessionId == id) {
                    if (isGenerating) stopGeneration()
                    currentSessionId = null
                    currentSession = null
                }
                sessions = sessions.filterNot { it.id == id }
                runCatching { sessions = api.getSessions(serverUrl, token) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun updateSessionCharacter(characterId: String?) {
        val sid = currentSessionId ?: return
        viewModelScope.launch {
            try {
                val updated = api.patchSession(
                    serverUrl, token, sid,
                    clearCharacter = characterId == null,
                    characterId = characterId
                )
                val resolved = updated?.characterId ?: characterId
                if (currentSessionId == sid) {
                    currentSession = currentSession?.copy(characterId = resolved)
                }
                sessions = sessions.map {
                    if (it.id == sid) it.copy(characterId = resolved) else it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Chat / streaming
    // -----------------------------------------------------------------------

    fun sendMessage(text: String) {
        val content = text.trim()
        if (content.isEmpty() || isGenerating) return
        val sid = currentSessionId ?: currentSession?.id
        if (sid.isNullOrBlank()) {
            showError("セッションが選択されていません")
            return
        }
        startStream(sid, content, regenerate = false)
    }

    fun regenerate() {
        if (isGenerating) return
        val sid = currentSessionId ?: currentSession?.id ?: return
        if (messages.isEmpty()) {
            showError("再生成するメッセージがありません")
            return
        }
        startStream(sid, content = "", regenerate = true)
    }

    private fun startStream(sessionId: String, content: String, regenerate: Boolean) {
        if (!isConfigured) {
            showError("先にサーバーに接続してください")
            return
        }
        if (isGenerating) return
        val seq = ++streamSeq
        streamJob?.cancel()
        streamCall = StreamCall()
        val call = streamCall
        isGenerating = true
        streamingText = ""
        streamStatusText = ""
        errorMessage = null

        if (regenerate) {
            val msgs = messages
            if (msgs.lastOrNull()?.role == "assistant") {
                currentSession = (currentSession ?: Session(id = sessionId)).copy(messages = msgs.dropLast(1))
            }
        } else {
            val msgs = messages
            val optimistic = msgs + Message(role = "user", content = content)
            currentSession = (currentSession ?: Session(id = sessionId)).copy(
                messages = optimistic,
                messageCount = optimistic.size
            )
        }

        streamJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                api.streamChat(serverUrl, token, sessionId, content, regenerate, call) { event ->
                    withContext(Dispatchers.Main.immediate) {
                        if (seq == streamSeq) {
                            handleStreamEvent(seq, sessionId, event)
                        }
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (seq == streamSeq && isGenerating) {
                        // Stream ended without an explicit done event.
                        finalizeStream(seq, sessionId, null, null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    if (seq == streamSeq) {
                        streamSeq++
                        isGenerating = false
                        streamingText = ""
                        streamStatusText = ""
                        streamJob = null
                        reportError(e)
                    }
                }
            }
        }
    }

    private fun handleStreamEvent(seq: Int, sessionId: String, event: ChatStreamEvent) {
        if (seq != streamSeq) return
        when (event) {
            is ChatStreamEvent.Delta -> {
                streamingText += event.text
            }
            is ChatStreamEvent.Status -> {
                streamStatusText = event.text
            }
            is ChatStreamEvent.Done -> {
                finalizeStream(seq, sessionId, event.message, event.session)
            }
            is ChatStreamEvent.Error -> {
                streamSeq++
                streamCall.cancel()
                isGenerating = false
                streamingText = ""
                streamStatusText = ""
                streamJob = null
                showError(event.message)
            }
        }
    }

    private fun finalizeStream(
        seq: Int,
        sessionId: String,
        finalMessage: Message?,
        finalSession: Session?
    ) {
        if (seq != streamSeq) return
        isGenerating = false
        streamJob = null
        val partial = streamingText
        streamingText = ""
        streamStatusText = ""

        if (currentSessionId == sessionId) {
            if (finalSession != null && finalSession.messages.isNotEmpty()) {
                currentSession = applyFresh(currentSession, finalSession, sessionId)
            } else {
                val finalText = finalMessage?.content?.takeIf { it.isNotEmpty() } ?: partial
                if (finalText.isNotEmpty()) {
                    val msgs = currentSession?.messages ?: messages
                    val last = msgs.lastOrNull()
                    if (last == null || last.role != "assistant" || last.content != finalText) {
                        currentSession = (currentSession ?: Session(id = sessionId)).copy(
                            messages = msgs + Message(
                                id = finalMessage?.id,
                                role = "assistant",
                                content = finalText,
                                tokens = finalMessage?.tokens
                            )
                        )
                    }
                }
            }
        }

        // Reload canonical session state after generation completes.
        if (currentSessionId == sessionId) {
            viewModelScope.launch {
                try {
                    val fresh = api.getSession(serverUrl, token, sessionId)
                    if (currentSessionId == sessionId) {
                        val existing = currentSession
                        if (fresh.messages.isNotEmpty()) {
                            currentSession = applyFresh(existing, fresh, sessionId)
                        } else if (existing == null) {
                            currentSession = fresh.copy(id = fresh.id.ifBlank { sessionId })
                        } else if (fresh.title.isNotBlank()) {
                            currentSession = existing.copy(
                                id = fresh.id.ifBlank { sessionId },
                                title = fresh.title
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep optimistic messages if reload fails.
                }
            }
        }
        if (isConfigured) {
            viewModelScope.launch {
                try {
                    sessions = api.getSessions(serverUrl, token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            viewModelScope.launch {
                try {
                    status = api.getStatus(serverUrl, token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stopGeneration() {
        val sid = currentSessionId ?: currentSession?.id
        val jobActive = streamJob?.isActive == true
        if (!isGenerating && !jobActive) {
            streamingText = ""
            streamStatusText = ""
            return
        }
        streamSeq++
        streamCall.cancel()
        streamJob?.cancel()
        streamJob = null
        isGenerating = false
        val partial = streamingText.trim()
        streamingText = ""
        streamStatusText = ""

        if (sid != null && partial.isNotEmpty() && currentSessionId == sid) {
            val msgs = messages
            val last = msgs.lastOrNull()
            if (last == null || last.role != "assistant" || last.content != partial) {
                currentSession = currentSession?.copy(
                    messages = msgs + Message(role = "assistant", content = partial)
                )
            }
        }

        if (sid != null && isConfigured) {
            viewModelScope.launch {
                try {
                    runCatching { api.cancel(serverUrl, token, sid) }
                    if (currentSessionId == sid) {
                        try {
                            val fresh = api.getSession(serverUrl, token, sid)
                            if (currentSessionId == sid) {
                                val existing = currentSession
                                if (fresh.messages.isNotEmpty()) {
                                    currentSession = applyFresh(existing, fresh, sid)
                                } else if (existing != null && fresh.title.isNotBlank()) {
                                    currentSession = existing.copy(title = fresh.title)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                    runCatching { sessions = api.getSessions(serverUrl, token) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    fun truncateTo(keep: Int) {
        if (isGenerating) return
        val sid = currentSessionId ?: currentSession?.id ?: return
        val msgs = messages
        val target = keep.coerceIn(0, msgs.size)
        if (target == msgs.size) return
        viewModelScope.launch {
            try {
                api.truncate(serverUrl, token, sid, target)
                if (currentSessionId == sid) {
                    val prefix = msgs.take(target)
                    currentSession = (currentSession ?: Session(id = sid)).copy(
                        messages = prefix,
                        messageCount = target
                    )
                    val fresh = try {
                        api.getSession(serverUrl, token, sid)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (fresh != null && currentSessionId == sid) {
                        val existing = currentSession
                        if (fresh.messages.isNotEmpty() || target == 0) {
                            currentSession = fresh.copy(
                                id = fresh.id.ifBlank { sid },
                                title = fresh.title.ifBlank { existing?.title ?: "" },
                                characterId = if (fresh.characterId != null) fresh.characterId else existing?.characterId,
                                messageCount = fresh.messageCount ?: fresh.messages.size,
                                messages = fresh.messages
                            )
                        }
                    }
                }
                runCatching { sessions = api.getSessions(serverUrl, token) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun deleteLastTurn() {
        if (isGenerating) return
        val msgs = messages
        val lastUserIndex = msgs.indexOfLast { it.role == "user" }
        if (lastUserIndex < 0) {
            showError("削除できるターンがありません")
            return
        }
        truncateTo(lastUserIndex)
    }

    fun editLastUserMessage(newContent: String) {
        if (isGenerating) return
        val text = newContent.trim()
        if (text.isEmpty()) {
            showError("内容を入力してください")
            return
        }
        val sid = currentSessionId ?: currentSession?.id ?: return
        val msgs = messages
        val lastUserIndex = msgs.indexOfLast { it.role == "user" }
        if (lastUserIndex < 0) {
            showError("編集できるユーザー発言がありません")
            return
        }
        errorMessage = null
        viewModelScope.launch {
            try {
                api.truncate(serverUrl, token, sid, lastUserIndex)
                if (currentSessionId == sid) {
                    val prefix = msgs.take(lastUserIndex)
                    currentSession = (currentSession ?: Session(id = sid)).copy(
                        messages = prefix,
                        messageCount = prefix.size
                    )
                    streamingText = ""
                    startStream(sid, text, regenerate = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    private fun applyFresh(existing: Session?, fresh: Session, fallbackId: String): Session {
        return fresh.copy(
            id = fresh.id.ifBlank { existing?.id?.takeIf { it.isNotBlank() } ?: fallbackId },
            title = fresh.title.ifBlank { existing?.title ?: "" },
            characterId = if (fresh.characterId != null) fresh.characterId else existing?.characterId,
            messageCount = fresh.messageCount ?: fresh.messages.size,
            messages = fresh.messages
        )
    }

    // -----------------------------------------------------------------------
    // Characters / settings / mode
    // -----------------------------------------------------------------------

    fun saveCharacter(character: Character, onSaved: () -> Unit = {}) {
        if (!isConfigured) {
            showError("先にサーバーに接続してください")
            return
        }
        val name = character.name.trim()
        if (name.isEmpty()) {
            showError("キャラクター名を入力してください")
            return
        }
        val clean = character.copy(
            name = name,
            systemPrompt = character.systemPrompt.trim(),
            userPersona = character.userPersona.trim()
        )
        viewModelScope.launch {
            try {
                if (clean.id.isBlank()) {
                    api.createCharacter(serverUrl, token, clean)
                } else {
                    api.updateCharacter(serverUrl, token, clean)
                }
                characters = api.getCharacters(serverUrl, token)
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun deleteCharacter(id: String) {
        viewModelScope.launch {
            try {
                api.deleteCharacter(serverUrl, token, id)
                characters = api.getCharacters(serverUrl, token)
                runCatching { sessions = api.getSessions(serverUrl, token) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun updateSettings(newSettings: Settings, onSaved: () -> Unit = {}) {
        if (!isConfigured) {
            showError("先にサーバーに接続してください")
            return
        }
        errorMessage = null
        viewModelScope.launch {
            try {
                settings = api.updateSettings(serverUrl, token, newSettings)
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    fun switchMode(mode: String) {
        if (!isConfigured) {
            showError("先にサーバーに接続してください")
            return
        }
        errorMessage = null
        viewModelScope.launch {
            try {
                val returned = api.switchMode(serverUrl, token, mode)
                val latest = try {
                    api.getStatus(serverUrl, token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                status = latest ?: if (returned != null) {
                    status.copy(
                        mode = returned.mode,
                        model = returned.model.ifBlank { status.model },
                        loaded = returned.loaded,
                        busy = returned.busy,
                        generating = returned.generating,
                        contextLength = returned.contextLength ?: status.contextLength,
                        contextTokens = returned.contextTokens ?: status.contextTokens,
                        activeSessionId = returned.activeSessionId ?: status.activeSessionId
                    )
                } else {
                    status
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    override fun onCleared() {
        streamSeq++
        streamJob?.cancel()
        streamCall.cancel()
        openJob?.cancel()
        super.onCleared()
    }
}
