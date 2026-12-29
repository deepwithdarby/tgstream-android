package com.tgstream.app

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class TgClientManager(
    private val context: Context,
    private val prefs: PrefsManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var client: Client? = null
    private var myUserId: Long = 0L

    private val _authState = MutableStateFlow<AuthState>(
        if (prefs.hasCredentials()) AuthState.Initializing else AuthState.NeedsCredentials
    )
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _fileUpdates = MutableSharedFlow<TdApi.File>(extraBufferCapacity = 256)
    val fileUpdates: SharedFlow<TdApi.File> = _fileUpdates.asSharedFlow()

    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()

    fun startIfCredentialsPresent() {
        if (!prefs.hasCredentials()) {
            _authState.value = AuthState.NeedsCredentials
            return
        }
        if (client != null) return
        _authState.value = AuthState.Initializing
        createClient()
    }

    fun saveCredentialsAndStart(apiId: Int, apiHash: String) {
        prefs.apiId = apiId
        prefs.apiHash = apiHash.trim()
        _authError.value = null
        if (client != null) {
            sendTdlibParameters()
        } else {
            _authState.value = AuthState.Initializing
            createClient()
        }
    }

    fun clearAuthError() {
        _authError.value = null
    }

    private fun createClient() {
        try {
            Client.execute(TdApi.SetLogVerbosityLevel(1))
        } catch (_: Throwable) {
        }

        client = Client.create(
            { update -> handleUpdate(update) },
            null,
            null
        )
    }

    private fun handleUpdate(obj: TdApi.Object?) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> handleAuthorizationState(obj.authorizationState)
            is TdApi.UpdateFile -> _fileUpdates.tryEmit(obj.file)
        }
    }

    private fun handleAuthorizationState(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                if (prefs.hasCredentials()) {
                    sendTdlibParameters()
                } else {
                    _authState.value = AuthState.NeedsCredentials
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                _authState.value = AuthState.WaitingPhone
            }
            is TdApi.AuthorizationStateWaitCode -> {
                _authState.value = AuthState.WaitingCode
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                _authState.value = AuthState.WaitingPassword(state.passwordHint ?: "")
            }
            is TdApi.AuthorizationStateReady -> {
                _authError.value = null
                _authState.value = AuthState.Ready
                scope.launch {
                    try {
                        val me = send(TdApi.GetMe())
                        myUserId = me.id
                    } catch (_: Throwable) {
                    }
                }
            }
            is TdApi.AuthorizationStateClosed -> {
                client = null
                if (prefs.hasCredentials()) {
                    _authState.value = AuthState.Initializing
                    createClient()
                } else {
                    _authState.value = AuthState.NeedsCredentials
                }
            }
        }
    }

    private fun sendTdlibParameters() {
        val dbDir = File(context.filesDir, "tdlib_db").apply { mkdirs() }.absolutePath
        val filesDir = File(context.cacheDir, "tdlib_files").apply { mkdirs() }.absolutePath

        val params = TdApi.SetTdlibParameters().apply {
            useTestDc = false
            databaseDirectory = dbDir
            this.filesDirectory = filesDir
            databaseEncryptionKey = ByteArray(0)
            useFileDatabase = true
            useChatInfoDatabase = true
            useMessageDatabase = true
            useSecretChats = false
            apiId = prefs.apiId
            apiHash = prefs.apiHash
            systemLanguageCode = Locale.getDefault().language.ifBlank { "en" }
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            systemVersion = "Android ${Build.VERSION.RELEASE}"
            applicationVersion = "1.0.0"
        }

        scope.launch {
            try {
                send(params)
            } catch (e: Throwable) {
                _authError.value = e.message ?: "Failed to initialize TDLib"
                _authState.value = AuthState.Error(e.message ?: "Failed to initialize TDLib")
            }
        }
    }

    suspend fun <T : TdApi.Object> send(query: TdApi.Function<T>): T {
        val activeClient = client ?: throw IllegalStateException("TDLib client not initialized")
        return suspendCancellableCoroutine { cont ->
            activeClient.send(query) { result ->
                if (!cont.isActive) return@send
                if (result is TdApi.Error) {
                    cont.resumeWithException(RuntimeException("${result.code}: ${result.message}"))
                } else {
                    @Suppress("UNCHECKED_CAST")
                    cont.resume(result as T)
                }
            }
        }
    }

    suspend fun submitPhone(phone: String) {
        _authError.value = null
        try {
            send(TdApi.SetAuthenticationPhoneNumber(phone.trim(), null))
        } catch (e: Throwable) {
            _authError.value = e.message ?: "Invalid phone number"
            throw e
        }
    }

    suspend fun submitCode(code: String) {
        _authError.value = null
        try {
            send(TdApi.CheckAuthenticationCode(code.trim()))
        } catch (e: Throwable) {
            _authError.value = e.message ?: "Invalid OTP code"
            throw e
        }
    }

    suspend fun submitPassword(password: String) {
        _authError.value = null
        try {
            send(TdApi.CheckAuthenticationPassword(password))
        } catch (e: Throwable) {
            _authError.value = e.message ?: "Invalid 2FA password"
            throw e
        }
    }

    suspend fun logout() {
        try {
            send(TdApi.LogOut())
        } catch (_: Throwable) {
        }
    }

    suspend fun loadChats(limit: Int = 100): List<ChatItem> {
        try {
            send(TdApi.LoadChats(TdApi.ChatListMain(), limit))
        } catch (_: Throwable) {
            // Code 404 means all chats are already loaded
        }

        val chatsResult = send(TdApi.GetChats(TdApi.ChatListMain(), limit))
        val items = mutableListOf<ChatItem>()
        for (chatId in chatsResult.chatIds) {
            try {
                val chat = send(TdApi.GetChat(chatId))
                val isSaved = myUserId != 0L && chat.id == myUserId
                val title = if (isSaved) "Saved Messages" else chat.title.ifBlank { "Chat $chatId" }
                val preview = extractMessagePreview(chat.lastMessage)
                val isGroupOrChannel = chat.type is TdApi.ChatTypeSupergroup || chat.type is TdApi.ChatTypeBasicGroup
                items.add(
                    ChatItem(
                        id = chat.id,
                        title = title,
                        lastMessagePreview = preview,
                        isChannelOrGroup = isGroupOrChannel
                    )
                )
            } catch (_: Throwable) {
            }
        }
        return items
    }

    private fun extractMessagePreview(msg: TdApi.Message?): String {
        if (msg == null) return ""
        return when (val content = msg.content) {
            is TdApi.MessageVideo -> "Video: ${content.video.fileName.ifBlank { "video" }}"
            is TdApi.MessageDocument -> "File: ${content.document.fileName}"
            is TdApi.MessageText -> content.text.text.replace('\n', ' ').take(60)
            is TdApi.MessagePhoto -> "Photo"
            is TdApi.MessageAudio -> "Audio: ${content.audio.fileName}"
            else -> ""
        }
    }

    suspend fun loadVideoMessages(
        chatId: Long,
        fromMessageId: Long = 0L,
        maxMessagesToScan: Int = 200
    ): Pair<List<VideoItem>, Long> {
        val videos = mutableListOf<VideoItem>()
        var cursorId = fromMessageId
        var scanned = 0
        var reachedEnd = false

        while (scanned < maxMessagesToScan && !reachedEnd) {
            val batchSize = minOf(100, maxMessagesToScan - scanned)
            val history = send(TdApi.GetChatHistory(chatId, cursorId, 0, batchSize, false))
            val messages = history.messages
            if (messages.isNullOrEmpty()) {
                reachedEnd = true
                break
            }

            for (msg in messages) {
                cursorId = msg.id
                scanned++
                val item = extractVideoItem(chatId, msg)
                if (item != null) {
                    videos.add(item)
                }
            }

            if (messages.size < 1) {
                reachedEnd = true
            }
        }

        val nextCursor = if (reachedEnd) 0L else cursorId
        return Pair(videos, nextCursor)
    }

    private fun extractVideoItem(chatId: Long, msg: TdApi.Message): VideoItem? {
        return when (val content = msg.content) {
            is TdApi.MessageVideo -> {
                val video = content.video
                val file = video.video
                val size = maxOf(file.size.toLong(), file.expectedSize.toLong())
                val name = video.fileName.ifBlank { "video_${msg.id}.mp4" }
                val mime = video.mimeType.ifBlank { guessMimeType(name) }
                VideoItem(
                    messageId = msg.id,
                    chatId = chatId,
                    fileId = file.id,
                    fileName = name,
                    mimeType = mime,
                    fileSize = size,
                    durationSeconds = video.duration,
                    isDocument = false,
                    dateEpochSeconds = msg.date
                )
            }
            is TdApi.MessageDocument -> {
                val doc = content.document
                val name = doc.fileName
                val mime = doc.mimeType
                if (!isSupportedVideo(name, mime)) return null
                val file = doc.document
                val size = maxOf(file.size.toLong(), file.expectedSize.toLong())
                VideoItem(
                    messageId = msg.id,
                    chatId = chatId,
                    fileId = file.id,
                    fileName = name.ifBlank { "video_${msg.id}.mkv" },
                    mimeType = mime.ifBlank { guessMimeType(name) },
                    fileSize = size,
                    durationSeconds = 0,
                    isDocument = true,
                    dateEpochSeconds = msg.date
                )
            }
            else -> null
        }
    }

    private fun isSupportedVideo(fileName: String, mimeType: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext in SUPPORTED_EXTENSIONS) return true
        return mimeType.startsWith("video/", ignoreCase = true) ||
            mimeType.equals("application/x-matroska", ignoreCase = true)
    }

    fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            else -> "video/*"
        }
    }

    suspend fun getFileInfo(fileId: Int): TdApi.File = send(TdApi.GetFile(fileId))

    suspend fun getDownloadedPrefixSize(fileId: Int, offset: Long): Long {
        val res = send(TdApi.GetFileDownloadedPrefixSize(fileId, offset))
        return res.count.toLong()
    }

    suspend fun requestDownloadRange(
        fileId: Int,
        offset: Long,
        limit: Long,
        priority: Int = 32
    ): TdApi.File {
        return send(TdApi.DownloadFile(fileId, priority, offset, limit, false))
    }

    fun requestDownloadRangeAsync(
        fileId: Int,
        offset: Long,
        limit: Long,
        priority: Int = 16
    ) {
        scope.launch {
            try {
                send(TdApi.DownloadFile(fileId, priority, offset, limit, false))
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun cancelDownload(fileId: Int) {
        try {
            send(TdApi.CancelDownloadFile(fileId, false))
        } catch (_: Throwable) {
        }
    }

    companion object {
        private val SUPPORTED_EXTENSIONS = setOf("mkv", "mp4", "m4v", "webm", "mov", "avi", "ts", "flv")
    }
}
