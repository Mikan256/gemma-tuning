@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.mikan256.gemmachat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.mikan256.gemmachat.AppViewModel
import com.mikan256.gemmachat.Character
import com.mikan256.gemmachat.Message
import com.mikan256.gemmachat.Session
import com.mikan256.gemmachat.Settings

// ---------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------

@Composable
private fun SnackbarEffect(vm: AppViewModel, hostState: SnackbarHostState) {
    val message = vm.errorMessage
    LaunchedEffect(message) {
        if (message != null) {
            hostState.showSnackbar(message)
            vm.clearError()
        }
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String = "削除",
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        }
    )
}

// ---------------------------------------------------------------------------
// Connection screen
// ---------------------------------------------------------------------------

@Composable
fun ConnectionScreen(vm: AppViewModel, onConnected: () -> Unit) {
    val hostState = remember { SnackbarHostState() }
    SnackbarEffect(vm, hostState)

    var url by rememberSaveable { mutableStateOf(vm.serverUrl) }
    var tokenInput by rememberSaveable { mutableStateOf(vm.token) }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Gemma Chat") }) },
        snackbarHost = { SnackbarHost(hostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("PC の Gemma サーバーに接続", style = MaterialTheme.typography.headlineSmall)
            Text(
                "PCの scripts/mobile-pair.sh のURL/トークンを入力",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("サーバーURL") },
                placeholder = { Text("http://192.168.x.x:8080") },
                singleLine = true,
                enabled = !vm.isConnecting,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                label = { Text("トークン") },
                singleLine = true,
                enabled = !vm.isConnecting,
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = { vm.connect(url, tokenInput) { onConnected() } },
                enabled = !vm.isConnecting && url.isNotBlank() && tokenInput.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (vm.isConnecting) "接続中..." else "接続する")
            }

            if (vm.isConnecting) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                )
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("接続状態", style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(vm.connectionStatus, style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (vm.isConfigured) {
                Text(
                    "保存済みの接続情報があります。URL/トークンを変更して再接続できます。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Sessions screen
// ---------------------------------------------------------------------------

@Composable
fun SessionsScreen(
    vm: AppViewModel,
    onOpenSession: (String) -> Unit,
    onOpenCharacters: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConnection: () -> Unit
) {
    val hostState = remember { SnackbarHostState() }
    SnackbarEffect(vm, hostState)

    LaunchedEffect(Unit) {
        vm.refreshStatus()
        vm.refreshSessions()
    }

    var renameTarget by remember { mutableStateOf<Session?>(null) }
    var deleteTarget by remember { mutableStateOf<Session?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("セッション") },
                actions = {
                    TextButton(onClick = onOpenCharacters) { Text("キャラクター") }
                    TextButton(onClick = onOpenSettings) { Text("設定") }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 8.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                )
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "接続: ${vm.connectionStatus}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenConnection) { Text("接続設定") }
                    }
                    val info = buildString {
                        append("モード: ${vm.status.mode}")
                        if (vm.status.model.isNotBlank()) append(" ・ モデル: ${vm.status.model}")
                        if (vm.status.busy || vm.status.generating) append(" ・ 生成中")
                    }
                    Text(
                        info,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        vm.createSession(title = "新しい会話") { id -> onOpenSession(id) }
                    },
                    enabled = !vm.isLoadingSessions,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("新規セッション")
                }
                OutlinedButton(onClick = { vm.refreshSessions() }) {
                    Text("更新")
                }
            }

            if (vm.isLoadingSessions) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            }

            if (vm.sessions.isEmpty() && !vm.isLoadingSessions) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "セッションがありません",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(vm.sessions) { session ->
                        SessionCard(
                            session = session,
                            onOpen = { onOpenSession(session.id) },
                            onRename = { renameTarget = session },
                            onDelete = { deleteTarget = session }
                        )
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        RenameSessionDialog(
            session = target,
            onDismiss = { renameTarget = null },
            onConfirm = { newTitle ->
                renameTarget = null
                vm.renameSession(target.id, newTitle)
            }
        )
    }

    deleteTarget?.let { target ->
        ConfirmDialog(
            title = "セッションを削除",
            message = "「${target.title.ifBlank { "無題" }}」を削除します。会話履歴も失われます。",
            onDismiss = { deleteTarget = null },
            onConfirm = {
                deleteTarget = null
                vm.deleteSession(target.id)
            }
        )
    }
}

