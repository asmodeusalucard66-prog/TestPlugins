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
        &quot;Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36&quot;

    private const val BLOGGER_HOST = &quot;https://www.blogger.com&quot;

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
            .replace(&quot;\\u003d&quot;, &quot;=&quot;)
            .replace(&quot;\\u0026&quot;, &quot;&amp;&quot;)
            .replace(&quot;\\/&quot;, &quot;/&quot;)
            .replace(&quot;\\&amp;&quot;, &quot;&amp;&quot;)
            .replace(&quot;&amp;amp;&quot;, &quot;&amp;&quot;)
            .replace(&quot;\\\\&quot;, &quot;&quot;)
    }

    private fun qualityFromHeight(height: Int): Int = when {
        height &gt;= 1080 -&gt; Qualities.P1080.value
        height &gt;= 720 -&gt; Qualities.P720.value
        height &gt;= 480 -&gt; Qualities.P480.value
        height &gt;= 360 -&gt; Qualities.P360.value
        height &gt;= 240 -&gt; Qualities.P240.value
        else -&gt; Qualities.Unknown.value
    }

    private fun parseAjaxPlayJson(jsonText: String): List&lt;Pair&lt;String, Int&gt;&gt; {
        return try {
            val root = JSONObject(jsonText)
            if (!root.optBoolean(&quot;success&quot;, false)) return emptyList()
            val data = root.optJSONObject(&quot;data&quot;) ?: return emptyList()
            val playArray = data.optJSONArray(&quot;play&quot;) ?: return emptyList()
            val result = mutableListOf&lt;Pair&lt;String, Int&gt;&gt;()
            for (i in 0 until playArray.length()) {
                val item = playArray.optJSONObject(i) ?: continue
                val src = item.optString(&quot;src&quot;).trim()
                if (src.isBlank()) continue
                val size = item.optString(&quot;size&quot;)
                    .ifBlank { item.optInt(&quot;size&quot;, 720).toString() }
                    .replace(Regex(&quot;&quot;&quot;\D&quot;&quot;&quot;), &quot;&quot;)
                    .toIntOrNull() ?: 720
                result.add(src to size)
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseStreamsFromPayload(rawPayload: String): List&lt;Pair&lt;String, Int&gt;&gt; {
        val text = unescapeText(rawPayload)
        val found = linkedMapOf&lt;String, Int&gt;()

        val formatsMatch = Regex(&quot;&quot;&quot;&quot;formats&quot;\s*:\s*(\[[\s\S]*?\])&quot;&quot;&quot;).find(text)
        if (formatsMatch != null) {
            try {
                val arr = JSONArray(formatsMatch.groupValues[1])
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = unescapeText(obj.optString(&quot;url&quot;).trim())
                    if (!url.contains(&quot;googlevideo.com&quot;) || url.contains(&quot;sabr=1&quot;)) continue
                    val height = obj.optInt(&quot;height&quot;, 0)
                    val label = obj.optString(&quot;qualityLabel&quot;).replace(Regex(&quot;&quot;&quot;\D&quot;&quot;&quot;), &quot;&quot;).toIntOrNull() ?: 0
                    val quality = when {
                        height &gt; 0 -&gt; height
                        label &gt; 0 -&gt; label
                        else -&gt; 360
                    }
                    found[url] = quality
                }
            } catch (_: Exception) {
            }
        }

        val pbRegex = Regex(&quot;&quot;&quot;https?://[A-Za-z0-9.\-]*googlevideo\.com/videoplayback[^\s&quot;&#x27;&lt;&gt;\\]+&quot;&quot;&quot;)
        for (match in pbRegex.findAll(text)) {
            val cleanUrl = unescapeText(match.value).trimEnd(&#x27;,&#x27;, &#x27;]&#x27;, &#x27;}&#x27;, &#x27;&quot;&#x27;, &#x27;\&#x27;&#x27;)
            if (cleanUrl.contains(&quot;sabr=1&quot;)) continue
            val itag = Regex(&quot;&quot;&quot;[?&amp;]itag=(\d+)&quot;&quot;&quot;).find(cleanUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val quality = itagQualityMap[itag] ?: 720
            if (!found.containsKey(cleanUrl)) {
                found[cleanUrl] = quality
            }
        }

        return found.entries
            .sortedWith(
                compareByDescending&lt;Map.Entry&lt;String, Int&gt;&gt; {
                    it.key.contains(&quot;mime=video/mp4&quot;, ignoreCase = true) ||
                        it.key.contains(&quot;mime%3Dvideo%2Fmp4&quot;, ignoreCase = true)
                }.thenByDescending { it.value }
            )
            .map { it.key to it.value }
    }

    private suspend fun extractFromBloggerToken(
        bloggerPlayerUrl: String,
        episodeUrl: String,
        sourceName: String,
        labelPrefix: String,
        callback: (ExtractorLink) -&gt; Unit
    ): Boolean {
        val token = Regex(&quot;&quot;&quot;[?&amp;]token=([A-Za-z0-9_\-\.]+)&quot;&quot;&quot;)
            .find(bloggerPlayerUrl)?.groupValues?.getOrNull(1)
            ?: return false

        val videoPageUrl = &quot;$BLOGGER_HOST/video.g?token=$token&quot;
        val bloggerHtml = try {
            app.get(
                url = videoPageUrl,
                headers = mapOf(
                    &quot;Referer&quot; to episodeUrl,
                    &quot;User-Agent&quot; to DEFAULT_UA
                )
            ).text
        } catch (_: Exception) {
            &quot;&quot;
        }

        var streams = parseStreamsFromPayload(bloggerHtml)

        if (streams.isEmpty()) {
            val fSid = Regex(&quot;&quot;&quot;&quot;FdrFJe&quot;:&quot;([^&quot;]+)&quot;&quot;&quot;&quot;).find(bloggerHtml)?.groupValues?.getOrNull(1)
                ?: &quot;5934790836545119382&quot;
            val bl = Regex(&quot;&quot;&quot;&quot;cfb2h&quot;:&quot;([^&quot;]+)&quot;&quot;&quot;&quot;).find(bloggerHtml)?.groupValues?.getOrNull(1)
                ?: &quot;boq_bloggeruiserver_20261209.04_p0&quot;

            val reqId = (10000..99999).random()
            val batchPath = &quot;/_/BloggerVideoPlayerUi/data/batchexecute&quot;
            val apiUrl = &quot;$BLOGGER_HOST$batchPath?rpcids=WcwnYd&amp;source-path=%2Fvideo.g&amp;f.sid=$fSid&amp;bl=$bl&amp;hl=pt-BR&amp;_reqid=$reqId&amp;rt=c&quot;

            val batchResponse = try {
                app.post(
                    url = apiUrl,
                    headers = mapOf(
                        &quot;Content-Type&quot; to &quot;application/x-www-form-urlencoded;charset=UTF-8&quot;,
                        &quot;Origin&quot; to BLOGGER_HOST,
                        &quot;Referer&quot; to &quot;$BLOGGER_HOST/&quot;,
                        &quot;User-Agent&quot; to DEFAULT_UA,
                        &quot;X-Same-Domain&quot; to &quot;1&quot;
                    ),
                    data = mapOf(
                        &quot;f.req&quot; to &quot;&quot;&quot;[[[&quot;WcwnYd&quot;,&quot;[\&quot;$token\&quot;,\&quot;\&quot;,0]&quot;,null,&quot;generic&quot;]]]&quot;&quot;&quot;
                    )
                ).text
            } catch (_: Exception) {
                &quot;&quot;
            }

            if (batchResponse.isNotBlank()) {
                streams = parseStreamsFromPayload(batchResponse)
            }
        }

        if (streams.isEmpty()) return false

        val playbackHeaders = mapOf(
            &quot;User-Agent&quot; to DEFAULT_UA,
            &quot;Referer&quot; to &quot;$BLOGGER_HOST/&quot;,
            &quot;Origin&quot; to BLOGGER_HOST
        )

        var emittedAny = false
        for ((streamUrl, q) in streams.take(4)) {
            val qLabel = if (q &gt; 0) &quot; ${q}p&quot; else &quot;&quot;
            callback(
                newExtractorLink(
                    source = sourceName,
                    name = &quot;$labelPrefix$qLabel&quot;,
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = &quot;$BLOGGER_HOST/&quot;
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
        sourceName: String = &quot;Goyabu&quot;,
        labelPrefix: String = &quot;Goyabu&quot;,
        callback: (ExtractorLink) -&gt; Unit
    ): Boolean {
        val trimmed = playerUrlOrJson.trim()
        if (trimmed.isBlank()) return false

        if (trimmed.startsWith(&quot;{&quot;)) {
            val streams = parseAjaxPlayJson(trimmed).sortedByDescending { it.second }
            var emittedAny = false
            for ((videoUrl, size) in streams) {
                val linkType = if (videoUrl.contains(&quot;.m3u8&quot;, ignoreCase = true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(
                        source = sourceName,
                        name = &quot;$labelPrefix HD ${size}p&quot;,
                        url = videoUrl,
                        type = linkType
                    ) {
                        this.referer = episodeUrl
                        this.quality = qualityFromHeight(size)
                        this.headers = mapOf(
                            &quot;User-Agent&quot; to DEFAULT_UA,
                            &quot;Referer&quot; to episodeUrl
                        )
                    }
                )
                emittedAny = true
            }
            return emittedAny
        }

        if (trimmed.contains(&quot;blogger.com/video.g&quot;, ignoreCase = true)) {
            return extractFromBloggerToken(
                bloggerPlayerUrl = trimmed,
                episodeUrl = episodeUrl,
                sourceName = sourceName,
                labelPrefix = labelPrefix,
                callback = callback
            )
        }

        val linkType = if (trimmed.contains(&quot;.m3u8&quot;, ignoreCase = true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }

        callback(
            newExtractorLink(
                source = sourceName,
                name = &quot;$labelPrefix HD&quot;,
                url = trimmed,
                type = linkType
            ) {
                this.referer = episodeUrl
                this.quality = Qualities.P720.value
                this.headers = mapOf(
                    &quot;User-Agent&quot; to DEFAULT_UA,
                    &quot;Referer&quot; to episodeUrl
                )
            }
        )
        return true
    }
}
