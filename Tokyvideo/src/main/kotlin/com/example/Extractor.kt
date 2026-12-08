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
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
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

    fun cleanEscapedText(raw: String): String {
        val decodedUnicode = Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) { match ->
            try {
                match.groupValues[1].toInt(16).toChar().toString()
            } catch (_: Exception) {
                ""
            }
        }
        var cleaned = decodedUnicode
            .replace("\\/", "/")
            .replace("\\\\", "\\")
            .replace("\\=", "=")
            .replace("\\&", "&")
            .replace("&amp;", "&")
            .trim()
        if (cleaned.endsWith("\\")) cleaned = cleaned.dropLast(1)
        return cleaned.trim('"', '\'')
    }

    fun isValidMediaUrl(url: String): Boolean {
        val clean = cleanEscapedText(url)
        if (clean.isBlank() || !clean.startsWith("http", ignoreCase = true) || isBlocked(clean)) {
            return false
        }
        return clean.contains("googlevideo.com/videoplayback", ignoreCase = true) ||
            clean.contains(".m3u8", ignoreCase = true) ||
            Regex("""\.mp4($|[?&])""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
    }

    fun extractVideoPlaybackUrls(text: String): List<String> {
        val cleanedText = cleanEscapedText(text)
        val regex = Regex(
            """https?://[^\s"'<>\\]+(?:googlevideo\.com/videoplayback[^\s"'<>\\]*|[^\s"'<>\\]*\.(?:mp4|m3u8)[^\s"'<>\\]*)""",
            RegexOption.IGNORE_CASE
        )
        return regex.findAll(cleanedText)
            .map { cleanEscapedText(it.value) }
            .filter { isValidMediaUrl(it) }
            .distinct()
            .toList()
    }

    private fun extractToken(url: String): String? =
        Regex("""token=([a-zA-Z0-9_\-]+)""").find(url)?.groupValues?.getOrNull(1)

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

    suspend fun extractFromBlogger(
        bloggerUrl: String,
        refererUrl: String = "https://playerflix.ink/",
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
                "f.req" to "%5B%5B%5B%22WcwnYd%22%2C%22%5B%5C%22$token%5C%22%2C%5C%22%5C%22%2C0%5D%22%2Cnull%2C%22generic%22%5D%5D%5D"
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
