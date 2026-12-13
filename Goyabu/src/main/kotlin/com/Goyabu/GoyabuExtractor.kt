package com.Goyabu

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

object GoyabuExtractor {

    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun unescapeBloggerText(raw: String): String {
        return raw
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\/", "/")
    }

    private fun decodeBase64ReversedUrl(encoded: String): String? {
        val clean = encoded.trim()
        if (clean.isBlank()) return null
        return try {
            val decoded = String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
            decoded.reversed().takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractBloggerVideoUrl(html: String): String? {
        val unescaped = unescapeBloggerText(html)

        val directRegex = Regex("""https?://(?:www\.)?blogger\.com/video\.g\?token=[A-Za-z0-9_\-\.]+""")
        directRegex.find(unescaped)?.value?.let { return it }

        val tokenRegexes = listOf(
            Regex(""""blogger_token"\s*:\s*"([^"]+)""""),
            Regex("""blogger_token['"]?\s*[:=]\s*['"]([^'"]+)['"]""")
        )
        for (regex in tokenRegexes) {
            val token = regex.find(unescaped)?.groupValues?.getOrNull(1)?.trim()
            if (!token.isNullOrBlank()) {
                return "https://www.blogger.com/video.g?token=$token"
            }
        }

        val encryptedRegex = Regex("""data-blogger-url-encrypted\s*=\s*["']([^"']+)["']""")
        val encrypted = encryptedRegex.find(unescaped)?.groupValues?.getOrNull(1).orEmpty()
        val decrypted = decodeBase64ReversedUrl(encrypted)
        if (!decrypted.isNullOrBlank()) {
            if (decrypted.contains("video.g?token=")) return decrypted
            Regex("""token=([A-Za-z0-9_\-\.]+)""").find(decrypted)?.groupValues?.getOrNull(1)?.let {
                return "https://www.blogger.com/video.g?token=$it"
            }
        }

        return null
    }

    private fun extractDirectMp4Urls(html: String): List<String> {
        val unescaped = unescapeBloggerText(html)
        return Regex("""https?://[^\s"'<>\\]+\.mp4(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.value }
            .distinct()
            .toList()
    }

    private fun parseVideoPlaybackFromBloggerHtml(bloggerHtml: String): List<Pair<String, Int>> {
        val text = unescapeBloggerText(bloggerHtml)
        val found = linkedMapOf<String, Int>()

        // 1. Tenta extrair de streamingData.formats (JSON embutido no HTML do video.g)
        val formatsMatch = Regex(""""formats"\s*:\s*(\[[\s\S]*?\])""").find(text)
        if (formatsMatch != null) {
            try {
                val arr = org.json.JSONArray(formatsMatch.groupValues[1])
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url").trim()
                    if (!url.contains("googlevideo.com/videoplayback")) continue
                    val mime = obj.optString("mimeType")
                    val height = obj.optInt("height", 0)
                    val label = obj.optString("qualityLabel").replace(Regex("""\D"""), "").toIntOrNull() ?: 0
                    val quality = when {
                        height > 0 -> height
                        label > 0 -> label
                        mime.contains("mp4", ignoreCase = true) -> 360
                        else -> 0
                    }
                    found[url] = quality
                }
            } catch (_: Exception) {
                // Continua para o fallback por regex
            }
        }

        // 2. Fallback por regex nos URLs googlevideo.com/videoplayback
        val pbRegex = Regex("""https?://[A-Za-z0-9.\-]*googlevideo\.com/videoplayback[^\s"'<>\\]+""")
        for (match in pbRegex.findAll(text)) {
            val cleanUrl = unescapeBloggerText(match.value)
                .replace("&quot;", "")
                .trimEnd(',', ']', '}', '"', '\'')
            val quality = when {
                cleanUrl.contains("itag=22") -> 720
                cleanUrl.contains("itag=18") -> 360
                cleanUrl.contains("itag=35") -> 480
                cleanUrl.contains("itag=34") -> 360
                cleanUrl.contains("itag=5") -> 240
                cleanUrl.contains("itag=13") -> 144
                else -> 0
            }
            if (!found.containsKey(cleanUrl)) {
                found[cleanUrl] = quality
            }
        }

        // Prioriza video/mp4 e maior qualidade conhecida
        return found.entries
            .sortedWith(
                compareByDescending> {
                    it.key.contains("mime=video/mp4", ignoreCase = true) ||
                        it.key.contains("mime%3Dvideo%2Fmp4", ignoreCase = true)
                }.thenByDescending { it.value }
            )
            .map { it.key to it.value }
    }

    private fun isCloudflareChallenge(html: String): Boolean {
        return html.contains("Just a moment...", ignoreCase = true) ||
            html.contains("challenges.cloudflare.com", ignoreCase = true)
    }

    suspend fun extractVideoLinks(
        episodeUrl: String,
        sourceName: String = "Goyabu",
        labelPrefix: String = "Goyabu",
        cfKiller: CloudflareKiller = CloudflareKiller(),
        cookieHeader: String? = null,
        callback: suspend (ExtractorLink) -> Unit
    ): Boolean {
        val uri = URI(episodeUrl)
        val baseUrl = "${uri.scheme}://${uri.host}"

        val pageHeaders = mutableMapOf(
            "Referer" to "$baseUrl/",
            "User-Agent" to DEFAULT_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8"
        ).apply {
            if (!cookieHeader.isNullOrBlank()) put("Cookie", cookieHeader)
        }

        val episodeResponse = withTimeoutOrNull(15_000L) {
            try {
                app.get(
                    url = episodeUrl,
                    headers = pageHeaders,
                    interceptor = cfKiller
                )
            } catch (_: Exception) {
                null
            }
        } ?: return false

        val episodeHtml = episodeResponse.text
        if (episodeHtml.isBlank() || isCloudflareChallenge(episodeHtml)) {
            return false
        }

        var emittedAny = false

        // 1. Fluxo Blogger (video.g?token=... -> googlevideo.com/videoplayback)
        val bloggerVideoUrl = extractBloggerVideoUrl(episodeHtml)
        if (!bloggerVideoUrl.isNullOrBlank()) {
            val bloggerHeaders = mapOf(
                "Referer" to "$baseUrl/",
                "User-Agent" to DEFAULT_UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "pt-BR,pt;q=0.9"
            )

            val bloggerHtml = withTimeoutOrNull(15_000L) {
                try {
                    app.get(
                        url = bloggerVideoUrl,
                        headers = bloggerHeaders
                    ).text
                } catch (_: Exception) {
                    ""
                }
            }.orEmpty()

            if (bloggerHtml.isNotBlank()) {
                val streams = parseVideoPlaybackFromBloggerHtml(bloggerHtml)
                for ((streamUrl, q) in streams.take(3)) {
                    val qualityValue = when {
                        q >= 1080 -> Qualities.P1080.value
                        q >= 720 -> Qualities.P720.value
                        q >= 480 -> Qualities.P480.value
                        q >= 360 -> Qualities.P360.value
                        q >= 240 -> Qualities.P240.value
                        else -> Qualities.Unknown.value
                    }
                    val qLabel = if (q > 0) " ${q}p" else ""
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix Blogger$qLabel",
                            url = streamUrl,
                            isM3u8 = streamUrl.contains(".m3u8", ignoreCase = true)
                        ) {
                            this.referer = "https://www.blogger.com/"
                            this.quality = qualityValue
                        }
                    )
                    emittedAny = true
                }
            }
        }

        // 2. Fallback para links diretos .mp4 encontrados na página do episódio
        if (!emittedAny) {
            val mp4Links = extractDirectMp4Urls(episodeHtml)
            for (mp4Url in mp4Links) {
                callback(
                    newExtractorLink(
                        source = sourceName,
                        name = "$labelPrefix MP4",
                        url = mp4Url,
                        isM3u8 = false
                    ) {
                        this.referer = episodeUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
                emittedAny = true
            }
        }

        return emittedAny
    }
}
