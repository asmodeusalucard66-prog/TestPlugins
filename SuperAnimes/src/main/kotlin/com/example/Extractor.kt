package com.example

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class Extractor(
    private val defaultBaseUrl: String = "https://www.gashita.info",
    private val defaultSourceName: String = "Gashita"
) {
    private val mobileUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private val gashitaOrigin = "https://www.gashita.info"
    private val gashitaReferer = "https://www.gashita.info/"
    private val adblockEndpoint = "https://ads.animeyabu.net/adblock2.php"
    private val taboolaScriptUrl = "https://cdn.taboola.com/libtrc/unipkg/tfa.js"

    @Volatile
    private var cachedTaboolaPayload: String? = null

    private val defaultHeaders = mapOf(
        "User-Agent" to mobileUserAgent,
        "Referer" to gashitaReferer,
        "Origin" to gashitaOrigin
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

    fun cleanEscapedText(raw: String): String {
        val decodedUnicode = Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) { match ->
            try {
                match.groupValues[1].toInt(16).toChar().toString()
            } catch (_: Exception) {
                ""
            }
        }
        var cleaned = decodedUnicode
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("\\/", "/")
            .replace("\\\\", "\\")
            .replace("\\=", "=")
            .replace("\\&", "&")
            .trim()
        if (cleaned.endsWith("\\")) cleaned = cleaned.dropLast(1)
        return cleaned.trim('"', '\'')
    }

    fun isValidMediaUrl(url: String): Boolean {
        val clean = cleanEscapedText(url)
        if (clean.isBlank() || !clean.startsWith("http", ignoreCase = true) || isBlocked(clean)) {
            return false
        }
        return clean.contains("r2.cloudflarestorage.com", ignoreCase = true) ||
            clean.contains("googlevideo.com/videoplayback", ignoreCase = true) ||
            clean.contains(".m3u8", ignoreCase = true) ||
            Regex("""\.mp4($|[?&])""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
    }

    fun extractVideoPlaybackUrls(text: String): List<String> {
        val cleanedText = cleanEscapedText(text)
        val regex = Regex(
            """https?://[^\s"'<>\\]+(?:r2\.cloudflarestorage\.com[^\s"'<>\\]*|googlevideo\.com/videoplayback[^\s"'<>\\]*|[^\s"'<>\\]*\.(?:mp4|m3u8)[^\s"'<>\\]*)""",
            RegexOption.IGNORE_CASE
        )
        return regex.findAll(cleanedText)
            .map { cleanEscapedText(it.value) }
            .filter { isValidMediaUrl(it) }
            .distinct()
            .toList()
    }

    fun extractPosterFromHtmlOrUrl(sourceUrl: String?, html: String?): String? {
        val combined = listOfNotNull(sourceUrl, html)
            .joinToString("\n") { cleanEscapedText(it) }
        val playerMatch = Regex("""https?://[^\s"'<>\\]*playerricas\.php[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
            .find(combined)?.value ?: return null
        return parseQueryParams(playerMatch)["img"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractToken(url: String): String? =
        Regex("""(?:[?&]token=|wmsAuthSign=)([^&"'#\s]+)""").find(url)?.groupValues?.getOrNull(1)

    private fun extractVideoId(url: String): String =
        Regex("""id=([a-f0-9]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
            ?: "picasacid"

    private fun extractItag(url: String): Int {
        val match = Regex("""itag(?:=|%3D|\\u003d)(\d+)""", RegexOption.IGNORE_CASE).find(url)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 18
    }

    private fun extractGoogleJson(response: String): String {
        val withoutPrefix = response.replace(Regex("""^\)\]\}'\s*\n?"""), "")
        val match = Regex(
            """\[\s*\[\s*"wrb\.fr"\s*,\s*"[^"]*"\s*,\s*"(.+?)"\s*\]""",
            RegexOption.DOT_MATCHES_ALL
        ).find(withoutPrefix)
        return if (match != null) cleanEscapedText(match.groupValues[1]) else withoutPrefix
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

    private fun qualityLabel(quality: Int): String = when (quality) {
        Qualities.P1080.value -> "1080p"
        Qualities.P720.value -> "720p"
        Qualities.P480.value -> "480p"
        Qualities.P360.value -> "360p"
        else -> "${quality}p"
    }

    suspend fun extractFromGashita(
        sourceUrl: String?,
        cachedHtml: String? = null,
        sourceName: String = defaultSourceName,
        labelPrefix: String = "$defaultSourceName Player",
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val html = when {
            !cachedHtml.isNullOrBlank() -> cachedHtml
            !sourceUrl.isNullOrBlank() && !sourceUrl.contains("playerricas.php", ignoreCase = true) ->
                runCatching { fetchTextWithRetry("GET", sourceUrl, null, gashitaReferer, null) }.getOrDefault("")
            else -> ""
        }

        val cleanedCombined = listOfNotNull(sourceUrl, html.takeIf { it.isNotBlank() })
            .joinToString("\n") { cleanEscapedText(it) }

        val playerUrl = findPlayerUrl(cleanedCombined)
        var r2Emitted = false

        if (playerUrl != null) {
            val params = parseQueryParams(playerUrl)
            val baseR2Url = params["url"]?.trim()?.let { cleanEscapedText(it) }.orEmpty()
            val mediaName = params["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: "R2 MP4"

            if (baseR2Url.isNotEmpty() && !isBlocked(baseR2Url)) {
                val signedSuffix = fetchAdblockSignatureSuffix(baseR2Url)
                val finalR2Url = appendQueryOrSignature(baseR2Url, signedSuffix)

                if (isValidMediaUrl(finalR2Url) && emitted.add(finalR2Url)) {
                    val isHls = finalR2Url.contains(".m3u8", ignoreCase = true)
                    val tag = if (signedSuffix.isNotBlank()) "Assinado" else if (isHls) "HLS" else "MP4"
                    callback.invoke(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix ($mediaName - $tag)",
                            url = finalR2Url,
                            type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = gashitaReferer
                            this.headers = defaultHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    r2Emitted = true
                }
            }
        }

        // Só recorre ao fallback HLS se o R2 principal não foi emitido e o link HLS for real/acessível
        if (!r2Emitted) {
            val fallbackHls = extractFallbackHls(cleanedCombined)
            if (fallbackHls != null &&
                !fallbackHls.contains("anivideo.fun", ignoreCase = true) &&
                isValidMediaUrl(fallbackHls) &&
                isReachableMedia(fallbackHls) &&
                emitted.add(fallbackHls)
            ) {
                callback.invoke(
                    newExtractorLink(
                        source = sourceName,
                        name = "$labelPrefix (HLS)",
                        url = fallbackHls,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = gashitaReferer
                        this.headers = defaultHeaders
                        this.quality = Qualities.Unknown.value
                    }
                )
                return@withContext true
            }
        }

        r2Emitted
    }

    private fun findPlayerUrl(text: String): String? {
        Regex("""<iframe[^>]+id=["']content1["'][^>]+src=["']([^"']+)["']""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(text)?.groupValues?.getOrNull(1)?.let { src ->
                val cleaned = cleanEscapedText(src)
                if (cleaned.contains("playerricas.php", ignoreCase = true)) return cleaned
            }

        return Regex("""https?://[^\s"'<>\\]*playerricas\.php[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
            .find(text)?.value
    }

    private fun extractFallbackHls(text: String): String? {
        Regex("""https?://[^\s"'<>\\]*videohls\.php\?[^\s"'<>\\\s]*\bd=([^&"'<>\\\s]+)""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.let { encoded ->
                val decoded = runCatching { URLDecoder.decode(cleanEscapedText(encoded), "UTF-8") }.getOrNull()
                if (!decoded.isNullOrBlank()) return decoded
            }

        return Regex("""https?://[^\s"'<>\\]+\.m3u8(?:[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .find(text)?.value
    }

    private suspend fun getTaboolaPayload(): String {
        cachedTaboolaPayload?.let { if (it.isNotBlank()) return it }
        val script = runCatching {
            fetchTextWithRetry("GET", taboolaScriptUrl, null, gashitaReferer, null)
        }.getOrDefault("")
        if (script.isNotBlank()) {
            cachedTaboolaPayload = script
        }
        return script
    }

    private suspend fun fetchAdblockSignatureSuffix(targetR2Url: String): String {
        return runCatching {
            val tfaContent = getTaboolaPayload()
            if (tfaContent.isBlank()) return@runCatching ""

            // Etapa 1: POST com payload do tfa.js para obter ?wmsAuthSign=...
            val postBody = buildString {
                append("category=").append(encode("client"))
                append("&type=").append(encode("previus"))
                append("&ad=").append(encode(tfaContent))
                append("&vid=").append(encode(targetR2Url))
            }
            val postResp = fetchTextWithRetry(
                method = "POST",
                urlStr = adblockEndpoint,
                body = postBody,
                referer = gashitaReferer,
                origin = gashitaOrigin
            )
            val wmsToken = extractPublicidadeValue(postResp)
            if (wmsToken.isBlank()) return@runCatching ""

            // Etapa 2: GET com token + url base R2 para obter a query assinada (X-Amz-Signature)
            val getUrl = "$adblockEndpoint?token=${encode(wmsToken)}&url=${encode(targetR2Url)}"
            val getResp = fetchTextWithRetry(
                method = "GET",
                urlStr = getUrl,
                body = null,
                referer = gashitaReferer,
                origin = gashitaOrigin
            )
            val signedQuery = extractPublicidadeValue(getResp)
            if (isValidSignatureSuffix(signedQuery)) {
                signedQuery.trim().removePrefix("?").removePrefix("&")
            } else {
                ""
            }
        }.getOrDefault("")
    }

    private fun extractPublicidadeValue(rawResponse: String?): String {
        if (rawResponse.isNullOrBlank()) return ""
        val clean = cleanEscapedText(rawResponse)
        return Regex(""""publicidade"\s*:\s*"([^"]+)"""")
            .find(clean)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            .orEmpty()
    }

    private fun isValidSignatureSuffix(suffix: String): Boolean {
        val cleaned = suffix.trim().removePrefix("?").removePrefix("&")
        if (cleaned.isEmpty()) return false
        return cleaned.contains("X-Amz-", ignoreCase = true) ||
            cleaned.contains("wmsAuthSign", ignoreCase = true) ||
            cleaned.contains("AwsAuthSig", ignoreCase = true) ||
            cleaned.contains("token=", ignoreCase = true) ||
            cleaned.contains("signature=", ignoreCase = true)
    }

    private fun appendQueryOrSignature(baseUrl: String, suffix: String): String {
        val cleaned = suffix.trim().removePrefix("?").removePrefix("&")
        if (cleaned.isEmpty() || !isValidSignatureSuffix(cleaned)) return baseUrl
        val sep = if (baseUrl.contains("?")) "&" else "?"
        return "$baseUrl$sep$cleaned"
    }

    private fun isReachableMedia(mediaUrl: String): Boolean {
        return runCatching {
            val conn = (URL(mediaUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("User-Agent", mobileUserAgent)
                setRequestProperty("Referer", gashitaReferer)
                setRequestProperty("Origin", gashitaOrigin)
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399 || code == 405
        }.getOrDefault(false)
    }

    private suspend fun fetchTextWithRetry(
        method: String,
        urlStr: String,
        body: String?,
        referer: String?,
        origin: String?,
        retries: Int = 1
    ): String {
        var lastError: Throwable? = null
        for (attempt in 0..retries) {
            try {
                return httpRequest(method, urlStr, body, referer, origin)
            } catch (err: Throwable) {
                lastError = err
                if (attempt < retries) {
                    delay(250L)
                }
            }
        }
        throw lastError ?: IllegalStateException("Falha na requisição para $urlStr")
    }

    private fun httpRequest(
        method: String,
        urlStr: String,
        body: String?,
        referer: String?,
        origin: String?
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", mobileUserAgent)
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
            if (!origin.isNullOrBlank()) setRequestProperty("Origin", origin)
        }

        if (method.equals("POST", ignoreCase = true)) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            conn.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                writer.write(body.orEmpty())
                writer.flush()
            }
        }

        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream ?: return ""
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText().trim() }
    }

    private fun parseQueryParams(fullUrl: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        runCatching {
            val rawQuery = URL(fullUrl).rawQuery ?: return@runCatching
            for (pair in rawQuery.split("&")) {
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                    val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    map[k] = v
                }
            }
        }
        return map
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    suspend fun extractFromBlogger(
        bloggerUrl: String,
        refererUrl: String = gashitaReferer,
        sourceName: String = defaultSourceName,
        labelPrefix: String = "$defaultSourceName Player",
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanedBloggerUrl = cleanEscapedText(bloggerUrl)
        val token = extractToken(cleanedBloggerUrl) ?: return false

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
                "referer" to refererUrl.ifBlank { "https://www.blogger.com/" },
                "user-agent" to mobileUserAgent
            )

            val body = mapOf(
                "f.req" to """[[["WcwnYd","[\"$token\",\"\",0]",null,"generic"]]]"""
            )

            val respText = app.post(url = apiUrl, headers = headers, data = body).text
            val jsonData = extractGoogleJson(respText)

            val foundStreams = mutableListOf<Pair<String, Int>>()

            Regex("""\"((?:https?:\\/\\/)?[^"]+?googlevideo[^"]+?)\",\[(\d+)\]""")
                .findAll(jsonData)
                .forEach { m ->
                    val rawLink = cleanEscapedText(m.groupValues[1])
                    val fullLink = if (rawLink.startsWith("http", ignoreCase = true)) rawLink else "https://$rawLink"
                    val itag = m.groupValues[2].toIntOrNull() ?: extractItag(fullLink)
                    foundStreams.add(fullLink to itag)
                }

            if (foundStreams.isEmpty()) {
                Regex("""https?:\\?/\\?/[^"'\s\\]+?googlevideo[^"'\s\\]+""")
                    .findAll(jsonData)
                    .forEach { m ->
                        val rawLink = cleanEscapedText(m.value)
                        val fullLink = if (rawLink.startsWith("http", ignoreCase = true)) rawLink else "https://$rawLink"
                        foundStreams.add(fullLink to extractItag(fullLink))
                    }
            }

            val orderedStreams = foundStreams
                .distinctBy { it.second }
                .sortedBy { (_, itag) ->
                    val idx = qualityOrder.indexOf(itag)
                    if (idx == -1) Int.MAX_VALUE else idx
                }

            var anyEmitted = false
            val timestamp = System.currentTimeMillis()
            val streamHeaders = mapOf(
                "Referer" to "https://blogger.com",
                "User-Agent" to mobileUserAgent,
                "Accept" to "*/*",
                "Range" to "bytes=0-"
            )

            orderedStreams.forEach { (baseUrl, itag) ->
                val videoId = extractVideoId(baseUrl)
                val cpn = generateCpn(token, videoId, timestamp)
                val sep = if (baseUrl.contains("?")) "&" else "?"
                val finalUrl = "$baseUrl${sep}cpn=$cpn&c=WEB_EMBEDDED_PLAYER&cver=1.20260224.08.00"

                if (!isValidMediaUrl(finalUrl) || !emitted.add(finalUrl)) return@forEach

                val quality = itagQualityMap[itag] ?: Qualities.P360.value
                val qName = qualityLabel(quality)

                callback.invoke(
                    newExtractorLink(
                        source = sourceName,
                        name = "$labelPrefix ($qName)",
                        url = finalUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://blogger.com"
                        this.headers = streamHeaders
                        this.quality = quality
                    }
                )
                anyEmitted = true
            }

            anyEmitted
        } catch (_: Exception) {
            false
        }
    }
}
