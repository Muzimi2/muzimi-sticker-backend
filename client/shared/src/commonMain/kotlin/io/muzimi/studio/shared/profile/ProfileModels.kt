package io.muzimi.studio.shared.profile

import kotlinx.serialization.Serializable

/** Non-sensitive connection metadata. Tokens are stored separately in encrypted form. */
@Serializable
data class ApiProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val allowLanHttp: Boolean = false,
    val remoteUrl: String? = null,
    /** Pinned only after both authenticated status reads returned the same identifier. */
    val instanceId: String? = null,
)

enum class ConnectionRoute { AUTO, PRIMARY, REMOTE }

class ProfileException(message: String) : Exception(message)

fun stableHashHex(value: String): String {
    var hash = 14695981039346656037UL
    for (byte in value.encodeToByteArray()) {
        hash = hash xor (byte.toInt() and 0xFF).toULong()
        hash *= 1099511628211UL
    }
    return hash.toString(16).padStart(16, '0')
}