@Composable
private fun SessionCard(
    session: Session,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onOpen() }
                ) {
                    Text(
                        session.title.ifBlank { "無題" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    val count = session.messageCount ?: session.messages.size
                    val meta = buildString {
                        append("$count メッセージ")
                        if (!session.updatedAt.isNullOrBlank()) append(" ・ ${session.updatedAt}")
                    }
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onOpen) { Text("開く") }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onRename) { Text("名前変更") }
                TextButton(onClick = onDelete) { Text("削除") }
            }
        }
    }
}

@Composable
private fun RenameSessionDialog(
    session: Session,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var title by remember(session.id) { mutableStateOf(session.title) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("セッション名を変更") },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("タイトル") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(title) },
                enabled = title.isNotBlank()
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        }
    )
}

// ---------------------------------------------------------------------------
// Chat screen
// ---------------------------------------------------------------------------

@Composable
fun ChatScreen(
    vm: AppViewModel,
    sessionId: String,
    onBack: () -> Unit
) {
    LaunchedEffect(sessionId) {
        vm.openSession(sessionId)
        vm.refreshCharacters()
        vm.refreshStatus()
    }

    val hostState = remember { SnackbarHostState() }
    SnackbarEffect(vm, hostState)

    val act = vm.currentSession
    val msgs = vm.messages
    val listState = rememberLazyListState()
    var input by rememberSaveable { mutableStateOf("") }
    var editDialog by remember { mutableStateOf(false) }
    var truncateDialog by remember { mutableStateOf(false) }

    val showStreaming = vm.isGenerating || vm.streamingText.isNotEmpty()
    val itemCount = msgs.size + if (showStreaming) 1 else 0
    LaunchedEffect(itemCount, vm.streamingText.length) {
        if (itemCount > 0) {
            listState.scrollToItem(itemCount - 1)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        act?.title?.ifBlank { "チャット" } ?: "チャット",
                        maxLines = 1
                    )
                },
                navigationIcon = {
                    TextButton(
                        onClick = {
                            if (vm.isGenerating) vm.stopGeneration()
                            onBack()
                        }
                    ) {
                        Text("戻る")
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            vm.refreshStatus()
                            vm.openSession(sessionId)
                        }
                    ) {
                        Text("再読込")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                val infoParts = ArrayList<String>()
                infoParts.add("モード: ${vm.status.mode}")
                if (vm.status.model.isNotBlank()) infoParts.add("モデル: ${vm.status.model}")
                if (vm.status.busy || vm.status.generating) infoParts.add("生成中")
                if (vm.status.contextTokens != null || vm.status.contextLength != null) {
                    infoParts.add(
                        "コンテキスト: ${vm.status.contextTokens ?: "-"}/${vm.status.contextLength ?: "-"}"
                    )
                }
                Text(
                    infoParts.joinToString(" ・ "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
                if (vm.isGenerating || vm.streamStatusText.isNotBlank()) {
                    Text(
                        vm.streamStatusText.ifBlank { "生成中..." },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(4.dp))
                CharacterSelector(vm, act?.characterId)
            }

            if (vm.isLoadingSession && msgs.isEmpty()) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (msgs.isEmpty() && !showStreaming && !vm.isLoadingSession) {
                    item {
                        Text(
                            "メッセージはまだありません",
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                items(msgs.size) { index ->
                    MessageBubble(msgs[index])
                }
                if (showStreaming) {
                    item {
                        StreamingBubble(
                            text = vm.streamingText,
                            isGenerating = vm.isGenerating
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { vm.regenerate() },
                    enabled = !vm.isGenerating && msgs.isNotEmpty()
                ) {
                    Text("再生成")
                }
                TextButton(
                    onClick = { vm.deleteLastTurn() },
                    enabled = !vm.isGenerating && msgs.isNotEmpty()
                ) {
                    Text("直前のターンを削除")
                }
                TextButton(
                    onClick = { editDialog = true },
                    enabled = !vm.isGenerating && msgs.any { it.role == "user" }
                ) {
                    Text("ユーザー発言を編集")
                }
                TextButton(
                    onClick = { truncateDialog = true },
                    enabled = !vm.isGenerating && msgs.isNotEmpty()
                ) {
                    Text("切り詰め")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("メッセージを入力") },
                    maxLines = 5,
                    enabled = !vm.isGenerating
                )
                Spacer(Modifier.width(8.dp))
                if (vm.isGenerating) {
                    Button(onClick = { vm.stopGeneration() }) {
                        Text("停止")
                    }
                } else {
                    Button(
                        onClick = {
                            val toSend = input
                            input = ""
                            vm.sendMessage(toSend)
                        },
                        enabled = input.isNotBlank()
                    ) {
                        Text("送信")
                    }
                }
            }
        }
    }

    if (editDialog) {
        val initial = msgs.lastOrNull { it.role == "user" }?.content ?: ""
        EditUserMessageDialog(
            initialText = initial,
            onDismiss = { editDialog = false },
            onConfirm = { newText ->
                editDialog = false
                vm.editLastUserMessage(newText)
            }
        )
    }

    if (truncateDialog) {
        TruncateDialog(
            maxCount = msgs.size,
            onDismiss = { truncateDialog = false },
            onConfirm = { keep ->
                truncateDialog = false
                vm.truncateTo(keep)
            }
        )
    }
}

@Composable
private fun CharacterSelector(vm: AppViewModel, selectedId: String?) {
    var expanded by remember { mutableStateOf(false) }
    val selected = vm.characters.firstOrNull { it.id == selectedId }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text("キャラクター: ${selected?.name?.ifBlank { "無名" } ?: "なし"}")
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text("なし（デフォルト）") },
                onClick = {
                    expanded = false
                    vm.updateSessionCharacter(null)
                }
            )
            vm.characters.forEach { ch ->
                DropdownMenuItem(
                    text = { Text(ch.name.ifBlank { "無名" }) },
                    onClick = {
                        expanded = false
                        vm.updateSessionCharacter(ch.id)
                    }
                )
            }
        }
    }
}

