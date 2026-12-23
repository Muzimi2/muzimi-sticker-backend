package io.muzimi.studio.shared.analytics

import io.muzimi.studio.shared.net.AnalyticsApi

/** Profile-bound analytics transport. Late responses from a previous server must never be applied. */
interface AnalyticsClient : AnalyticsApi {
    val profileId: String
}
