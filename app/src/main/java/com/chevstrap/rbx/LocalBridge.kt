package com.chevstrap.rbx

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Tiny HTTP server that only listens on 127.0.0.1 (this phone).
 *
 * The Lua script placed in the executor's autoexec folder POSTs the current game to
 * /presence, which lets Chevstrap show the game name and icon without reading Roblox's
 * private log files (that would need root).
 */
class LocalBridge(
    private val onInfo: (Info) -> Unit
) {

    data class Info(
        val placeId: Long,
        val universeId: Long,
        val jobId: String,
        val name: String,
        val creator: String,
        val receivedAtMs: Long
    )

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var running = false

    @Synchronized
    fun start(): Boolean {
        if (running) {
            return true
        }

        return try {
            val socket = ServerSocket(
                PORT,
                BACKLOG,
                InetAddress.getByName("127.0.0.1")
            )

            server = socket
            running = true

            Thread({ acceptLoop(socket) }, "Chevstrap-LocalBridge").apply {
                isDaemon = true
                start()
            }

            App.logger.writeLine(LOG_TAG, "Listening on 127.0.0.1:$PORT")
            true
        } catch (e: Exception) {
            App.logger.writeLine(LOG_TAG, "Could not listen on 127.0.0.1:$PORT")
            App.logger.writeException(LOG_TAG, e)
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running && !socket.isClosed) {
            try {
                socket.accept().use { handle(it) }
            } catch (e: Exception) {
                if (running && !socket.isClosed) {
                    App.logger.writeException(LOG_TAG, e)
                }
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = SOCKET_TIMEOUT_MS

        val input = client.getInputStream()
        val output = client.getOutputStream()

        val header = readHeader(input)

        if (header == null) {
            respond(output, "400 Bad Request")
            return
        }

        val lines = header.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty()

        if (!requestLine.startsWith("POST /presence")) {
            respond(output, "404 Not Found")
            return
        }

        var length = 0

        for (line in lines.drop(1)) {
            val index = line.indexOf(':')

            if (
                index > 0 &&
                line.substring(0, index)
                    .trim()
                    .equals("content-length", ignoreCase = true)
            ) {
                length = line.substring(index + 1).trim().toIntOrNull() ?: 0
            }
        }

        if (length <= 0 || length > MAX_BODY) {
            respond(output, "400 Bad Request")
            return
        }

        val body = ByteArray(length)
        var read = 0

        while (read < length) {
            val count = input.read(body, read, length - read)

            if (count < 0) {
                break
            }

            read += count
        }

        if (read != length) {
            respond(output, "400 Bad Request")
            return
        }

        val accepted = parse(String(body, Charsets.UTF_8))

        respond(
            output,
            if (accepted) "200 OK" else "400 Bad Request"
        )
    }

    private fun readHeader(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var matched = 0

        while (buffer.size() < MAX_HEADER) {
            val value = input.read()

            if (value == -1) {
                return null
            }

            buffer.write(value)

            matched = when {
                value == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                value == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                value == '\r'.code -> 1
                else -> 0
            }

            if (matched == 4) {
                return buffer.toString(Charsets.ISO_8859_1.name())
            }
        }

        return null
    }

    private fun parse(text: String): Boolean {
        return try {
            val json = JSONObject(text)
            val placeId = json.optLong("placeId", 0L)

            if (placeId <= 0L) {
                false
            } else {
                onInfo(
                    Info(
                        placeId = placeId,
                        universeId = json.optLong("universeId", 0L),
                        jobId = json.optString("jobId", "").take(64),
                        name = json.optString("name", "").take(128),
                        creator = json.optString("creator", "").take(64),
                        receivedAtMs = System.currentTimeMillis()
                    )
                )

                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun respond(output: OutputStream, status: String) {
        val body = if (status.startsWith("200")) "ok" else "error"

        val text =
            "HTTP/1.1 $status\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${body.length}\r\n" +
                    "Connection: close\r\n\r\n" +
                    body

        runCatching {
            output.write(text.toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    companion object {
        const val PORT = 38475

        private const val LOG_TAG = "LocalBridge"
        private const val BACKLOG = 8
        private const val SOCKET_TIMEOUT_MS = 3_000
        private const val MAX_HEADER = 8_192
        private const val MAX_BODY = 8_192
    }
}
