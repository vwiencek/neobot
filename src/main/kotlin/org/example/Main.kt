package org.example

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import org.example.matrix.TrixnityMatrixClient
import java.io.File

private val logger = KotlinLogging.logger {}

/**
 * Demo entry point: logs a bot into a Matrix homeserver (via the Trixnity SDK) and replies "pong"
 * to any "ping" message.
 *
 * Configuration is read from environment variables (with fallbacks):
 * ```
 *   MATRIX_HOMESERVER  base URL, e.g. https://matrix.org
 *   MATRIX_USER        bot username (localpart or full @user:server)
 *   MATRIX_PASSWORD    bot password
 *   MATRIX_ROOM        room id/alias to join on startup
 * ```
 *
 * Run with: `./gradlew run`
 */
fun main() = runBlocking {
    val homeserver = env("MATRIX_HOMESERVER", "https://matrix.org")
    val user = env("MATRIX_USER", "@alfred357:matrix.org")
    val password = env("MATRIX_PASSWORD", "GI7wek9e&&")
    val room = env("MATRIX_ROOM", "#ghidra-main:matrix.org")

    val client = connect(homeserver, user, password)

    if (room.isNotBlank()) {
        val joined = client.joinRoom(room)
        logger.info { "Joined room ${joined.full}" }
    }

    client.onTextMessage { msg ->
        logger.info { "[${msg.roomId.full}] ${msg.sender.full}: ${msg.body}" }
        if (msg.body.trim().equals("ping", ignoreCase = true)) {
            client.sendText(msg.roomId, "pong")
        }
    }

    // Download and save any incoming image, file, audio or video attachment.
    val saveAttachment: suspend (org.example.matrix.TrixnityFileMessage) -> Unit = { att ->
        logger.info { "${att.kind} from ${att.sender.full}: ${att.fileName} (${att.mimeType}, ${att.size} bytes)" }
        val bytes = client.downloadFile(att)
        val file = File("media/"+att.fileName)
        file.writeBytes(bytes)
        logger.info { "Saved ${bytes.size} bytes to ${file.absolutePath}" }
    }
    client.onImageMessage(saveAttachment)
    client.onFileMessage(saveAttachment)
    client.onAudioMessage(saveAttachment)
    client.onVideoMessage(saveAttachment)

    client.sendDirectText("@4mn3s14:matrix.org", "Hello!")
    client.sendDirectText("@4mn3s14:matrix.org", "Hello!2")
    client.sendDirectText("@4mn3s14:matrix.org", "Hello3!")

    logger.info { "Listening for messages. Press Ctrl+C to stop." }
    client.sync()
}

/**
 * Reuses a saved session when possible (so we don't create a new device every run and hit the
 * homeserver's device limit), otherwise logs in and persists the new session.
 */
private suspend fun connect(homeserver: String, user: String, password: String): TrixnityMatrixClient {
    SessionStore.load()?.takeIf { it.homeserver == homeserver }?.let { saved ->
        TrixnityMatrixClient.connectWithToken(homeserver, saved.accessToken)?.let { client ->
            logger.info { "Reusing saved session." }
            return client
        }
        logger.warn { "Saved session is no longer valid — logging in again." }
    }

    val client = TrixnityMatrixClient.login(homeserver, user, password)
    SessionStore.save(StoredSession(homeserver, client.userId.full, client.deviceId, client.accessToken))
    logger.info { "Connected as ${client.userId.full} (device ${client.deviceId})" }
    return client
}

private fun env(key: String, fallback: String): String =
    System.getenv(key)?.takeIf { it.isNotBlank() } ?: fallback
