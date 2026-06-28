package org.example.matrix

import io.ktor.http.Url
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.awaitCancellation
import kotlinx.io.readByteArray
import net.folivo.trixnity.clientserverapi.client.MatrixAuthProvider
import net.folivo.trixnity.clientserverapi.client.MatrixClientServerApiClient
import net.folivo.trixnity.clientserverapi.client.MatrixClientServerApiClientImpl
import net.folivo.trixnity.clientserverapi.client.classicInMemory
import net.folivo.trixnity.clientserverapi.client.getAccountData
import net.folivo.trixnity.clientserverapi.model.authentication.IdentifierType
import net.folivo.trixnity.clientserverapi.model.rooms.CreateRoom
import net.folivo.trixnity.core.subscribeContent
import net.folivo.trixnity.core.model.EventId
import net.folivo.trixnity.core.model.RoomAliasId
import net.folivo.trixnity.core.model.RoomId
import net.folivo.trixnity.core.model.UserId
import net.folivo.trixnity.core.model.events.ClientEvent
import net.folivo.trixnity.core.model.events.m.DirectEventContent
import net.folivo.trixnity.core.model.events.m.room.RoomMessageEventContent
import java.util.concurrent.ConcurrentHashMap

/**
 * An incoming text message delivered to a [TrixnityMatrixClient] handler.
 */
data class TrixnityTextMessage(val roomId: RoomId, val sender: UserId, val body: String, val eventId: EventId)

/** The kind of file-based message: image (`m.image`), file (`m.file`), audio (`m.audio`) or video (`m.video`). */
enum class TrixnityFileKind { IMAGE, FILE, AUDIO, VIDEO }

/**
 * An incoming file-based message — an image, generic file, audio or video, distinguished by [kind].
 *
 * @param fileName the attachment's filename/caption
 * @param mxcUrl   the `mxc://` URI of the content, used to download it via [TrixnityMatrixClient.downloadMedia].
 *                 `null` when it came from an encrypted room (the data is then in an `EncryptedFile`,
 *                 which this low-level client does not decrypt).
 * @param mimeType the content type (e.g. `image/png`, `audio/ogg`), if the sender provided it
 * @param size     the size in bytes, if the sender provided it
 */
data class TrixnityFileMessage(
    val kind: TrixnityFileKind,
    val roomId: RoomId,
    val sender: UserId,
    val fileName: String,
    val mxcUrl: String?,
    val mimeType: String?,
    val size: Long?,
    val eventId: EventId,
)

/**
 * A Matrix bot client built on the [Trixnity](https://trixnity.connect2x.de) Kotlin SDK, using its
 * lower-level Client-Server API client ([MatrixClientServerApiClient]). This replaces the previous
 * hand-rolled Java HTTP client: Trixnity owns the transport (Ktor), JSON (de)serialization of the
 * full Matrix event model, the `/sync` loop and retry/backoff.
 *
 * All network methods are `suspend` functions — call them from a coroutine (e.g. `runBlocking`).
 *
 * Typical usage:
 * ```
 * val client = TrixnityMatrixClient.login("https://matrix.org", "mybot", "secret")
 * client.onTextMessage { msg ->
 *     if (msg.body.trim().equals("ping", ignoreCase = true)) client.sendText(msg.roomId, "pong")
 * }
 * client.sync() // suspends, polling for new events until stopped
 * ```
 */
