package com.briqt.moke.net

import com.briqt.moke.data.SubscriptionUsage
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 获取订阅失败的原因；消息里从不带订阅地址（地址里通常有访问令牌）。 */
enum class SubscriptionFailure { INVALID_URL, HTTP, NETWORK, TOO_LARGE, EMPTY, UNREADABLE }

class SubscriptionException(val reason: SubscriptionFailure, val httpCode: Int = 0) : IOException(reason.name)

/** 一次获取的结果：正文和 subscription-userinfo 头里的流量 / 到期时间（没给为 null）。 */
class FetchedSubscription(val text: String, val usage: SubscriptionUsage?)

/**
 * 订阅地址直接走手机自己的网络（不经任何代理，也不改系统网络）。
 * 只接受 http(s)；正文最多 [MAX_BYTES]，与 netbridge 的解析上限一致。
 */
object SubscriptionFetcher {
    const val MAX_BYTES = 8L * 1024 * 1024

    // Many subscription panels / WAFs reject unknown User-Agents with HTTP 403 or omit
    // VLESS Reality / Hysteria2 nodes unless a known modern client UA is presented.
    internal val USER_AGENTS = listOf(
        "clash-verge/v2.2.3",
        "ClashMetaForAndroid/2.11.5.Meta",
        "v2rayNG/1.9.39",
        "sing-box/1.11.4",
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false) // Redirects are followed below, never from https down to http.
            .build()
    }

    fun validUrl(text: String): Boolean = text.trim().toHttpUrlOrNull() != null && text.trim().length <= 8192

    /** 阻塞调用。遇到 403 / 406 时自动尝试其他常见客户端 User-Agent。 */
    fun fetch(url: String): String = fetchWithUsage(url).text

    /** 同 [fetch]，另外读出 subscription-userinfo 头（流量与到期时间）。 */
    fun fetchWithUsage(url: String): FetchedSubscription {
        val initial = url.trim().takeIf { it.length <= 8192 }?.toHttpUrlOrNull()
            ?: throw SubscriptionException(SubscriptionFailure.INVALID_URL)
        var lastError: SubscriptionException? = null
        for (ua in USER_AGENTS) {
            try {
                return fetchOnce(initial, ua)
            } catch (e: SubscriptionException) {
                if (e.reason == SubscriptionFailure.HTTP && (e.httpCode == 403 || e.httpCode == 406)) {
                    lastError = e
                    continue
                }
                throw e
            }
        }
        throw lastError ?: SubscriptionException(SubscriptionFailure.HTTP, 403)
    }

    private fun fetchOnce(initial: HttpUrl, userAgent: String): FetchedSubscription {
        var target = initial
        repeat(MAX_REDIRECTS + 1) {
            val request = Request.Builder()
                .url(target)
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .get()
                .build()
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
    private const val USERINFO_HEADER = "subscription-userinfo"

    private fun read(response: okhttp3.Response): FetchedSubscription {
        response.use { r ->
            if (!r.isSuccessful) throw SubscriptionException(SubscriptionFailure.HTTP, r.code)
            val usage = SubscriptionUsage.parse(r.header(USERINFO_HEADER))
            val source = r.body.source()
            try {
                if (source.request(MAX_BYTES + 1)) throw SubscriptionException(SubscriptionFailure.TOO_LARGE)
                val text = source.buffer.readUtf8()
                if (text.isBlank()) throw SubscriptionException(SubscriptionFailure.EMPTY)
                return FetchedSubscription(text, usage)
            } catch (e: SubscriptionException) {
                throw e
            } catch (_: IOException) {
                throw SubscriptionException(SubscriptionFailure.NETWORK)
            }
        }
    }
}
