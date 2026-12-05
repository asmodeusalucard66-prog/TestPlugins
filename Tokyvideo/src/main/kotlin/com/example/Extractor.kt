package com.example

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import java.security.MessageDigest

class Extractor(
    private val defaultBaseUrl: String = "https://animesorion.cc",
    private val defaultSourceName: String = "Animes Orion"
) {
    private val mobileUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36"

    private val baseHeaders = mapOf(
        "User-Agent" to mobileUserAgent,
        "Referer" to "$defaultBaseUrl/"
    )

    private val itagQualityMap = mapOf(
        37 to Qualities.P1080.value,
        22 to Qualities.P720.value,
        59 to Qualities.P480.value,
        18 to Qualities.P360.value
    )

    private val qualityOrder = listOf(37, 22, 59, 18)

    private val blockedHosts = listOf(
        "iframeonline.com",
        "mypopads.com",
        "developersone.com.br",
        "21wiz.com",
        "ads-us.",
        "1winsa.com",
        "cat-bolt.com",
        "adstag",
        "adokutrtb.com",
        "agenteimmobiliare.info",
        "ufouxbwn.com",
        "adseedtech.com",
        "bidster.net",
        "tynt.com",
        "dtscout.com",
        "dtscdn.com",
        "whos.amung.us",
        "waust.at",
        "onaudience.com",
        "mrktmtrs.net",
        "crwdcntrl.net",
        "googlesyndication.com",
        "doubleclick.net",
        "chatbro.com",
        "cloudflareinsights.com",
        "eyeota.net",
        "onedir.xyz"
    )

    fun isBlocked(url: String): Boolean =
        blockedHosts.any { host -> url.contains(host, ignoreCase = true) }

    fun decodeUnicodeEscapes(text: String): String {
        return Regex("""\\u([0-9a-fA-F]{4})""").replace(text) { match ->
            try {
                match.groupValues[1].toInt(16).toChar().toString()
            } catch (_: Exception) {
                ""
            }
        }
    }

    fun cleanEscapedUrl(raw: String): String {
        var decoded = decodeUnicodeEscapes(raw)
        decoded = decoded
            .replace("\\/", "/")
            .replace("\\\\", "\\")
            .replace("\\=", "=")
            .replace("\\&", "&")
            .replace("&amp;", "&")
            .trim()
        if (decoded.endsWith("\\")) decoded = decoded.dropLast(1)
        return decoded.trim('"')
    }

    fun resolveRelativeUrl(urlOrPath: String, baseUrl: String = defaultBaseUrl): String {
        val cleaned = cleanEscapedUrl(urlOrPath)
        if (cleaned.isBlank()) return ""
        return when {
            cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true) -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("/") -> "${baseUrl.trimEnd('/')}$cleaned"
            else -> "${baseUrl.trimEnd('/')}/$cleaned"
        }
    }

    /**
     * Desembrulha camadas recursivas de URL-encode + Base64
     * (ex.: myembed.biz/iframe.php?video_url=base64(base64(blogger.com/video.g?...)))
     */
    fun unwrapNestedUrls(startUrl: String, maxDepth: Int = 5): List<String> {
        val results = mutableListOf<String>()
        var current = cleanEscapedUrl(startUrl)
        repeat(maxDepth) {
            if (current.isBlank()) return@repeat
            results.add(current)

            val paramValue = Regex("""[?&](?:video_url|url|src|v)=([^&"'<>\s]+)""", RegexOption.IGNORE_CASE)
                .find(current)?.groupValues?.getOrNull(1) ?: return@repeat

            val urlDecoded = try {
                URLDecoder.decode(paramValue, "UTF-8").trim()
            } catch (_: Exception) {
                paramValue.trim()
            }

            val next = if (urlDecoded.startsWith("http", ignoreCase = true)) {
                urlDecoded
            } else {
                try {
                    val cleanedB64 = urlDecoded.replace('-', '+').replace('_', '/')
                    val padded = cleanedB64 + "=".repeat((4 - cleanedB64.length % 4) % 4)
                    String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
                } catch (_: Exception) {
                    ""
                }
            }

            val cleanedNext = cleanEscapedUrl(next)
            if (cleanedNext.startsWith("http", ignoreCase = true) && cleanedNext != current) {
                current = cleanedNext
            } else {
                return@repeat
            }
        }
        return results.distinct()
    }

    private suspend fun emitIfPlayable(
        rawUrl: String,
        refererUrl: String,
        sourceName: String,
        label: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        qualityOverride: Int? = null,
        customHeaders: Map<String, String>? = null
    ): Boolean {
        val clean = cleanEscapedUrl(rawUrl)
        if (clean.isBlank() || !clean.startsWith("http") || isBlocked(clean) || !emitted.add(clean)) {
            return false
        }

        val isDirectStream = clean.contains("googlevideo.com/videoplayback", ignoreCase = true) ||
            clean.contains(".m3u8", ignoreCase = true) ||
            Regex("""\.mp4($|[?&])""", RegexOption.IGNORE_CASE).containsMatchIn(clean)

        if (!isDirectStream) return false

        val linkType = if (clean.contains(".m3u8", ignoreCase = true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }

        val headersToUse = customHeaders ?: (baseHeaders + mapOf("Referer" to refererUrl))
        val effectiveReferer = headersToUse["Referer"] ?: refererUrl

        callback.invoke(
            newExtractorLink(
                source = sourceName,
                name = label,
                url = clean,
                type = linkType
            ) {
                this.referer = effectiveReferer
                this.headers = headersToUse
                if (qualityOverride != null) {
                    this.quality = qualityOverride
                }
            }
        )
        return true
    }

    suspend fun inspectTextForStreams(
        text: String,
        refererUrl: String,
        sourceName: String,
        labelPrefix: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var foundAny = false
        val directRegex = Regex(
            """https?://[^\s"'<>\\]+(?:googlevideo\.com/videoplayback[^\s"'<>\\]*|[^\s"'<>\\]*\.(?:mp4|m3u8)[^\s"'<>\\]*)""",
            RegexOption.IGNORE_CASE
        )
        directRegex.findAll(text).forEach { match ->
            if (emitIfPlayable(match.value, refererUrl, sourceName, labelPrefix, emitted, callback)) {
                foundAny = true
            }
        }
        return foundAny
    }

    private fun extractTokenFromBloggerUrl(url: String): String? {
        return Regex("""token=([a-zA-Z0-9_\-]+)""").find(url)?.groupValues?.get(1)
    }

    private fun extractVideoId(url: String): String {
        return Regex("""id=([a-f0-9]+)""").find(url)?.groupValues?.get(1) ?: "picasacid"
    }

    private fun extractItagFromUrl(url: String): Int {
        val patterns = listOf(
            Regex("""itag[=?&](\d+)"""),
            Regex("""itag%3D(\d+)"""),
            Regex("""itag\\u003d(\d+)""")
        )
        for (pattern in patterns) {
            pattern.find(url)?.let { return it.groupValues[1].toIntOrNull() ?: 18 }
        }
        return when {
            "itag=37" in url -> 37
            "itag=22" in url -> 22
            "itag=59" in url -> 59
            "itag=18" in url -> 18
            else -> 18
        }
    }

    private fun extractGoogleJson(response: String): String {
        return try {
            val cleaned = response.replace(Regex("""^\)\]\}'\s*\n?"""), "")
            val match = Regex(
                """\[\s*\[\s*"wrb\.fr"\s*,\s*"[^"]*"\s*,\s*"(.+?)"\s*\]""",
                RegexOption.DOT_MATCHES_ALL
            ).find(cleaned)
            if (match != null) {
                cleanEscapedUrl(match.groupValues[1])
            } else {
                cleaned
            }
        } catch (_: Exception) {
            response
        }
    }

    private fun generateCpn(token: String, videoId: String, timestamp: Long): String {
        return try {
            val seed = "boq_bloggeruiserver_20260223.02_p0$videoId$timestamp$token"
            val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
            Base64.encodeToString(digest, Base64.NO_WRAP)
                .replace("+", "")
                .replace("/", "")
                .replace("=", "")
                .take(16)
        } catch (_: Exception) {
            "CloudStreamCpn12"
        }
    }

    suspend fun extractFromBloggerEmbed(
        bloggerUrl: String,
        sourceName: String,
        labelPrefix: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val token = extractTokenFromBloggerUrl(bloggerUrl) ?: return false
        return try {
            val reqid = (10000..99999).random()
            val fSid = "-7535563745894756252"
            val bl = "boq_bloggeruiserver_20260223.02_p0"
            val apiUrl =
                "https://www.blogger.com/_/BloggerVideoPlayerUi/data/batchexecute?rpcids=WcwnYd&source-path=%2Fvideo.g&f.sid=$fSid&bl=$bl&hl=pt-BR&_reqid=$reqid&rt=c"
            val headers = mapOf(
                "authority" to "www.blogger.com",
                "accept" to "*/*",
                "content-type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "origin" to "https://www.blogger.com",
                "referer" to "https://www.blogger.com/",
                "user-agent" to mobileUserAgent,
                "sec-ch-ua-mobile" to "?1",
                "sec-ch-ua-platform" to "\"Android\""
            )
            val body = mapOf(
                "f.req" to "%5B%5B%5B%22WcwnYd%22%2C%22%5B%5C%22$token%5C%22%2C%5C%22%5C%22%2C0%5D%22%2Cnull%2C%22generic%22%5D%5D%5D"
            )
            val respText = app.post(url = apiUrl, headers = headers, data = body).text
            val jsonData = extractGoogleJson(respText)

            val foundUrls = mutableListOf<Pair<String, Int>>()
            Regex("""\"((?:https?:\\/\\/)?[^"]+?googlevideo[^"]+?)\",\[(\d+)\]""")
                .findAll(jsonData)
                .forEach { m ->
                    foundUrls.add(cleanEscapedUrl(m.groupValues[1]) to (m.groupValues[2].toIntOrNull() ?: 18))
                }

            if (foundUrls.isEmpty()) {
                Regex("""https?:\\?/\\?/[^"'\s\\]+?googlevideo[^"'\s\\]+""")
                    .findAll(jsonData)
                    .forEach { m ->
                        val u = cleanEscapedUrl(m.value)
                        val full = if (u.startsWith("http")) u else "https://$u"
                        foundUrls.add(full to extractItagFromUrl(full))
                    }
            }

            val orderedStreams = foundUrls
                .distinctBy { it.second }
                .sortedBy { pair ->
                    val idx = qualityOrder.indexOf(pair.second)
                    if (idx == -1) Int.MAX_VALUE else idx
                }

            var anyEmitted = false
            val ts = System.currentTimeMillis()
            val playerHeaders = mapOf(
                "Referer" to "https://youtube.googleapis.com/",
                "User-Agent" to mobileUserAgent,
                "Accept" to "*/*",
                "Accept-Language" to "pt-BR",
                "Range" to "bytes=0-"
            )

            orderedStreams.forEach { (baseUrl, itag) ->
                val videoId = extractVideoId(baseUrl)
                val cpn = generateCpn(token, videoId, ts)
                val sep = if (baseUrl.contains("?")) "&" else "?"
                val finalUrl = "$baseUrl${sep}cpn=$cpn&c=WEB_EMBEDDED_PLAYER&cver=1.20260224.08.00"
                val q = itagQualityMap[itag] ?: Qualities.P480.value
                val qLabel = when (q) {
                    Qualities.P1080.value -> "FHD"
                    Qualities.P720.value -> "HD"
                    Qualities.P480.value -> "SD"
                    Qualities.P360.value -> "360p"
                    else -> "${q}p"
                }
                if (emitIfPlayable(
                        rawUrl = finalUrl,
                        refererUrl = "https://youtube.googleapis.com/",
                        sourceName = sourceName,
                        label = "$labelPrefix ($qLabel)",
                        emitted = emitted,
                        callback = callback,
                        qualityOverride = q,
                        customHeaders = playerHeaders
                    )
                ) {
                    anyEmitted = true
                }
            }
            anyEmitted
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Equivalente ao extractFromProxy para rotas/iframes intermediários (ex.: myembed.biz/serie/..., iframe.php?video_url=...)
     */
    suspend fun extractFromProxy(
        proxyUrl: String,
        tabName: String = "Player",
        referer: String = "$defaultBaseUrl/",
        name: String = defaultSourceName,
        sourceName: String = name,
        emitted: MutableSet<String> = mutableSetOf(),
        visited: MutableSet<String> = mutableSetOf(),
        subtitleCallback: ((SubtitleFile) -> Unit)? = null,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val fullProxyUrl = resolveRelativeUrl(proxyUrl, defaultBaseUrl)
        if (fullProxyUrl.isBlank() || isBlocked(fullProxyUrl)) return false

        val label = "$name ($tabName)"
        val queue = ArrayDeque<Pair<String, String>>()
        unwrapNestedUrls(fullProxyUrl).forEach { unwrapped ->
            if (!isBlocked(unwrapped)) queue.addLast(unwrapped to referer)
        }
        queue.addLast(fullProxyUrl to referer)

        var found = false

        while (queue.isNotEmpty()) {
            val (currentUrl, currentReferer) = queue.removeFirst()
            if (!visited.add(currentUrl) || isBlocked(currentUrl)) continue

            if (currentUrl.contains("blogger.com/video.g", ignoreCase = true)) {
                if (extractFromBloggerEmbed(currentUrl, sourceName, label, emitted, callback)) {
                    found = true
                }
                continue
            }

            if (inspectTextForStreams(currentUrl, currentReferer, sourceName, label, emitted, callback)) {
                found = true
            }

            try {
                val html = app.get(
                    currentUrl,
                    headers = baseHeaders + mapOf("Referer" to currentReferer)
                ).text

                if (inspectTextForStreams(html, currentUrl, sourceName, label, emitted, callback)) {
                    found = true
                }

                Regex("""https?:\\?/\\?/[^"'\s<>\\]*blogger\.com\\?/video\.g[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(html)
                    .forEach { m ->
                        val bUrl = cleanEscapedUrl(m.value)
                        if (extractFromBloggerEmbed(bUrl, sourceName, label, emitted, callback)) {
                            found = true
                        }
                    }

                Regex("""(?:https?:\\?/\\?/[^"'\s<>\\]+)?[?&](?:video_url|url|src)=([^&"'<>\s\\]+)""", RegexOption.IGNORE_CASE)
                    .findAll(html)
                    .forEach { m ->
                        val rawMatch = cleanEscapedUrl(m.value)
                        val resolved = if (rawMatch.startsWith("http", ignoreCase = true)) {
                            rawMatch
                        } else {
                            val base = currentUrl.substringBefore("?").substringBeforeLast("/")
                            "$base/${rawMatch.trimStart('/')}"
                        }
                        unwrapNestedUrls(resolved).forEach { unwrapped ->
                            if (!isBlocked(unwrapped)) queue.addLast(unwrapped to currentUrl)
                        }
                    }

                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(html)
                    .map { resolveRelativeUrl(it.groupValues[1], currentUrl) }
                    .filter { it.isNotBlank() && !isBlocked(it) }
                    .forEach { iframeSrc ->
                        unwrapNestedUrls(iframeSrc).forEach { unwrapped ->
                            if (!isBlocked(unwrapped)) queue.addLast(unwrapped to currentUrl)
                        }
                    }

                if (subtitleCallback != null) {
                    try {
                        if (loadExtractor(currentUrl, currentReferer, subtitleCallback, callback)) {
                            found = true
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }

        return found
    }

    /**
     * Ponto de entrada único para usar no TokyvideoProvider ou na busca/fallback do AniTube
     */
    suspend fun extract(
        url: String,
        referer: String = "$defaultBaseUrl/",
        labelPrefix: String = "Player",
        sourceName: String = defaultSourceName,
        subtitleCallback: ((SubtitleFile) -> Unit)? = null,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val resolved = resolveRelativeUrl(url, defaultBaseUrl)
        if (resolved.isBlank() || isBlocked(resolved)) return false

        val emitted = mutableSetOf<String>()
        val visited = mutableSetOf<String>()

        if (emitIfPlayable(resolved, referer, sourceName, "$sourceName $labelPrefix", emitted, callback)) {
            return true
        }

        return extractFromProxy(
            proxyUrl = resolved,
            tabName = labelPrefix,
            referer = referer,
            name = sourceName,
            sourceName = sourceName,
            emitted = emitted,
            visited = visited,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }
}