@Composable
private fun MessageBubble(message: Message) {
    val isUser = message.role == "user"
    val bg = if (isUser) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val fg = if (isUser) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(0.85f),
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
        ) {
            Text(
                if (isUser) "あなた" else "Gemma",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(2.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = bg
            ) {
                Text(
                    message.content.ifEmpty { "（空）" },
                    modifier = Modifier.padding(10.dp),
                    color = fg
                )
            }
        }
    }
}

@Composable
private fun StreamingBubble(text: String, isGenerating: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Column(modifier = Modifier.fillMaxWidth(0.85f)) {
            Text(
                "Gemma",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(2.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text.ifEmpty { if (isGenerating) "…" else "" },
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isGenerating) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun EditUserMessageDialog(
    initialText: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("最後のユーザー発言を編集") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "編集して送信すると、それ以降の会話は削除されて再生成されます。",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("内容") },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text) },
                enabled = text.isNotBlank()
            ) {
                Text("再送信")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        }
    )
}

@Composable
private fun TruncateDialog(
    maxCount: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var text by remember { mutableStateOf(maxCount.toString()) }
    val count = text.trim().toIntOrNull()
    val valid = count != null && count in 0..maxCount
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("履歴を切り詰め") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "先頭から何件のメッセージを残すか入力してください（0〜$maxCount）",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("残すメッセージ数") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (count != null) onConfirm(count) },
                enabled = valid
            ) {
                Text("切り詰め")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        }
    )
}

// ---------------------------------------------------------------------------
// Characters screen
// ---------------------------------------------------------------------------

