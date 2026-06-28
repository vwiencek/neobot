package org.example

import java.io.File
import java.util.Properties

/** A persisted Matrix session, enough to reconnect without logging in again. */
data class StoredSession(
    val homeserver: String,
    val userId: String,
    val deviceId: String,
    val accessToken: String,
)

/**
 * Persists a [StoredSession] to a local properties file so the bot reuses one device/session across
 * restarts instead of creating a new login each run (which piles up devices and trips matrix.org's
 * hard device limit).
 *
 * The file holds an access token — it is gitignored and should be treated like a password.
 */
object SessionStore {
    private val file = File(".matrix-session.properties")

    fun load(): StoredSession? {
        if (!file.exists()) return null
        val props = Properties()
        file.inputStream().use { props.load(it) }
        return StoredSession(
            homeserver = props.getProperty("homeserver") ?: return null,
            userId = props.getProperty("userId") ?: return null,
            deviceId = props.getProperty("deviceId") ?: return null,
            accessToken = props.getProperty("accessToken") ?: return null,
        )
    }

    fun save(session: StoredSession) {
        val props = Properties()
        props.setProperty("homeserver", session.homeserver)
        props.setProperty("userId", session.userId)
        props.setProperty("deviceId", session.deviceId)
        props.setProperty("accessToken", session.accessToken)
        file.outputStream().use { props.store(it, "Matrix bot session — contains an access token, do not commit") }
    }
}
