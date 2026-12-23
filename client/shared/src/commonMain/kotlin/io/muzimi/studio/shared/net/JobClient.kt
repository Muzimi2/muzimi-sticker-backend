package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.StatusResponse

/** A job transport bound to one active server profile, guarded against stale switches. */
interface JobClient : JobApi {
    val profileId: String
    val serverKey: String
    suspend fun status(): ApiResult<StatusResponse>
}