@Composable
fun CharactersScreen(vm: AppViewModel, onBack: () -> Unit) {
    val hostState = remember { SnackbarHostState() }
    SnackbarEffect(vm, hostState)

    LaunchedEffect(Unit) {
        vm.refreshCharacters()
    }

    var showNew by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Character?>(null) }
    var deleteTarget by remember { mutableStateOf<Character?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("キャラクター") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("戻る") }
                },
                actions = {
                    TextButton(onClick = { showNew = true }) { Text("追加") }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState) }
    ) { padding ->
        if (vm.characters.isEmpty()) {
            Box(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "キャラクターがありません",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(vm.characters) { character ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                character.name.ifBlank { "無名" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "システムプロンプト: ${character.systemPrompt.ifBlank { "（未設定）" }}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3
                            )
                            Text(
                                "ユーザーペルソナ: ${character.userPersona.ifBlank { "（未設定）" }}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = { editing = character }) { Text("編集") }
                                TextButton(onClick = { deleteTarget = character }) { Text("削除") }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNew) {
        CharacterEditDialog(
            character = null,
            onDismiss = { showNew = false },
            onSave = { character ->
                showNew = false
                vm.saveCharacter(character)
            }
        )
    }

    editing?.let { target ->
        CharacterEditDialog(
            character = target,
            onDismiss = { editing = null },
            onSave = { character ->
                editing = null
                vm.saveCharacter(character)
            }
        )
    }

    deleteTarget?.let { target ->
        ConfirmDialog(
            title = "キャラクターを削除",
            message = "「${target.name.ifBlank { "無名" }}」を削除しますか？",
            onDismiss = { deleteTarget = null },
            onConfirm = {
                deleteTarget = null
                vm.deleteCharacter(target.id)
            }
        )
    }
}

@Composable
private fun CharacterEditDialog(
    character: Character?,
    onDismiss: () -> Unit,
    onSave: (Character) -> Unit
) {
    val key = character?.id ?: "__new__"
    var name by remember(key) { mutableStateOf(character?.name ?: "") }
    var systemPrompt by remember(key) { mutableStateOf(character?.systemPrompt ?: "") }
    var userPersona by remember(key) { mutableStateOf(character?.userPersona ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (character == null) "キャラクターを追加" else "キャラクターを編集")
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名前") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("システムプロンプト") },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = userPersona,
                    onValueChange = { userPersona = it },
                    label = { Text("ユーザーペルソナ") },
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        Character(
                            id = character?.id ?: "",
                            name = name,
                            systemPrompt = systemPrompt,
                            userPersona = userPersona,
                            createdAt = character?.createdAt,
                            updatedAt = character?.updatedAt
                        )
                    )
                },
                enabled = name.isNotBlank()
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        }
    )
}

// ---------------------------------------------------------------------------
// Settings screen
// ---------------------------------------------------------------------------

