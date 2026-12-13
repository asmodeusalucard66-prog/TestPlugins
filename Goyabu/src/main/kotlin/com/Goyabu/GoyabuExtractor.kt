package com.Goyabu

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject

object GoyabuExtractor {
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun unescapeText(raw: String): String {
        return raw
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\/", "/")
    }

    private fun qualityFromHeight(height: Int): Int = when {
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        height >= 240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }

    private fun parseAjaxPlayJson(jsonText: String): List<Pair<String, Int>> {
        return try {
            val root = JSONObject(jsonText)
            if (!root.optBoolean("success", false)) return emptyList()
            val data = root.optJSONObject("data") ?: return emptyList()
            val playArray = data.optJSONArray("play") ?: return emptyList()
            val result = mutableListOf<Pair<String, Int>>()
            for (i in 0 until playArray.length()) {
                val item = playArray.optJSONObject(i) ?: continue
                val src = item.optString("src").trim()
                if (src.isBlank()) continue
                val size = item.optString("size")
                    .ifBlank { item.optInt("size", 720).toString() }
                    .replace(Regex("""\D"""), "")
                    .toIntOrNull() ?: 720
                result.add(src to size)
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseStreamsFromBloggerHtml(bloggerHtml: String): List<Pair<String, Int>> {
        val text = unescapeText(bloggerHtml)
        val found = linkedMapOf<String, Int>()

        val formatsMatch = Regex(""""formats"\s*:\s*(\[[\s\S]*?\])""").find(text)
        if (formatsMatch != null) {
            try {
                val arr = JSONArray(formatsMatch.groupValues[1])
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = unescapeText(obj.optString("url").trim())
                    if (!url.contains("https://googlevideo.com")) continue
                    if (url.contains("sabr=1")) continue
                    val mime = obj.optString("mimeType")
                    val height = obj.optInt("height", 0)
                    val label = obj.optString("qualityLabel")
                        .replace(Regex("""\D"""), "")
                        .toIntOrNull() ?: 0
                    val quality = when {
                        height > 0 -> height
                        label > 0 -> label
                        mime.contains("mp4", ignoreCase = true) -> 360
                        else -> 0
                    }
                    found[url] = quality
                }
            } catch (_: Exception) {
            }
        }

        val pbRegex = Regex("""https?://[A-Za-z0-9.\-]*googlevideo\.com/videoplayback[^\s"'<>\\]+""")
        for (match in pbRegex.findAll(text)) {
            val cleanUrl = unescapeText(match.value)
                .trimEnd(',', ']', '}', '"', '\'')
            if (cleanUrl.contains("sabr=1")) continue
            val quality = when {
                cleanUrl.contains("itag=37") -> 1080
                cleanUrl.contains("itag=22") -> 720
                cleanUrl.contains("itag=59") || cleanUrl.contains("itag=35") -> 480
                cleanUrl.contains("itag=18") || cleanUrl.contains("itag=34") -> 360
                cleanUrl.contains("itag=5") -> 240
                cleanUrl.contains("itag=13") -> 144
                else -> 0
            }
            if (!found.containsKey(cleanUrl)) {
                found[cleanUrl] = quality
            }
        }

        return found.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> {
                    it.key.contains("mime=video/mp4", ignoreCase = true) ||
                        it.key.contains("mime%3Dvideo%2Fmp4", ignoreCase = true)
                }.thenByDescending { it.value }
            )
            .map { it.key to it.value }
    }

    suspend fun extractFromPlayer(
        playerUrlOrJson: String,
        episodeUrl: String,
        sourceName: String = "Goyabu",
        labelPrefix: String = "Goyabu",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val trimmed = playerUrlOrJson.trim()
        if (trimmed.isBlank()) return false

        val playbackHeaders = mapOf(
            "User-Agent" to DEFAULT_UA,
            "Referer" to "https://blogger.com",
            "Origin" to "https://blogger.com"
        )

        var emittedAny = false

        if (trimmed.startsWith("{")) {
            val streams = parseAjaxPlayJson(trimmed).sortedByDescending { it.second }
            for ((videoUrl, size) in streams) {
                val linkType = if (videoUrl.contains(".m3u8", ignoreCase = true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(
                        source = sourceName,
                        name = "$labelPrefix HD ${size}p",
                        url = videoUrl,
                        type = linkType
                    ) {
                        this.referer = episodeUrl
                        this.quality = qualityFromHeight(size)
                        this.headers = mapOf(
                            "User-Agent" to DEFAULT_UA,
                            "Referer" to episodeUrl
                        )
                    }
                )
                emittedAny = true
            }
            return emittedAny
        }

        if (trimmed.contains("https://blogger.com", ignoreCase = true)) {
            val bloggerHtml = try {
                app.get(
                    url = trimmed,
                    headers = mapOf(
                        "Referer" to episodeUrl,
                        "User-Agent" to DEFAULT_UA,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Accept-Language" to "pt-BR,pt;q=0.9"
                    )
                ).text
            } catch (_: Exception) {
                ""
            }

            if (bloggerHtml.isNotBlank()) {
                val streams = parseStreamsFromBloggerHtml(bloggerHtml)
                for ((streamUrl, q) in streams.take(3)) {
                    val qLabel = if (q > 0) " ${q}p" else ""
                    val linkType = if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    }
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix HD$qLabel",
                            url = streamUrl,
                            type = linkType
                        ) {
                            this.referer = "https://blogger.com"
                            this.quality = qualityFromHeight(q)
                            this.headers = playbackHeaders
                        }
                    )
                    emittedAny = true
                }
            }
            return emittedAny
        }

        val linkType = if (trimmed.contains(".m3u8", ignoreCase = true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }
        callback(
            newExtractorLink(
                source = sourceName,
                name = "$labelPrefix HD",
                url = trimmed,
                type = linkType
            ) {
                this.referer = episodeUrl
                this.quality = Qualities.P720.value
                this.headers = mapOf(
                    "User-Agent" to DEFAULT_UA,
                    "Referer" to episodeUrl
                )
            }
        )
        return true
    }
}
