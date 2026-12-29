package com.tgstream.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.tgstream.app.ui.ChatsScreen
import com.tgstream.app.ui.LoginScreen
import com.tgstream.app.ui.PlayerScreen
import com.tgstream.app.ui.SetupScreen
import com.tgstream.app.ui.TgStreamTheme
import com.tgstream.app.ui.VideosScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app: TgStreamApp
        get() = application as TgStreamApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            TgStreamTheme {
                val scope = rememberCoroutineScope()
                val authState by app.tgClient.authState.collectAsState()
                val authError by app.tgClient.authError.collectAsState()

                var authBusy by remember { mutableStateOf(false) }

                var chats by remember { mutableStateOf<List<ChatItem>>(emptyList()) }
                var chatsLoading by remember { mutableStateOf(false) }
                var chatsError by remember { mutableStateOf<String?>(null) }

                var selectedChat by remember { mutableStateOf<ChatItem?>(null) }
                var videos by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
                var videosLoading by remember { mutableStateOf(false) }
                var videosCursor by remember { mutableLongStateOf(0L) }
                var videosError by remember { mutableStateOf<String?>(null) }

                var playingVideo by remember { mutableStateOf<VideoItem?>(null) }

                fun loadChats() {
                    scope.launch {
                        chatsLoading = true
                        chatsError = null
                        try {
                            chats = app.tgClient.loadChats(100)
                        } catch (e: Throwable) {
                            chatsError = e.message ?: "Failed to load chats"
                        } finally {
                            chatsLoading = false
                        }
                    }
                }

                fun loadVideos(chat: ChatItem, reset: Boolean) {
                    scope.launch {
                        videosLoading = true
                        videosError = null
                        try {
                            val fromId = if (reset) 0L else videosCursor
                            val (found, nextCursor) = app.tgClient.loadVideoMessages(
                                chatId = chat.id,
                                fromMessageId = fromId,
                                maxMessagesToScan = 200
                            )
                            videos = if (reset) found else (videos + found).distinctBy { it.messageId }
                            videosCursor = nextCursor
                        } catch (e: Throwable) {
                            videosError = e.message ?: "Failed to scan videos"
                        } finally {
                            videosLoading = false
                        }
                    }
                }

                when {
                    authState is AuthState.NeedsCredentials -> {
                        SetupScreen(
                            initialApiId = app.prefs.apiId.takeIf { it > 0 }?.toString() ?: "",
                            initialApiHash = app.prefs.apiHash,
                            errorMessage = authError,
                            onSave = { id, hash ->
                                app.tgClient.saveCredentialsAndStart(id, hash)
                            }
                        )
                    }

                    authState !is AuthState.Ready -> {
                        LoginScreen(
                            authState = authState,
                            errorMessage = authError,
                            isBusy = authBusy,
                            onSubmitPhone = { phone ->
                                scope.launch {
                                    authBusy = true
                                    try {
                                        app.tgClient.submitPhone(phone)
                                    } catch (_: Throwable) {
                                    } finally {
                                        authBusy = false
                                    }
                                }
                            },
                            onSubmitCode = { code ->
                                scope.launch {
                                    authBusy = true
                                    try {
                                        app.tgClient.submitCode(code)
                                    } catch (_: Throwable) {
                                    } finally {
                                        authBusy = false
                                    }
                                }
                            },
                            onSubmitPassword = { password ->
                                scope.launch {
                                    authBusy = true
                                    try {
                                        app.tgClient.submitPassword(password)
                                    } catch (_: Throwable) {
                                    } finally {
                                        authBusy = false
                                    }
                                }
                            },
                            onResetCredentials = {
                                app.prefs.clearCredentials()
                                app.tgClient.clearAuthError()
                                app.tgClient.startIfCredentialsPresent()
                            }
                        )
                    }

                    playingVideo != null -> {
                        val currentVideo = playingVideo!!
                        val streamUrl = remember(currentVideo.fileId) {
                            app.streamServer.buildStreamUrl(currentVideo.fileId, currentVideo.fileName)
                        }
                        BackHandler { playingVideo = null }
                        PlayerScreen(
                            video = currentVideo,
                            streamUrl = streamUrl,
                            onBack = { playingVideo = null },
                            onOpenExternal = { openInExternalPlayer(currentVideo, streamUrl) }
                        )
                    }

                    selectedChat != null -> {
                        val currentChat = selectedChat!!
                        BackHandler { selectedChat = null }
                        VideosScreen(
                            chat = currentChat,
                            videos = videos,
                            isLoading = videosLoading,
                            canLoadMore = videosCursor != 0L,
                            errorMessage = videosError,
                            onBack = { selectedChat = null },
                            onRefresh = { loadVideos(currentChat, reset = true) },
                            onLoadMore = { loadVideos(currentChat, reset = false) },
                            onPlayBuiltIn = { video -> playingVideo = video },
                            onOpenExternal = { video ->
                                val url = app.streamServer.buildStreamUrl(video.fileId, video.fileName)
                                openInExternalPlayer(video, url)
                            }
                        )
                    }

                    else -> {
                        // Trigger initial chat load once when entering ready state
                        remember {
                            loadChats()
                            true
                        }
                        ChatsScreen(
                            chats = chats,
                            isLoading = chatsLoading,
                            errorMessage = chatsError,
                            onRefresh = { loadChats() },
                            onChatClick = { chat ->
                                selectedChat = chat
                                videos = emptyList()
                                videosCursor = 0L
                                loadVideos(chat, reset = true)
                            },
                            onLogout = {
                                scope.launch {
                                    chats = emptyList()
                                    selectedChat = null
                                    playingVideo = null
                                    app.tgClient.logout()
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    private fun openInExternalPlayer(video: VideoItem, streamUrl: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(streamUrl), "video/*")
            putExtra("title", video.fileName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(Intent.createChooser(intent, "Open stream with..."))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "No external video player found. Install VLC or MX Player.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
