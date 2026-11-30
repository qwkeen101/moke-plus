package com.briqt.moke.net

import com.briqt.moke.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 获取订阅失败的原因；消息里从不带订阅地址（地址里通常有访问令牌）。 */
enum class SubscriptionFailure { INVALID_URL, HTTP, NETWORK, TOO_LARGE, EMPTY, UNREADABLE }

class SubscriptionException(val reason: SubscriptionFailure, val httpCode: Int = 0) : IOException(reason.name)

/**
 * 订阅地址直接走手机自己的网络（不经任何代理，也不改系统网络）。
 * 只接受 http(s)；正文最多 [MAX_BYTES]，与 netbridge 的解析上限一致。
 */
object SubscriptionFetcher {
    const val MAX_BYTES = 8L * 1024 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false) // Redirects are followed below, never from https down to http.
            .build()
    }

    fun validUrl(text: String): Boolean = text.trim().toHttpUrlOrNull() != null && text.trim().length <= 8192

    /** 阻塞调用。 */
    fun fetch(url: String): String {
        var target = url.trim().takeIf { it.length <= 8192 }?.toHttpUrlOrNull() ?: throw SubscriptionException(SubscriptionFailure.INVALID_URL)
        repeat(MAX_REDIRECTS + 1) {
            // A neutral client name: many panels answer it with the portable Base64 link list.
            val request = Request.Builder().url(target).header("User-Agent", "moke/${BuildConfig.VERSION_NAME}").get().build()
            val response = try { client.newCall(request).execute() } catch (_: IOException) {
                throw SubscriptionException(SubscriptionFailure.NETWORK)
            }
            if (!response.isRedirect) return read(response)
            val next = response.use { it.header("Location") }?.let { target.resolve(it) }
                ?: throw SubscriptionException(SubscriptionFailure.HTTP, response.code)
            if (target.isHttps && !next.isHttps) throw SubscriptionException(SubscriptionFailure.HTTP, response.code)
            target = next
        }
        throw SubscriptionException(SubscriptionFailure.HTTP)
    }

    private const val MAX_REDIRECTS = 5

    private fun read(response: okhttp3.Response): String {
        response.use { r ->
            if (!r.isSuccessful) throw SubscriptionException(SubscriptionFailure.HTTP, r.code)
            val source = r.body.source()
            try {
                if (source.request(MAX_BYTES + 1)) throw SubscriptionException(SubscriptionFailure.TOO_LARGE)
                val text = source.buffer.readUtf8()
                if (text.isBlank()) throw SubscriptionException(SubscriptionFailure.EMPTY)
                return text
            } catch (e: SubscriptionException) {
                throw e
            } catch (_: IOException) {
                throw SubscriptionException(SubscriptionFailure.NETWORK)
            }
        }
    }
}
