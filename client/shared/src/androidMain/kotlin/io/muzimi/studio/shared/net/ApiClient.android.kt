package io.muzimi.studio.shared.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.CookieJar

actual fun createPlatformHttpClient(): HttpClient = HttpClient(OkHttp) {
    configureApiClient()
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
            cookieJar(CookieJar.NO_COOKIES)
        }
    }
}
