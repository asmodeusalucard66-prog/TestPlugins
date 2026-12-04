package com.example

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import java.security.MessageDigest
import org.jsoup.nodes.Element

class TokyvideoProvider : MainAPI() {
    override var mainUrl = "https://animesorion.cc"
    override var name = "Animes Orion"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val mobileUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to mobileUserAgent,
        "Referer" to "$mainUrl/"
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

    override val mainPage = mainPageOf(
        "$mainUrl/tag/animes-dublado/page/" to "Animes Dublados",
        "$mainUrl/tag/animes-legendado/page/" to "Animes Legendados",
        "$mainUrl/tag/filmes-dublado/page/" to "Filmes Dublados",
        "$mainUrl/tag/filmes-legendado/page/" to "Filmes Legendados"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val document = app.get(url, headers = defaultHeaders).document
        val home = document.select("article.item, div.items article, div.result-item article").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("div.data h3 a, div.title a, a[href*=/animes/], a[href*=/filmes/], a") ?: return null
        val href = fixUrl(link.attr("href"))
        if (!href.contains("/animes/") && !href.contains("/filmes/") && !href.contains("/episodios/")) return null

        val title = link.text().ifBlank { this.selectFirst("img")?.attr("alt") ?: "" }.trim()
        if (title.isBlank()) return null

        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = query.trim().replace(" ", "+")
        val document = app.get("$mainUrl/?s=$encoded", headers = defaultHeaders).document
        return document.select("div.result-item article, article.item, div.search-page article").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var targetUrl = url
        var document = app.get(targetUrl, headers = defaultHeaders).document

        if (targetUrl.contains("/episodios/")) {
            val seriesHref = document.selectFirst("div.pag_episodes a[href*=/animes/]")?.attr("href")
            if (!seriesHref.isNullOrBlank()) {
                targetUrl = fixUrl(seriesHref)
                document = app.get(targetUrl, headers = defaultHeaders).document
            }
        }

        val title = document.selectFirst("div.sheader div.data h1, h1")?.text()?.trim() ?: "Anime"
        val poster = fixUrlNull(
            document.selectFirst("div.sheader div.poster img")?.attr("src")
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot = document.selectFirst("#info div.wp-content p")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val episodes = mutableListOf<Episode>()
        document.select("#seasons div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li").forEach { li ->
                val a = li.selectFirst("div.episodiotitle a") ?: return@forEach
                val epUrl = fixUrl(a.attr("href"))
                val epName = a.text().trim()
                val epNumText = li.selectFirst("div.numerando")?.text()?.substringAfter("-")?.trim()?.toIntOrNull()
                val epThumb = fixUrlNull(li.selectFirst("div.imagen img")?.attr("src"))
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epNumText
                        this.posterUrl = epThumb
                    }
                )
            }
        }

        val finalEpisodes = episodes.ifEmpty {
            listOf(newEpisode(url) { this.name = title })
        }

        return newAnimeLoadResponse(title, targetUrl, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Dubbed, finalEpisodes)
        }
    }

    private fun isBlocked(url: String): Boolean =
        blockedHosts.any { host -> url.contains(host, ignoreCase = true) }

    private fun decodeUnicodeEscapes(text: String): String {
        return Regex("""\\u([0-9a-fA-F]{4})""").replace(text) { match ->
            try {
                match.groupValues[1].toInt(16).toChar().toString()
            } catch (_: Exception) {
                ""
            }
        }
    }

    private fun cleanEscapedUrl(raw: String): String {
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

    /**
     * Desembrulha camadas recursivas de URL-encode + Base64 (ex: myembed.biz/iframe.php?video_url=base64(base64(blogger)))
     */
    private fun unwrapNestedUrls(startUrl: String, maxDepth: Int = 5): List<String> {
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

        val headersToUse = customHeaders ?: (defaultHeaders + mapOf("Referer" to refererUrl))
        val effectiveReferer = headersToUse["Referer"] ?: refererUrl

        callback.invoke(
            newExtractorLink(
                source = this.name,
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

    private suspend fun inspectTextForStreams(
        text: String,
        refererUrl: String,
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
            if (emitIfPlayable(match.value, refererUrl, labelPrefix, emitted, callback)) {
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
            val match = Regex("""\[\s*\[\s*"wrb\.fr"\s*,\s*"[^"]*"\s*,\s*"(.+?)"\s*\]""", RegexOption.DOT_MATCHES_ALL)
                .find(cleaned)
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

    private suspend fun extractFromBloggerEmbed(
        bloggerUrl: String,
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, headers = defaultHeaders).document
        val emitted = mutableSetOf<String>()
        val visitedEmbeds = mutableSetOf<String>()
        var found = false

        val candidateEmbeds = mutableListOf<Pair<String, String>>()

        // 1. Iframes já presentes no HTML (ex: #source-player-1 .pframe iframe -> myembed.biz/serie/...)
        document.select("#dooplay_player_content iframe, div.pframe iframe, iframe[src]").forEach { iframe ->
            val src = fixUrlNull(iframe.attr("src")) ?: return@forEach
            if (!isBlocked(src)) {
                unwrapNestedUrls(src).forEach { unwrapped ->
                    if (!isBlocked(unwrapped)) candidateEmbeds.add(unwrapped to data)
                }
            }
        }

        // 2. Fallback AJAX apenas se a lista de players não tiver classe no_ajax
        val isNoAjax = document.selectFirst("#playeroptionsul")?.hasClass("no_ajax") == true
        val playerOptions = document.select("[id^=player-option-]")
        if (!isNoAjax && playerOptions.isNotEmpty()) {
            playerOptions.forEach { opt ->
                val postId = opt.attr("data-post")
                val nume = opt.attr("data-nume").ifBlank { "1" }
                val type = opt.attr("data-type").ifBlank { "tv" }
                if (!postId.isNullOrBlank()) {
                    try {
                        val ajaxResp = app.post(
                            "$mainUrl/wp-admin/admin-ajax.php",
                            data = mapOf(
                                "action" to "doo_player_ajax",
                                "post" to postId,
                                "nume" to nume,
                                "type" to type
                            ),
                            headers = defaultHeaders + mapOf("Referer" to data)
                        ).text
                        Regex("""https?://[^"'\s\\]+""").findAll(ajaxResp).forEach { match ->
                            val candidate = cleanEscapedUrl(match.value)
                            if (!isBlocked(candidate)) candidateEmbeds.add(candidate to data)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }

        var idx = 0
        val queue = ArrayDeque(candidateEmbeds.distinctBy { it.first })

        while (queue.isNotEmpty()) {
            val (embedUrl, refUrl) = queue.removeFirst()
            if (!visitedEmbeds.add(embedUrl) || isBlocked(embedUrl)) continue
            idx++
            val label = "$name Player $idx"

            // Se já desembrulhou direto para blogger.com/video.g, resolve na hora sem precisar baixar o HTML
            if (embedUrl.contains("blogger.com/video.g", ignoreCase = true)) {
                if (extractFromBloggerEmbed(embedUrl, label, emitted, callback)) {
                    found = true
                }
                continue
            }

            if (inspectTextForStreams(embedUrl, refUrl, label, emitted, callback)) {
                found = true
            }

            try {
                val embedHtml = app.get(
                    embedUrl,
                    headers = defaultHeaders + mapOf("Referer" to refUrl)
                ).text

                if (inspectTextForStreams(embedHtml, embedUrl, label, emitted, callback)) {
                    found = true
                }

                // Procura links do Blogger diretamente no HTML (inclusive escapados em JS)
                Regex("""https?:\\?/\\?/[^"'\s<>\\]*blogger\.com\\?/video\.g[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(embedHtml)
                    .forEach { m ->
                        val bUrl = cleanEscapedUrl(m.value)
                        if (extractFromBloggerEmbed(bUrl, label, emitted, callback)) {
                            found = true
                        }
                    }

                // Procura URLs com parâmetros video_url/url/src (ex: myembed.biz/iframe.php?video_url=...) e desembrulha todas as camadas Base64
                Regex("""(?:https?:\\?/\\?/[^"'\s<>\\]+)?[?&](?:video_url|url|src)=([^&"'<>\s\\]+)""", RegexOption.IGNORE_CASE)
                    .findAll(embedHtml)
                    .forEach { m ->
                        val rawMatch = cleanEscapedUrl(m.value)
                        val resolved = if (rawMatch.startsWith("http", ignoreCase = true)) {
                            rawMatch
                        } else {
                            val base = embedUrl.substringBefore("?").substringBeforeLast("/")
                            "$base/${rawMatch.trimStart('/')}"
                        }
                        unwrapNestedUrls(resolved).forEach { unwrapped ->
                            if (!isBlocked(unwrapped)) {
                                queue.addLast(unwrapped to embedUrl)
                            }
                        }
                    }

                // Procura qualquer <iframe src="..."> dentro do myembed.biz
                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(embedHtml)
                    .mapNotNull { fixUrlNull(it.groupValues[1]) }
                    .filterNot { isBlocked(it) }
                    .forEach { iframeSrc ->
                        unwrapNestedUrls(iframeSrc).forEach { unwrapped ->
                            if (!isBlocked(unwrapped)) {
                                queue.addLast(unwrapped to embedUrl)
                            }
                        }
                    }

                try {
                    if (loadExtractor(embedUrl, refUrl, subtitleCallback, callback)) {
                        found = true
                    }
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }

        return found
    }
}
