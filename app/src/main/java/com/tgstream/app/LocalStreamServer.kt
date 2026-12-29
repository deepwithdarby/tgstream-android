package com.tgstream.app

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

class LocalStreamServer(private val tg: TgClientManager) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var port: Int = 0
        private set

    fun start() {
        if (serverSocket != null && serverSocket?.isClosed == false) return
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        Log.i(TAG, "LocalStreamServer started on 127.0.0.1:$port")

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    launch { handleClient(client) }
                } catch (_: Throwable) {
                    if (socket.isClosed) break
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        port = 0
    }

    fun buildStreamUrl(fileId: Int, fileName: String): String {
        if (port == 0) start()
        val encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$port/stream/$fileId/$encoded"
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                sock.tcpNoDelay = true

                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val method = parts[0].uppercase(Locale.US)
                val rawPath = parts[1]

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                // Expected path: /stream/<fileId>/<optionalFileName>
                val segments = rawPath.substringBefore('?').trimStart('/').split('/')
                if (segments.size < 2 || segments[0] != "stream") {
                    sendSimpleResponse(sock, "404 Not Found", "Invalid stream path")
                    return
                }

                val fileId = segments[1].toIntOrNull()
                if (fileId == null) {
                    sendSimpleResponse(sock, "400 Bad Request", "Invalid fileId")
                    return
                }

                val fileName = if (segments.size >= 3) {
                    URLDecoder.decode(segments[2], "UTF-8")
                } else {
                    "video.mp4"
                }

                val fileInfo = tg.getFileInfo(fileId)
                val totalSize = maxOf(fileInfo.size.toLong(), fileInfo.expectedSize.toLong())
                if (totalSize <= 0L) {
                    sendSimpleResponse(sock, "404 Not Found", "File size unavailable")
                    return
                }

                val mimeType = tg.guessMimeType(fileName).let {
                    if (it == "video/*") "application/octet-stream" else it
                }

                val range = parseRangeHeader(rangeHeader, totalSize)
                val start = range.first
                val end = range.second
                val contentLength = end - start + 1L
                val isPartial = rangeHeader != null

                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                val headerBuilder = StringBuilder().apply {
                    append("$statusLine\r\n")
                    append("Content-Type: $mimeType\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $contentLength\r\n")
                    if (isPartial) {
                        append("Content-Range: bytes $start-$end/$totalSize\r\n")
                    }
                    append("Connection: close\r\n")
                    append("\r\n")
                }
                out.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
                out.flush()

                if (method == "HEAD") return

                streamFileRange(fileId, start, end, totalSize, out)
            } catch (_: Throwable) {
                // Player closed connection during seek/stop — normal behavior
            }
        }
    }

    private suspend fun streamFileRange(
        fileId: Int,
        start: Long,
        end: Long,
        totalSize: Long,
        out: BufferedOutputStream
    ) {
        var currentOffset = start
        val buffer = ByteArray(64 * 1024)

        var lastRequestedOffset = -1L
        var lastRequestedPrefetch = -1L
        var cachedLocalPath = ""
        var raf: RandomAccessFile? = null

        try {
            while (currentOffset <= end) {
                // Check how many contiguous bytes TDLib already has starting at currentOffset
                var available = tg.getDownloadedPrefixSize(fileId, currentOffset)

                if (available <= 0L) {
                    val chunkLimit = minOf(CHUNK_SIZE, totalSize - currentOffset)
                    if (currentOffset != lastRequestedOffset) {
                        tg.requestDownloadRange(fileId, currentOffset, chunkLimit, priority = 32)
                        lastRequestedOffset = currentOffset
                    }

                    // Prefetch next chunk in background to smooth playback
                    val nextOffset = currentOffset + chunkLimit
                    if (nextOffset < totalSize && nextOffset != lastRequestedPrefetch) {
                        val nextLimit = minOf(CHUNK_SIZE, totalSize - nextOffset)
                        tg.requestDownloadRangeAsync(fileId, nextOffset, nextLimit, priority = 16)
                        lastRequestedPrefetch = nextOffset
                    }

                    // Wait for bytes to arrive from Telegram
                    var waitedMs = 0L
                    while (available <= 0L && waitedMs < MAX_WAIT_MS) {
                        delay(WAIT_INTERVAL_MS)
                        waitedMs += WAIT_INTERVAL_MS
                        available = tg.getDownloadedPrefixSize(fileId, currentOffset)
                        // Re-trigger download request occasionally if stalled
                        if (available <= 0L && waitedMs % 4000L == 0L) {
                            tg.requestDownloadRange(fileId, currentOffset, chunkLimit, priority = 32)
                        }
                    }

                    if (available <= 0L) {
                        Log.w(TAG, "Timed out waiting for bytes at offset $currentOffset for fileId=$fileId")
                        break
                    }
                } else {
                    // Proactively prefetch ahead while serving current contiguous data
                    val aheadOffset = currentOffset + available
                    if (aheadOffset < totalSize && aheadOffset != lastRequestedPrefetch && available < PREFETCH_THRESHOLD) {
                        val nextLimit = minOf(CHUNK_SIZE, totalSize - aheadOffset)
                        tg.requestDownloadRangeAsync(fileId, aheadOffset, nextLimit, priority = 16)
                        lastRequestedPrefetch = aheadOffset
                    }
                }

                // Ensure we have an open handle to TDLib's partial local file
                if (cachedLocalPath.isEmpty() || raf == null) {
                    val info = tg.getFileInfo(fileId)
                    val path = info.local?.path ?: ""
                    if (path.isEmpty()) {
                        delay(WAIT_INTERVAL_MS)
                        continue
                    }
                    cachedLocalPath = path
                    raf = RandomAccessFile(cachedLocalPath, "r")
                }

                val remainingInRequest = end - currentOffset + 1L
                val bytesToRead = minOf(available, remainingInRequest)
                var readSoFar = 0L

                raf.seek(currentOffset)
                while (readSoFar < bytesToRead) {
                    val toRead = minOf(buffer.size.toLong(), bytesToRead - readSoFar).toInt()
                    val read = raf.read(buffer, 0, toRead)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    readSoFar += read
                }
                out.flush()

                if (readSoFar == 0L) {
                    // File might still be flushing to disk
                    delay(WAIT_INTERVAL_MS)
                } else {
                    currentOffset += readSoFar
                }
            }
        } finally {
            try {
                raf?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun parseRangeHeader(header: String?, totalSize: Long): Pair<Long, Long> {
        if (header.isNullOrBlank() || !header.startsWith("bytes=", ignoreCase = true)) {
            return Pair(0L, totalSize - 1L)
        }
        val value = header.substringAfter('=').substringBefore(',').trim()
        val parts = value.split('-')
        val startStr = parts.getOrNull(0)?.trim().orEmpty()
        val endStr = parts.getOrNull(1)?.trim().orEmpty()

        return when {
            startStr.isEmpty() && endStr.isNotEmpty() -> {
                // Suffix range: bytes=-500
                val suffix = endStr.toLongOrNull() ?: totalSize
                val start = maxOf(0L, totalSize - suffix)
                Pair(start, totalSize - 1L)
            }
            else -> {
                val start = startStr.toLongOrNull()?.coerceIn(0L, totalSize - 1L) ?: 0L
                val end = endStr.toLongOrNull()?.coerceIn(start, totalSize - 1L) ?: (totalSize - 1L)
                Pair(start, end)
            }
        }
    }

    private fun sendSimpleResponse(socket: Socket, status: String, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val response = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        socket.getOutputStream().write(response)
        socket.getOutputStream().write(body)
        socket.getOutputStream().flush()
    }

    companion object {
        private const val TAG = "LocalStreamServer"
        private const val CHUNK_SIZE = 1024L * 1024L // 1 MB per fetch
        private const val PREFETCH_THRESHOLD = 2L * 1024L * 1024L // Prefetch when < 2 MB buffered
        private const val WAIT_INTERVAL_MS = 120L
        private const val MAX_WAIT_MS = 60_000L
    }
}
