package io.muzimi.studio.shared.pack

import io.muzimi.studio.shared.net.PackApi

/** Profile-bound pack transport. Late responses from a previous server must never be applied. */
interface PackClient : PackApi {
    val profileId: String
}