@Composable
fun SettingsScreen(vm: AppViewModel, onBack: () -> Unit) {
    val hostState = remember { SnackbarHostState() }
    SnackbarEffect(vm, hostState)

    LaunchedEffect(Unit) {
        vm.refreshStatus()
        vm.refreshSettings()
    }

    var url by rememberSaveable { mutableStateOf(vm.serverUrl) }
    var tokenInput by rememberSaveable { mutableStateOf(vm.token) }

    var temperature by remember(vm.settings) { mutableStateOf(vm.settings.temperature.toString()) }
    var topP by remember(vm.settings) { mutableStateOf(vm.settings.topP.toString()) }
    var topK by remember(vm.settings) { mutableStateOf(vm.settings.topK.toString()) }
    var minP by remember(vm.settings) { mutableStateOf(vm.settings.minP.toString()) }
    var repeatPenalty by remember(vm.settings) { mutableStateOf(vm.settings.repeatPenalty.toString()) }
    var presencePenalty by remember(vm.settings) { mutableStateOf(vm.settings.presencePenalty.toString()) }
    var maxTokens by remember(vm.settings) { mutableStateOf(vm.settings.maxTokens.toString()) }

    var notice by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("設定") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("戻る") }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (notice != null) {
                Text(
                    notice ?: "",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("接続設定", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("サーバーURL") },
                        singleLine = true,
                        enabled = !vm.isConnecting,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = { Text("トークン") },
                        singleLine = true,
                        enabled = !vm.isConnecting,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            notice = null
                            vm.connect(url, tokenInput) { notice = "接続しました" }
                        },
                        enabled = !vm.isConnecting && url.isNotBlank() && tokenInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (vm.isConnecting) "接続中..." else "接続をテスト / 保存")
                    }
                    Text(
                        "接続状態: ${vm.connectionStatus}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("サンプリング設定", style = MaterialTheme.typography.titleMedium)

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField(
                            label = "temperature",
                            value = temperature,
                            onValueChange = { temperature = it },
                            decimal = true,
                            modifier = Modifier.weight(1f)
                        )
                        NumberField(
                            label = "top_p",
                            value = topP,
                            onValueChange = { topP = it },
                            decimal = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField(
                            label = "top_k",
                            value = topK,
                            onValueChange = { topK = it },
                            decimal = false,
                            modifier = Modifier.weight(1f)
                        )
                        NumberField(
                            label = "min_p",
                            value = minP,
                            onValueChange = { minP = it },
                            decimal = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField(
                            label = "repeat_penalty",
                            value = repeatPenalty,
                            onValueChange = { repeatPenalty = it },
                            decimal = true,
                            modifier = Modifier.weight(1f)
                        )
                        NumberField(
                            label = "presence_penalty",
                            value = presencePenalty,
                            onValueChange = { presencePenalty = it },
                            decimal = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    NumberField(
                        label = "max_tokens",
                        value = maxTokens,
                        onValueChange = { maxTokens = it },
                        decimal = false,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            val t = temperature.trim().toDoubleOrNull()
                            val p = topP.trim().toDoubleOrNull()
                            val k = topK.trim().toIntOrNull()
                            val m = minP.trim().toDoubleOrNull()
                            val r = repeatPenalty.trim().toDoubleOrNull()
                            val pr = presencePenalty.trim().toDoubleOrNull()
                            val mt = maxTokens.trim().toIntOrNull()
                            if (t == null || p == null || k == null || m == null || r == null || pr == null || mt == null) {
                                vm.showError("サンプリング設定に不正な数値があります")
                            } else {
                                notice = null
                                val updated = Settings(
                                    temperature = t,
                                    topP = p,
                                    topK = k,
                                    minP = m,
                                    repeatPenalty = r,
                                    presencePenalty = pr,
                                    maxTokens = mt
                                )
                                vm.updateSettings(updated) {
                                    notice = "設定を保存しました"
                                }
                            }
                        },
                        enabled = vm.isConfigured,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("サンプリング設定を保存")
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("チャットモード", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "現在のモード: ${vm.status.mode}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val isChat = vm.status.mode.equals("chat", ignoreCase = true)
                        if (isChat) {
                            Button(
                                onClick = { vm.switchMode("chat") },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("chat")
                            }
                        } else {
                            OutlinedButton(
                                onClick = { vm.switchMode("chat") },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("chat")
                            }
                        }
                        val isDev = vm.status.mode.equals("dev", ignoreCase = true)
                        if (isDev) {
                            Button(
                                onClick = { vm.switchMode("dev") },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("dev")
                            }
                        } else {
                            OutlinedButton(
                                onClick = { vm.switchMode("dev") },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("dev")
                            }
                        }
                    }
                    Text(
                        "chat: 通常会話 / dev: 開発・検証向け",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("サーバーステータス", style = MaterialTheme.typography.titleMedium)
                    Text("モード: ${vm.status.mode}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "モデル: ${vm.status.model.ifBlank { "-" }}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "モデル読込: ${if (vm.status.loaded) "済み" else "未読込 / 不明"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "生成状態: ${if (vm.status.busy || vm.status.generating) "生成中" else "待機中"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (vm.status.contextTokens != null || vm.status.contextLength != null) {
                        Text(
                            "コンテキスト: ${vm.status.contextTokens ?: "-"} / ${vm.status.contextLength ?: "-"}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            vm.refreshStatus()
                            vm.refreshSettings()
                        }
                    ) {
                        Text("更新")
                    }
                }
            }
        }
    }
}

@Composable
private fun NumberField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    decimal: Boolean,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number
        ),
        modifier = modifier
    )
}