class TrixnityMatrixClient private constructor(
    private val api: MatrixClientServerApiClient,
    val userId: UserId,
    val deviceId: String,
    /** The access token backing this session — persist it to reuse the session without re-logging in. */
    val accessToken: String,
) {

    /** Caches the DM room used per target user so repeat messages reuse the same room. */
    private val directRooms = ConcurrentHashMap<UserId, RoomId>()

    companion object {
        /**
         * Logs in with username/password and returns a ready-to-use authenticated client.
         *
         * @param homeserverUrl base URL, e.g. `https://matrix.org`
         * @param user          localpart or full user id
         * @param password      account password
         */
        suspend fun login(homeserverUrl: String, user: String, password: String): TrixnityMatrixClient {
            val unauthenticated = MatrixClientServerApiClientImpl(baseUrl = Url(homeserverUrl))
            val response = unauthenticated.authentication.login(
                identifier = IdentifierType.User(user),
                password = password,
                initialDeviceDisplayName = "matrix-java-bot",
            ).getOrThrow()

            return authenticatedClient(homeserverUrl, response.accessToken, response.userId, response.deviceId)
        }

        /**
         * Connects using a previously saved [accessToken] instead of logging in, avoiding a new
         * device/session on every run (matrix.org enforces a hard device limit). The token is
         * validated with `/whoami`; returns `null` if it is no longer valid (e.g. the session was
         * signed out), so callers can fall back to [login].
         */
        suspend fun connectWithToken(homeserverUrl: String, accessToken: String): TrixnityMatrixClient? {
            val api = MatrixClientServerApiClientImpl(
                baseUrl = Url(homeserverUrl),
                authProvider = MatrixAuthProvider.classicInMemory(accessToken),
            )
            val whoami = api.authentication.whoAmI().getOrNull() ?: return null
            val deviceId = whoami.deviceId ?: return null
            return TrixnityMatrixClient(api, whoami.userId, deviceId, accessToken)
        }

        private fun authenticatedClient(
            homeserverUrl: String,
            accessToken: String,
            userId: UserId,
            deviceId: String,
        ): TrixnityMatrixClient {
            val api = MatrixClientServerApiClientImpl(
                baseUrl = Url(homeserverUrl),
                authProvider = MatrixAuthProvider.classicInMemory(accessToken),
            )
            return TrixnityMatrixClient(api, userId, deviceId, accessToken)
        }
    }

    /**
     * Registers a handler invoked for each incoming plain-text (`m.text`) message. The bot's own
     * messages are filtered out to avoid feedback loops. Call before [sync].
     */
    fun onTextMessage(handler: suspend (TrixnityTextMessage) -> Unit) {
        api.sync.subscribeContent<RoomMessageEventContent.TextBased.Text> { event ->
            val roomEvent = event as? ClientEvent.RoomEvent<*> ?: return@subscribeContent
            if (roomEvent.sender == userId) return@subscribeContent
            handler(TrixnityTextMessage(roomEvent.roomId, roomEvent.sender, event.content.body, roomEvent.id))
        }
    }

    /**
     * Registers a handler invoked for each incoming image (`m.image`) message. The bytes are not
     * fetched automatically — use [TrixnityFileMessage.mxcUrl] with [downloadMedia] (or
     * [downloadFile]). The bot's own messages are filtered out. Call before [sync].
     */
    fun onImageMessage(handler: suspend (TrixnityFileMessage) -> Unit) {
        api.sync.subscribeContent<RoomMessageEventContent.FileBased.Image> { event ->
            dispatchFile(TrixnityFileKind.IMAGE, event, handler)
        }
    }

    /** Like [onImageMessage] but for generic file (`m.file`) messages. */
    fun onFileMessage(handler: suspend (TrixnityFileMessage) -> Unit) {
        api.sync.subscribeContent<RoomMessageEventContent.FileBased.File> { event ->
            dispatchFile(TrixnityFileKind.FILE, event, handler)
        }
    }

    /** Like [onImageMessage] but for audio (`m.audio`) messages. */
    fun onAudioMessage(handler: suspend (TrixnityFileMessage) -> Unit) {
        api.sync.subscribeContent<RoomMessageEventContent.FileBased.Audio> { event ->
            dispatchFile(TrixnityFileKind.AUDIO, event, handler)
        }
    }

    /** Like [onImageMessage] but for video (`m.video`) messages. */
    fun onVideoMessage(handler: suspend (TrixnityFileMessage) -> Unit) {
        api.sync.subscribeContent<RoomMessageEventContent.FileBased.Video> { event ->
            dispatchFile(TrixnityFileKind.VIDEO, event, handler)
        }
    }

    /** Maps a file-based room event to a [TrixnityFileMessage] and invokes [handler], skipping our own messages. */
    private suspend fun dispatchFile(
        kind: TrixnityFileKind,
        event: ClientEvent<out RoomMessageEventContent.FileBased>,
        handler: suspend (TrixnityFileMessage) -> Unit,
    ) {
        val roomEvent = event as? ClientEvent.RoomEvent<*> ?: return
        if (roomEvent.sender == userId) return
        val content = event.content
        handler(
            TrixnityFileMessage(
                kind = kind,
                roomId = roomEvent.roomId,
                sender = roomEvent.sender,
                fileName = content.fileName ?: content.body,
                mxcUrl = content.url,
                mimeType = content.info?.mimeType,
                size = content.info?.size,
                eventId = roomEvent.id,
            )
        )
    }

    /**
     * Downloads media (an image, file, audio, video, …) by its `mxc://` URI and returns the raw bytes.
     *
     * Only works for unencrypted content. In encrypted rooms the bytes live in an `EncryptedFile`
     * and need decrypting, which this low-level client does not handle.
     */
    suspend fun downloadMedia(mxcUri: String): ByteArray =
        api.media.download(mxcUri) { media ->
            media.content.readRemaining().readByteArray()
        }.getOrThrow()

    /**
     * Convenience for the file handlers: downloads the received attachment's bytes. Throws if it has
     * no `mxc://` URL (e.g. it came from an encrypted room).
     */
    suspend fun downloadFile(message: TrixnityFileMessage): ByteArray {
        val url = requireNotNull(message.mxcUrl) {
            "${message.kind} message has no mxc url to download (likely an encrypted room, which uses an EncryptedFile)"
        }
        return downloadMedia(url)
    }

    /**
     * Starts the `/sync` loop and suspends until the calling coroutine is cancelled (e.g. Ctrl+C).
     *
     * Trixnity's [api.sync.start] only kicks off the loop on the client's own background scope and
     * returns immediately, so without this suspension `runBlocking` would finish and the process
     * would exit before any messages arrive. Events are dispatched to handlers registered via
     * [onTextMessage] while this suspends.
     */
    suspend fun sync() {
        api.sync.start()
        awaitCancellation()
    }

    /** Stops the `/sync` loop started by [sync]. */
    suspend fun stop() = api.sync.stop()

    /** Joins a room by id (`!abc:server`) or alias (`#room:server`). Returns the joined room id. */
    suspend fun joinRoom(roomIdOrAlias: String): RoomId =
        if (roomIdOrAlias.startsWith("#")) {
            api.room.joinRoom(roomAliasId = RoomAliasId(roomIdOrAlias)).getOrThrow()
        } else {
            api.room.joinRoom(roomId = RoomId(roomIdOrAlias)).getOrThrow()
        }

    /** Sends a plain-text message to a room. Returns the event id. */
    suspend fun sendText(roomId: RoomId, text: String): EventId =
        api.room.sendMessageEvent(roomId, RoomMessageEventContent.TextBased.Text(text)).getOrThrow()

    /** Convenience overload taking the room id as a string. */
    suspend fun sendText(roomId: String, text: String): EventId = sendText(RoomId(roomId), text)

    /**
     * Creates a direct-message (1:1) room with another user and invites them.
     *
     * Matrix has no "message a user" endpoint — a DM is a private room flagged `isDirect` shared by
     * the two participants. The invited user must accept (or auto-join) before they see messages.
     */
    suspend fun createDirectRoom(targetUserId: UserId): RoomId =
        api.room.createRoom(
            invite = setOf(targetUserId),
            isDirect = true,
            preset = CreateRoom.Request.Preset.TRUSTED_PRIVATE,
        ).getOrThrow()

    /**
     * Sends a plain-text message directly to a user, reusing an existing DM room when one exists so
     * restarts don't keep spawning new rooms. See [directRoomFor] for the lookup order.
     */
    suspend fun sendDirectText(targetUserId: UserId, text: String): EventId =
        sendText(directRoomFor(targetUserId), text)

    /**
     * Resolves the direct-message room for [target], reusing an existing one when possible.
     *
     * Lookup order:
     *  1. in-memory cache (fast path within a single run);
     *  2. the `m.direct` account-data event on the homeserver — the canonical record of DM rooms,
     *     shared with other clients (e.g. Element) — reusing the first room [target] is still
     *     joined to;
     *  3. otherwise create a new room and record it in `m.direct`, so future sessions and other
     *     clients reuse it instead of creating duplicates.
     *
     * Note: a recorded room is only reused once [target] has actually joined it. While an invite is
     * still pending they aren't a joined member, so a repeat call may create another room.
     */
    private suspend fun directRoomFor(target: UserId): RoomId {
        directRooms[target]?.let { return it }

        val mappings = api.user.getAccountData<DirectEventContent>(userId).getOrNull()?.mappings ?: emptyMap()
        mappings[target].orEmpty().firstOrNull { isJoined(target, it) }?.let { existing ->
            directRooms[target] = existing
            return existing
        }

        val roomId = createDirectRoom(target)
        directRooms[target] = roomId
        val updated = DirectEventContent(mappings + (target to (mappings[target].orEmpty() + roomId)))
        api.user.setAccountData(updated, userId).getOrThrow()
        return roomId
    }

    /** Whether [user] is currently a joined member of [roomId] (false if the room is inaccessible). */
    private suspend fun isJoined(user: UserId, roomId: RoomId): Boolean =
        api.room.getJoinedMembers(roomId).getOrNull()?.joined?.containsKey(user) == true

    /** Convenience overload taking the user id as a string (`@alice:server`). */
    suspend fun sendDirectText(targetUserId: String, text: String): EventId =
        sendDirectText(UserId(targetUserId), text)
}
