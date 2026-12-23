package io.muzimi.studio.shared.media

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.CookieJar

actual fun createPlatformMediaHttpClient(): HttpClient = HttpClient(OkHttp) {
    configureMediaClient()
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(true)
            cookieJar(CookieJar.NO_COOKIES)
        }
    }
}
