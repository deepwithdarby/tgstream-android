package com.tgstream.app

import java.util.Locale

sealed class AuthState {
    data object NeedsCredentials : AuthState()
    data object Initializing : AuthState()
    data object WaitingPhone : AuthState()
    data object WaitingCode : AuthState()
    data class WaitingPassword(val hint: String = "") : AuthState()
    data object Ready : AuthState()
    data class Error(val message: String) : AuthState()
}

data class ChatItem(
    val id: Long,
    val title: String,
    val lastMessagePreview: String = "",
    val isChannelOrGroup: Boolean = false
)

data class VideoItem(
    val messageId: Long,
    val chatId: Long,
    val fileId: Int,
    val fileName: String,
    val mimeType: String,
    val fileSize: Long,
    val durationSeconds: Int = 0,
    val isDocument: Boolean = false,
    val dateEpochSeconds: Int = 0
) {
    val extension: String
        get() = fileName.substringAfterLast('.', "").uppercase(Locale.US).ifBlank {
            when {
                mimeType.contains("matroska", ignoreCase = true) -> "MKV"
                mimeType.contains("mp4", ignoreCase = true) -> "MP4"
                mimeType.contains("webm", ignoreCase = true) -> "WEBM"
                else -> "VIDEO"
            }
        }
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "Unknown size"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%d:%02d", m, s)
    }
}
