package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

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

    fun cleanEscapedText(raw: String): String {
        return raw
            .replace("&quot;", "\"")
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim()
            .trim('"')
            .trimEnd('\\')
    }

    fun extractVideoPlaybackUrls(html: String): List<String> {
        val cleaned = cleanEscapedText(html)
        val regex = Regex("""https?://[^\s"'<>\\]*googlevideo\.com/videoplayback[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

        return regex.findAll(cleaned)
            .map { cleanEscapedText(it.value) }
            .filter { it.startsWith("http") && !it.endsWith("\\") }
            .distinct()
            .sortedByDescending { url ->
                when {
                    url.contains("mime=video/mp4") || url.contains("itag=18") -> 2
                    url.contains("mime=video/3gpp") || url.contains("itag=13") -> 1
                    else -> 0
                }
            }
            .toList()
    }

    suspend fun extractFromBlogger(
        bloggerUrl: String,
        referer: String = "$defaultBaseUrl/",
        sourceName: String = defaultSourceName,
        labelPrefix: String = "Blogger",
        emitted: MutableSet<String> = mutableSetOf(),
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanEmbedUrl = cleanEscapedText(bloggerUrl)
        if (cleanEmbedUrl.isBlank() || !cleanEmbedUrl.startsWith("http")) return false

        return try {
            val html = app.get(
                cleanEmbedUrl,
                headers = mapOf(
                    "User-Agent" to mobileUserAgent,
                    "Referer" to referer
                )
            ).text

            val streamUrls = extractVideoPlaybackUrls(html)
            var foundAny = false

            streamUrls.forEachIndexed { idx, streamUrl ->
                if (!emitted.add(streamUrl)) return@forEachIndexed

                val qualityVal = when {
                    streamUrl.contains("itag=18") || streamUrl.contains("mime=video/mp4") -> Qualities.P360.value
                    streamUrl.contains("itag=13") || streamUrl.contains("mime=video/3gpp") -> Qualities.P144.value
                    else -> Qualities.Unknown.value
                }

                val tagLabel = when {
                    streamUrl.contains("itag=18") -> "MP4 360p"
                    streamUrl.contains("itag=13") -> "3GP"
                    else -> "Stream #${idx + 1}"
                }

                callback.invoke(
                    newExtractorLink(
                        source = sourceName,
                        name = "$labelPrefix ($tagLabel)",
                        url = streamUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://www.blogger.com/"
                        this.quality = qualityVal
                        this.headers = mapOf(
                            "User-Agent" to mobileUserAgent,
                            "Referer" to "https://www.blogger.com/"
                        )
                    }
                )
                foundAny = true
            }

            foundAny
        } catch (_: Exception) {
            false
        }
    }
}
