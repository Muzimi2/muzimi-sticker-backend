package io.muzimi.studio.shared.media

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/** Media client configuration: no redirects, no retries, no logging, no automatic content negotiation. */
fun HttpClientConfig<*>.configureMediaClient() {
    expectSuccess = false
    followRedirects = false
}

expect fun createPlatformMediaHttpClient(): HttpClient
