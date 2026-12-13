package com.Goyabu

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object GoyabuExtractor {
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val itagQualityMap = mapOf(
        37 to Qualities.P1080.value,
        22 to Qualities.P720.value,
        59 to Qualities.P480.value,
        35 to Qualities.P480.value,
        18 to Qualities.P360.value,
        34 to Qualities.P360.value,
        5 to Qualities.P240.value,
        13 to Qualities.P144.value
    )

    private val itagPriority = listOf(37, 22, 18, 59, 35, 34, 5, 13)

    data class StreamCandidate(
        val url: String,
        val itag: Int,
        val quality: Int,
        val mimeType: String
    )

    fun cleanEscaped(raw: String): String {
        val unescapedUnicode = Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) { m ->
            try {
                m.groupValues[1].toInt(16).toChar().toString()
            } catch (_: Exception) {
                ""
            }
        }
        return unescapedUnicode
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .substringBefore("\"")
            .substringBefore("'")
            .trim()
            .removeSuffix("\\")
            .trim('"', '\'', ',', ']', '}')
    }

    // Ordem confirmada no Goyabu: Base64 decode primeiro, reversed() depois
    fun decryptBloggerUrl(encrypted: String?): String? {
        if (encrypted.isNullOrBlank()) return null
        return try {
            val cleaned = encrypted.trim().replace('-', '+').replace('_', '/')
            val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).reversed()
        } catch (_: Exception) {
            null
        }
    }

    fun extractAllBloggerTargets(html: String): List<Pair<String, String?>> {
        val tokenRegex = """token=([A-Za-z0-9_\-]+)""".toRegex()
        val found = linkedMapOf<String, String?>()

        Regex("""https?://www\.blogger\.com/video\.g\?token=[A-Za-z0-9_\-]+""")
            .findAll(html)
            .forEach { m ->
                val url = cleanEscaped(m.value)
                val tok = tokenRegex.find(url)?.groupValues?.getOrNull(1)
                found.putIfAbsent(url, tok)
            }

        Regex(""""blogger_token"\s*:\s*"([^"]+)"""")
            .findAll(html)
            .forEach { m ->
                val tok = m.groupValues[1].trim()
                if (tok.isNotBlank()) {
                    found.putIfAbsent("https://www.blogger.com/video.g?token=$tok", tok)
                }
            }

        val encRegexes = listOf(
            """data-blogger-url-encrypted="([^"]+)"""".toRegex(),
            """"url_encrypted"\s*:\s*"([^"]+)"""".toRegex()
        )
        for (regex in encRegexes) {
            regex.findAll(html).forEach { m ->
                val decrypted = decryptBloggerUrl(m.groupValues[1]) ?: return@forEach
                val tok = tokenRegex.find(decrypted)?.groupValues?.getOrNull(1)
                val fullUrl = when {
                    decrypted.startsWith("http") -> decrypted
                    !tok.isNullOrBlank() -> "https://www.blogger.com/video.g?token=$tok"
                    else -> null
                }
                if (!fullUrl.isNullOrBlank()) {
                    found.putIfAbsent(fullUrl, tok)
                }
            }
        }

        return found.entries.map { it.key to it.value }
    }

    fun parseStreamsFromBloggerHtml(bloggerHtml: String): List<StreamCandidate> {
        val candidates = mutableListOf<StreamCandidate>()
        val urlPattern =
            """https?://[A-Za-z0-9.\-]+\.googlevideo\.com/videoplayback(?:\\u003d|=)(?:\\u0026|\\u003d|[^"'\s<>\\])+""".toRegex()

        urlPattern.findAll(bloggerHtml).forEach { match ->
            val cleanedUrl = cleanEscaped(match.value)
            if (!cleanedUrl.contains(".googlevideo.com/videoplayback", ignoreCase = true)) {
                return@forEach
            }
            if (cleanedUrl.contains("sabr=1", ignoreCase = true)) {
                return@forEach
            }

            val itag = Regex("""[?&]itag=(\d+)""")
                .find(cleanedUrl)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 18

            val mime = Regex("""[?&]mime=([^&"'\s\\]+)""")
                .find(cleanedUrl)?.groupValues?.getOrNull(1)
                ?.let {
                    try {
                        URLDecoder.decode(it, "UTF-8")
                    } catch (_: Exception) {
                        it
                    }
                }
                ?: if (itag == 18 || itag == 22 || itag == 37) "video/mp4" else "video/x-flv"

            val quality = itagQualityMap[itag] ?: Qualities.Unknown.value
            candidates.add(StreamCandidate(cleanedUrl, itag, quality, mime))
        }

        return candidates
            .distinctBy { "${it.itag}_${it.url.substringBefore("?")}" }
            .sortedBy { cand ->
                val idx = itagPriority.indexOf(cand.itag)
                if (idx == -1) Int.MAX_VALUE else idx
            }
    }

    private fun detectQualityFromUrl(url: String): Int {
        return when {
            url.contains("1080", ignoreCase = true) -> Qualities.P1080.value
            url.contains("720", ignoreCase = true) -> Qualities.P720.value
            url.contains("480", ignoreCase = true) -> Qualities.P480.value
            url.contains("360", ignoreCase = true) -> Qualities.P360.value
            url.contains("240", ignoreCase = true) -> Qualities.P240.value
            else -> Qualities.Unknown.value
        }
    }

    private fun isTargetMediaUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val isPlayback = url.contains(".googlevideo.com/videoplayback", ignoreCase = true) &&
            !url.contains("sabr=1", ignoreCase = true)
        val isDirectStream = Regex("""(?:\.mp4|\.m3u8)(?:$|[?#])""", RegexOption.IGNORE_CASE)
            .containsMatchIn(url)
        val isNoise = Regex(
            """(?:doubleclick|googlesyndication|adservice|analytics|21wiz|dtscout|llvpn|favicon|logo|avatar|sprite)""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(url)
        return !isNoise && (isPlayback || isDirectStream)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun captureVideoPlaybackViaWebView(
        targetUrl: String,
        refererUrl: String,
        context: Context? = null,
        timeoutMs: Long = 18_000L
    ): String? {
        val ctx = context ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val mainHandler = Handler(Looper.getMainLooper())
                val finished = AtomicBoolean(false)
                var webView: WebView? = null

                fun finishOnce(result: String?) {
                    if (!finished.compareAndSet(false, true)) return
                    mainHandler.post {
                        try {
                            webView?.stopLoading()
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(result)
                    }
                }

                cont.invokeOnCancellation {
                    finishOnce(null)
                }

                mainHandler.post {
                    try {
                        val wv = WebView(ctx).apply {
                            webView = this
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.userAgentString = MOBILE_UA
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val url = request?.url?.toString().orEmpty()
                                    if (isTargetMediaUrl(url)) {
                                        finishOnce(url)
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun onLoadResource(view: WebView?, url: String?) {
                                    val u = url.orEmpty()
                                    if (isTargetMediaUrl(u)) {
                                        finishOnce(u)
                                    }
                                    super.onLoadResource(view, url)
                                }
                            }
                        }
                        wv.loadUrl(targetUrl, mapOf("Referer" to refererUrl))
                    } catch (_: Exception) {
                        finishOnce(null)
                    }
                }
            }
        }
    }

    suspend fun extractVideoLinks(
        episodeUrl: String,
        sourceName: String = "Goyabu",
        labelPrefix: String = "Goyabu",
        cfKiller: CloudflareKiller = CloudflareKiller(),
        context: Context? = null,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeHtml = try {
            app.get(
                url = episodeUrl,
                headers = mapOf(
                    "User-Agent" to MOBILE_UA,
                    "Referer" to "https://goyabu.io/"
                ),
                interceptor = cfKiller
            ).text
        } catch (_: Exception) {
            ""
        }

        val bloggerHeaders = mapOf(
            "User-Agent" to MOBILE_UA,
            "Referer" to "https://youtube.googleapis.com/",
            "Origin" to "https://youtube.googleapis.com",
            "Range" to "bytes=0-"
        )

        var emittedAny = false
        val emittedUrls = mutableSetOf<String>()

        // 1. Fluxo Blogger: HTML direto -> admin-ajax.php -> batchexecute (WcwnYd)
        val bloggerTargets = extractAllBloggerTargets(episodeHtml)
        for ((bloggerUrl, token) in bloggerTargets) {
            var foundForTarget = false

            val bloggerHtml = try {
                app.get(
                    url = bloggerUrl,
                    headers = mapOf(
                        "User-Agent" to MOBILE_UA,
                        "Referer" to episodeUrl
                    )
                ).text
            } catch (_: Exception) {
                ""
            }

            if (bloggerHtml.isNotBlank()) {
                for (stream in parseStreamsFromBloggerHtml(bloggerHtml)) {
                    if (!emittedUrls.add(stream.url)) continue
                    val tagSuffix = when {
                        stream.mimeType.contains("mp4", true) -> "MP4"
                        stream.mimeType.contains("flv", true) -> "FLV"
                        stream.mimeType.contains("3gpp", true) -> "3GP"
                        else -> stream.mimeType.substringAfter("/").uppercase()
                    }
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix HD ($tagSuffix)",
                            url = stream.url,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = stream.quality
                            this.referer = "https://youtube.googleapis.com/"
                            this.headers = bloggerHeaders
                        }
                    )
                    emittedAny = true
                    foundForTarget = true
                }
            }

            if (!foundForTarget && !token.isNullOrBlank()) {
                val ajaxRaw = try {
                    app.post(
                        url = "https://goyabu.io/wp-admin/admin-ajax.php",
                        headers = mapOf(
                            "User-Agent" to MOBILE_UA,
                            "Referer" to episodeUrl,
                            "X-Requested-With" to "XMLHttpRequest"
                        ),
                        data = mapOf(
                            "action" to "decode_blogger_video",
                            "token" to token
                        ),
                        interceptor = cfKiller
                    ).text
                } catch (_: Exception) {
                    ""
                }

                if (ajaxRaw.isNotBlank()) {
                    for (stream in parseStreamsFromBloggerHtml(ajaxRaw)) {
                        if (!emittedUrls.add(stream.url)) continue
                        callback(
                            newExtractorLink(
                                source = sourceName,
                                name = "$labelPrefix AJAX",
                                url = stream.url,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = stream.quality
                                this.referer = "https://youtube.googleapis.com/"
                                this.headers = bloggerHeaders
                            }
                        )
                        emittedAny = true
                        foundForTarget = true
                    }
                }
            }

            if (!foundForTarget && !token.isNullOrBlank()) {
                val batchRaw = try {
                    val cpn = UUID.randomUUID().toString().replace("-", "").take(16)
                    val inner = JSONArray().apply {
                        put(token)
                        put(JSONObject().apply {
                            put("c", "WEB_EMBEDDED_PLAYER")
                            put("cpn", cpn)
                        })
                    }.toString()
                    val fReq = JSONArray().apply {
                        put(JSONArray().apply {
                            put(JSONArray().apply {
                                put("WcwnYd")
                                put(inner)
                                put(JSONObject.NULL)
                                put("generic")
                            })
                        })
                    }.toString()

                    app.post(
                        url = "https://www.blogger.com/_/BloggerVideoPlayerUi/data/batchexecute?rpcids=WcwnYd&source-path=%2Fvideo.g&hl=pt-BR&rt=c",
                        headers = mapOf(
                            "User-Agent" to MOBILE_UA,
                            "Referer" to "https://www.blogger.com/",
                            "Origin" to "https://www.blogger.com",
                            "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8"
                        ),
                        data = mapOf("f.req" to fReq)
                    ).text
                } catch (_: Exception) {
                    ""
                }

                if (batchRaw.isNotBlank()) {
                    for (stream in parseStreamsFromBloggerHtml(batchRaw)) {
                        if (!emittedUrls.add(stream.url)) continue
                        callback(
                            newExtractorLink(
                                source = sourceName,
                                name = "$labelPrefix RPC",
                                url = stream.url,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = stream.quality
                                this.referer = "https://youtube.googleapis.com/"
                                this.headers = bloggerHeaders
                            }
                        )
                        emittedAny = true
                        foundForTarget = true
                    }
                }
            }

            // Fallback via WebView se o Blogger gerar o videoplayback apenas em runtime JS
            if (!foundForTarget && context != null) {
                val captured = captureVideoPlaybackViaWebView(
                    targetUrl = bloggerUrl,
                    refererUrl = episodeUrl,
                    context = context
                )
                if (!captured.isNullOrBlank() && emittedUrls.add(captured)) {
                    val isM3u8 = captured.contains(".m3u8", ignoreCase = true)
                    val itag = Regex("""[?&]itag=(\d+)""")
                        .find(captured)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 18
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix Blogger",
                            url = captured,
                            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.quality = if (isM3u8) detectQualityFromUrl(captured) else (itagQualityMap[itag] ?: Qualities.Unknown.value)
                            this.referer = "https://youtube.googleapis.com/"
                            this.headers = bloggerHeaders
                        }
                    )
                    emittedAny = true
                }
            }
        }

        // 2. Fallback direto/embed no HTML do episódio (ex.: .mp4, .m3u8, kinescope.io/embed)
        if (!emittedAny && episodeHtml.isNotBlank()) {
            val directHeaders = mapOf(
                "User-Agent" to MOBILE_UA,
                "Referer" to episodeUrl,
                "Origin" to "https://goyabu.io",
                "Range" to "bytes=0-"
            )

            val mediaRegex =
                """https?://[^\s"'<>()\\]+(?:\.mp4|\.m3u8|kinescope\.io/embed/[^\s"'<>()\\]+)[^\s"'<>()\\]*""".toRegex()

            mediaRegex.findAll(episodeHtml).forEach { match ->
                val cleaned = cleanEscaped(match.value)
                if (cleaned.isBlank() || !emittedUrls.add(cleaned)) return@forEach

                val isM3u8 = cleaned.contains(".m3u8", ignoreCase = true)
                val isKinescope = cleaned.contains("kinescope.io/embed/", ignoreCase = true)

                if (isKinescope) {
                    val embedHtml = try {
                        app.get(
                            url = cleaned,
                            headers = mapOf(
                                "User-Agent" to MOBILE_UA,
                                "Referer" to episodeUrl
                            )
                        ).text
                    } catch (_: Exception) {
                        ""
                    }

                    val innerStreams = Regex("""https?://[^\s"'<>()\\]+(?:\.mp4|\.m3u8)[^\s"'<>()\\]*""")
                        .findAll(embedHtml)
                        .map { cleanEscaped(it.value) }
                        .filter { it.isNotBlank() && emittedUrls.add(it) }
                        .toList()

                    if (innerStreams.isNotEmpty()) {
                        for (streamUrl in innerStreams) {
                            val streamIsM3u8 = streamUrl.contains(".m3u8", ignoreCase = true)
                            callback(
                                newExtractorLink(
                                    source = sourceName,
                                    name = "$labelPrefix Kinescope",
                                    url = streamUrl,
                                    type = if (streamIsM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                ) {
                                    this.quality = detectQualityFromUrl(streamUrl)
                                    this.referer = cleaned
                                    this.headers = mapOf(
                                        "User-Agent" to MOBILE_UA,
                                        "Referer" to cleaned,
                                        "Origin" to "https://kinescope.io",
                                        "Range" to "bytes=0-"
                                    )
                                }
                            )
                            emittedAny = true
                        }
                    }
                } else {
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix ${if (isM3u8) "HLS" else "MP4"}",
                            url = cleaned,
                            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.quality = detectQualityFromUrl(cleaned)
                            this.referer = episodeUrl
                            this.headers = directHeaders
                        }
                    )
                    emittedAny = true
                }
            }
        }

        // 3. Último fallback: se o app.get do episódio não pegou alvos (ex.: Cloudflare/JS), abre episodeUrl no WebView
        if (!emittedAny && context != null) {
            val captured = captureVideoPlaybackViaWebView(
                targetUrl = episodeUrl,
                refererUrl = "https://goyabu.io/",
                context = context
            )
            if (!captured.isNullOrBlank() && emittedUrls.add(captured)) {
                val isM3u8 = captured.contains(".m3u8", ignoreCase = true)
                val itag = Regex("""[?&]itag=(\d+)""")
                    .find(captured)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 18
                callback(
                    newExtractorLink(
                        source = sourceName,
                        name = "$labelPrefix Web",
                        url = captured,
                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.quality = if (isM3u8) detectQualityFromUrl(captured) else (itagQualityMap[itag] ?: Qualities.Unknown.value)
                        this.referer = "https://youtube.googleapis.com/"
                        this.headers = bloggerHeaders
                    }
                )
                emittedAny = true
            }
        }

        return emittedAny
    }
}
