package com.liversal.macromusic

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.IOException
import java.util.concurrent.TimeUnit

class OkHttpDownloader private constructor() : Downloader() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val requestHeaders = request.headers()
        val hasUserAgent = requestHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
        val bodyBytes = request.dataToSend()
        val method = request.httpMethod()
        val body = when {
            bodyBytes != null -> bodyBytes.toRequestBody(null)
            method.equals("POST", ignoreCase = true) ||
                method.equals("PUT", ignoreCase = true) ||
                method.equals("PATCH", ignoreCase = true) ||
                method.equals("PROPPATCH", ignoreCase = true) ||
                method.equals("REPORT", ignoreCase = true) -> ByteArray(0).toRequestBody(null)
            else -> null
        }

        val okhttpRequest = okhttp3.Request.Builder()
            .url(request.url())
            .method(method, body)
            .apply {
                if (!hasUserAgent) {
                    header(
                        "User-Agent",
                        BROWSER_USER_AGENT
                    )
                }
                requestHeaders.forEach { (name, values) ->
                    removeHeader(name)
                    values.forEach { value -> addHeader(name, value) }
                }
            }
            .build()

        client.newCall(okhttpRequest).execute().use { response ->
            if (response.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }

            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string(),
                response.request.url.toString()
            )
        }
    }

    companion object {
        val instance: OkHttpDownloader by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            OkHttpDownloader()
        }

        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    }
}
