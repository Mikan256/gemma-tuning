package com.mikan256.gemmachat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mikan256.gemmachat.ui.CharactersScreen
import com.mikan256.gemmachat.ui.ChatScreen
import com.mikan256.gemmachat.ui.ConnectionScreen
import com.mikan256.gemmachat.ui.GemmaChatTheme
import com.mikan256.gemmachat.ui.SessionsScreen
import com.mikan256.gemmachat.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GemmaChatTheme {
                GemmaChatApp()
            }
        }
    }
}

private const val SCREEN_CONNECT = "connect"
private const val SCREEN_SESSIONS = "sessions"
private const val SCREEN_CHAT = "chat"
private const val SCREEN_CHARACTERS = "characters"
private const val SCREEN_SETTINGS = "settings"

@androidx.compose.runtime.Composable
private fun GemmaChatApp() {
    val vm: AppViewModel = viewModel()
    var screen by rememberSaveable {
        mutableStateOf(if (vm.isConfigured) SCREEN_SESSIONS else SCREEN_CONNECT)
    }
    var selectedSessionId by rememberSaveable { mutableStateOf("") }

    BackHandler(
        enabled = screen != SCREEN_SESSIONS &&
            !(screen == SCREEN_CONNECT && !vm.isConfigured)
    ) {
        when (screen) {
            SCREEN_CHAT -> {
                if (vm.isGenerating) vm.stopGeneration()
                vm.refreshSessions()
                screen = SCREEN_SESSIONS
            }
            SCREEN_CHARACTERS, SCREEN_SETTINGS, SCREEN_CONNECT -> {
                vm.refreshSessions()
                screen = SCREEN_SESSIONS
            }
            else -> {
                screen = SCREEN_SESSIONS
            }
        }
    }

    when (screen) {
        SCREEN_CONNECT -> {
            ConnectionScreen(
                vm = vm,
                onConnected = {
                    screen = SCREEN_SESSIONS
                }
            )
        }

        SCREEN_SESSIONS -> {
            SessionsScreen(
                vm = vm,
                onOpenSession = { id ->
                    selectedSessionId = id
                    screen = SCREEN_CHAT
                },
                onOpenCharacters = {
                    screen = SCREEN_CHARACTERS
                },
                onOpenSettings = {
                    screen = SCREEN_SETTINGS
                },
                onOpenConnection = {
                    screen = SCREEN_CONNECT
                }
            )
        }

        SCREEN_CHAT -> {
            if (selectedSessionId.isBlank()) {
                LaunchedEffect(Unit) {
                    screen = SCREEN_SESSIONS
                }
            } else {
                ChatScreen(
                    vm = vm,
                    sessionId = selectedSessionId,
                    onBack = {
                        vm.refreshSessions()
                        screen = SCREEN_SESSIONS
                    }
                )
            }
        }

        SCREEN_CHARACTERS -> {
            CharactersScreen(
                vm = vm,
                onBack = {
                    vm.refreshSessions()
                    screen = SCREEN_SESSIONS
                }
            )
        }

        SCREEN_SETTINGS -> {
            SettingsScreen(
                vm = vm,
                onBack = {
                    vm.refreshSessions()
                    screen = SCREEN_SESSIONS
                }
            )
        }

        else -> {
            if (vm.isConfigured) {
                SessionsScreen(
                    vm = vm,
                    onOpenSession = { id ->
                        selectedSessionId = id
                        screen = SCREEN_CHAT
                    },
                    onOpenCharacters = { screen = SCREEN_CHARACTERS },
                    onOpenSettings = { screen = SCREEN_SETTINGS },
                    onOpenConnection = { screen = SCREEN_CONNECT }
                )
            } else {
                ConnectionScreen(vm = vm, onConnected = { screen = SCREEN_SESSIONS })
            }
        }
    }
}
