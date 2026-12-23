package io.muzimi.studio.shared.media

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Owns an ExoPlayer plus the dedicated authenticated OkHttp client; always call [release]. */
class AndroidPlayerHandle internal constructor(
    val player: ExoPlayer,
    private val client: OkHttpClient,
) {
    fun release() {
        runCatching { player.release() }
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }
}

object AndroidMediaPlayback {
    fun createPlayer(
        context: Context,
        session: MediaSession,
        mediaUrl: String,
    ): AndroidPlayerHandle {
        val resolution = session.resolve(mediaUrl)
        val target = when {
            resolution is MediaResult.Success<*> ->
                (resolution as MediaResult.Success<MediaTarget>).value
            resolution is MediaResult.Failure ->
                throw IllegalArgumentException(resolution.error.userMessage())
            else -> throw IllegalArgumentException("媒体地址无效")
        }
        if (!target.kind.isVideo) {
            throw IllegalArgumentException("媒体不是可播放的视频")
        }
        val client = buildOkHttpClient(session)
        val dataSourceFactory = OkHttpDataSource.Factory(client)
            .setUserAgent("Muzimi2Studio/1.0")
        val mediaItem = MediaItem.Builder()
            .setUri(target.resolvedUrl)
            .build()
        val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory)
            .createMediaSource(mediaItem)
        val player = ExoPlayer.Builder(context).build()
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
        return AndroidPlayerHandle(player, client)
    }

    internal fun buildOkHttpClient(session: MediaSession): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(MediaAuthInterceptor(session))
            .build()

    internal fun toPlayerError(error: PlaybackException): MediaPlayerError {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                return when (cause.responseCode) {
                    401 -> MediaPlayerError(true, "401 未授权：媒体令牌缺失或无效")
                    else -> MediaPlayerError(false, "媒体请求失败（HTTP ${cause.responseCode}）")
                }
            }
            cause = cause.cause
        }
        return MediaPlayerError(false, "动态预览播放失败")
    }
}

private class MediaAuthInterceptor(private val session: MediaSession) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val target = session.resolveForRequest(original.url.toString())
            ?: throw IOException("拒绝访问非同源或非 /api/v1/media 地址")
        val authorizedBuilder = original.newBuilder()
            .removeHeader("Authorization")
        session.authorizationHeaderFor(target)?.let { authorizedBuilder.header("Authorization", it) }
        val hadRange = original.header("Range") != null
        val first = chain.proceed(authorizedBuilder.build())
        if (first.code == 416 && hadRange) {
            first.close()
            val retry = authorizedBuilder
                .removeHeader("Range")
                .removeHeader("If-Range")
                .removeHeader("If-None-Match")
                .build()
            return chain.proceed(retry)
        }
        return first
    }
}
