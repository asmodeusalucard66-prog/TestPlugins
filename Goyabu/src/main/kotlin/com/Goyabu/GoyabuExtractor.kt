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
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val BLOGGER_HOST = "https://www.blogger.com"

    private val itagQualityMap = mapOf(
        18 to 360,
        59 to 480,
        35 to 480,
        22 to 720,
        37 to 1080,
        38 to 2160
    )

    private fun unescapeText(raw: String): String {
        return raw
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("\\&", "&")
            .replace("&amp;", "&")
            .replace("\\\\", "")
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

    private fun parseStreamsFromPayload(rawPayload: String): List<Pair<String, Int>> {
        val text = unescapeText(rawPayload)
        val found = linkedMapOf<String, Int>()

        val formatsMatch = Regex(""""formats"\s*:\s*(\[[\s\S]*?\])""").find(text)
        if (formatsMatch != null) {
            try {
                val arr = JSONArray(formatsMatch.groupValues[1])
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = unescapeText(obj.optString("url").trim())
                    if (!url.contains("googlevideo.com") || url.contains("sabr=1")) continue
                    val height = obj.optInt("height", 0)
                    val label = obj.optString("qualityLabel").replace(Regex("""\D"""), "").toIntOrNull() ?: 0
                    val quality = when {
                        height > 0 -> height
                        label > 0 -> label
                        else -> 360
                    }
                    found[url] = quality
                }
            } catch (_: Exception) {
            }
        }

        val pbRegex = Regex("""https?://[A-Za-z0-9.\-]*googlevideo\.com/videoplayback[^\s"&#x27;<>\\]+""")
        for (match in pbRegex.findAll(text)) {
            val cleanUrl = unescapeText(match.value).trimEnd(&#x27;,&#x27;, &#x27;]&#x27;, &#x27;}&#x27;, &#x27;"&#x27;, &#x27;\&#x27;&#x27;)
            if (cleanUrl.contains("sabr=1")) continue
            val itag = Regex("""[?&]itag=(\d+)""").find(cleanUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val quality = itagQualityMap[itag] ?: 720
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

    private suspend fun extractFromBloggerToken(
        bloggerPlayerUrl: String,
        episodeUrl: String,
        sourceName: String,
        labelPrefix: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val token = Regex("""[?&]token=([A-Za-z0-9_\-\.]+)""")
            .find(bloggerPlayerUrl)?.groupValues?.getOrNull(1)
            ?: return false

        val videoPageUrl = "$BLOGGER_HOST/video.g?token=$token"
        val bloggerHtml = try {
            app.get(
                url = videoPageUrl,
                headers = mapOf(
                    "Referer" to episodeUrl,
                    "User-Agent" to DEFAULT_UA
                )
            ).text
        } catch (_: Exception) {
            ""
        }

        var streams = parseStreamsFromPayload(bloggerHtml)

        if (streams.isEmpty()) {
            val fSid = Regex(""""FdrFJe":"([^"]+)"""").find(bloggerHtml)?.groupValues?.getOrNull(1)
                ?: "5934790836545119382"
            val bl = Regex(""""cfb2h":"([^"]+)"""").find(bloggerHtml)?.groupValues?.getOrNull(1)
                ?: "boq_bloggeruiserver_20261209.04_p0"

            val reqId = (10000..99999).random()
            val batchPath = "/_/BloggerVideoPlayerUi/data/batchexecute"
            val apiUrl = "$BLOGGER_HOST$batchPath?rpcids=WcwnYd&source-path=%2Fvideo.g&f.sid=$fSid&bl=$bl&hl=pt-BR&_reqid=$reqId&rt=c"

            val batchResponse = try {
                app.post(
                    url = apiUrl,
                    headers = mapOf(
                        "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                        "Origin" to BLOGGER_HOST,
                        "Referer" to "$BLOGGER_HOST/",
                        "User-Agent" to DEFAULT_UA,
                        "X-Same-Domain" to "1"
                    ),
                    data = mapOf(
                        "f.req" to """[[["WcwnYd","[\"$token\",\"\",0]",null,"generic"]]]"""
                    )
                ).text
            } catch (_: Exception) {
                ""
            }

            if (batchResponse.isNotBlank()) {
                streams = parseStreamsFromPayload(batchResponse)
            }
        }

        if (streams.isEmpty()) return false

        val playbackHeaders = mapOf(
            "User-Agent" to DEFAULT_UA,
            "Referer" to "$BLOGGER_HOST/",
            "Origin" to BLOGGER_HOST
        )

        var emittedAny = false
        for ((streamUrl, q) in streams.take(4)) {
            val qLabel = if (q > 0) " ${q}p" else ""
            callback(
                newExtractorLink(
                    source = sourceName,
                    name = "$labelPrefix$qLabel",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$BLOGGER_HOST/"
                    this.quality = qualityFromHeight(q)
                    this.headers = playbackHeaders
                }
            )
            emittedAny = true
        }

        return emittedAny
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

        if (trimmed.startsWith("{")) {
            val streams = parseAjaxPlayJson(trimmed).sortedByDescending { it.second }
            var emittedAny = false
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

        if (trimmed.contains("blogger.com/video.g", ignoreCase = true)) {
            return extractFromBloggerToken(
                bloggerPlayerUrl = trimmed,
                episodeUrl = episodeUrl,
                sourceName = sourceName,
                labelPrefix = labelPrefix,
                callback = callback
            )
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
