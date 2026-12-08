package com.example

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import java.net.URLDecoder
import org.json.JSONObject
import org.jsoup.nodes.Element

class TokyvideoProvider : MainAPI() {
    override var mainUrl = "https://animesorion.cc"
    override var name = "Animes Orion"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val playerflixBaseUrl = "https://playerflix.ink"
    private val embedPlayer2MainUrl = "https://embedplayer2.xyz"
    private val mobileUserAgent =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to mobileUserAgent,
        "Referer" to "$mainUrl/"
    )

    private val extractor = Extractor(
        defaultBaseUrl = mainUrl,
        defaultSourceName = name
    )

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
        "cloudflareinsights.com"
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

    private fun decodeMaybeBase64OrUrl(raw: String): String {
        val urlDecoded = try {
            URLDecoder.decode(raw, "UTF-8").trim()
        } catch (_: Exception) {
            raw.trim()
        }
        if (urlDecoded.startsWith("http")) return urlDecoded

        val cleanedB64 = urlDecoded.replace('-', '+').replace('_', '/')
        val padded = cleanedB64 + "=".repeat((4 - cleanedB64.length % 4) % 4)
        return try {
            val decodedBytes = Base64.decode(padded, Base64.DEFAULT)
            String(decodedBytes, Charsets.UTF_8).trim()
        } catch (_: Exception) {
            urlDecoded
        }
    }

    private suspend fun unwrapProtectors(startUrl: String, initialReferer: String): Pair<String, String> {
        var currentUrl = startUrl
        var currentRef = initialReferer

        for (hop in 0..5) {
            val resp = try {
                app.get(
                    currentUrl,
                    headers = defaultHeaders + mapOf("Referer" to currentRef),
                    allowRedirects = false
                )
            } catch (_: Exception) {
                break
            }

            val location = resp.headers["Location"] ?: resp.headers["location"]
            if (!location.isNullOrBlank()) {
                currentRef = currentUrl
                currentUrl = fixUrl(location)
                continue
            }

            val html = resp.text

            if (currentUrl.contains("playerflix", true) ||
                currentUrl.contains("myembed", true) ||
                currentUrl.contains("embedplayer2", true) ||
                currentUrl.contains("blogger.com", true)
            ) {
                return currentUrl to currentRef
            }

            val jsRedirect = Regex(
                """(?:window\.)?location(?:\.href|\.replace)?\s*(?:=|\()\s*["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)

            if (!jsRedirect.isNullOrBlank() && !jsRedirect.startsWith("#")) {
                currentRef = currentUrl
                currentUrl = fixUrl(jsRedirect)
                continue
            }

            val metaRedirect = Regex(
                """http-equiv=["']refresh["'][^>]+url=([^"'>\s]+)""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)

            if (!metaRedirect.isNullOrBlank()) {
                currentRef = currentUrl
                currentUrl = fixUrl(metaRedirect)
                continue
            }

            val encodedLink = Regex("""[?&](?:url|link|go|to|r|u|d)=([A-Za-z0-9+/=_%-]+)""")
                .find(html)?.groupValues?.getOrNull(1)
            if (!encodedLink.isNullOrBlank()) {
                val decoded = decodeMaybeBase64OrUrl(encodedLink)
                if (decoded.startsWith("http") && !isBlocked(decoded)) {
                    currentRef = currentUrl
                    currentUrl = decoded
                    continue
                }
            }

            break
        }

        return currentUrl to currentRef
    }

    private data class AjaxQueryParams(
        val mediaType: String,
        val mediaId: String,
        val season: String,
        val episode: String,
        val pageUrl: String
    )

    private fun buildAjaxQueries(combinedText: String): List<AjaxQueryParams> {
        val queries = linkedMapOf<String, AjaxQueryParams>()

        val serieMatch = Regex("""(?:playerflix\.ink|playerflix\.link|myembed\.biz)/serie/([^/?#]+)/(\d+)/(\d+)""")
            .findAll(combinedText)
        serieMatch.forEach { m ->
            val (id, s, ep) = m.destructured
            val key = "tv:$id:$s:$ep"
            queries.putIfAbsent(
                key,
                AjaxQueryParams("tv", id, s, ep, "$playerflixBaseUrl/serie/$id/$s/$ep")
            )
        }

        val filmeMatch = Regex("""(?:playerflix\.ink|playerflix\.link|myembed\.biz)/filme/([^/?#]+)""")
            .findAll(combinedText)
        filmeMatch.forEach { m ->
            val id = m.groupValues[1]
            val key = "movie:$id:null:null"
            queries.putIfAbsent(
                key,
                AjaxQueryParams("movie", id, "null", "null", "$playerflixBaseUrl/filme/$id")
            )
        }

        val imdbMatches = Regex("""(tt\d+)""").findAll(combinedText).map { it.value }.distinct()
        val sParam = Regex("""[?&]season=([^&"'\s]+)""").find(combinedText)?.groupValues?.getOrNull(1) ?: "null"
        val epParam = Regex("""[?&]episode=([^&"'\s]+)""").find(combinedText)?.groupValues?.getOrNull(1) ?: "null"
        val inferredType = if (sParam != "null" || epParam != "null") "tv" else "movie"

        imdbMatches.forEach { ttId ->
            val key = "$inferredType:$ttId:$sParam:$epParam"
            queries.putIfAbsent(
                key,
                AjaxQueryParams(inferredType, ttId, sParam, epParam, "$playerflixBaseUrl/")
            )
        }

        return queries.values.toList()
    }

    private suspend fun fetchPlayerflixEmbeds(
        episodeUrl: String,
        htmlText: String,
        discoveredUrls: List<String>
    ): List<String> {
        val embeds = linkedSetOf<String>()
        val combinedText = buildString {
            append(episodeUrl)
            append(" ")
            append(htmlText)
            discoveredUrls.forEach { append(" ").append(it) }
        }

        for (q in buildAjaxQueries(combinedText)) {
            val ajaxUrl =
                "$playerflixBaseUrl/inc/Ajax.php?type=${q.mediaType}&id=${q.mediaId}&season=${q.season}&episode=${q.episode}"

            try {
                runCatching {
                    app.get(
                        q.pageUrl,
                        headers = defaultHeaders + mapOf("Referer" to "https://myembed.biz/")
                    )
                }

                val resp = app.get(
                    ajaxUrl,
                    headers = defaultHeaders + mapOf(
                        "Referer" to q.pageUrl,
                        "Origin" to playerflixBaseUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    )
                ).text

                val cleanedResp = extractor.cleanEscapedText(resp)

                Regex("""https?://[^\s"'<>\\]*blogger\.com/video\.g[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(cleanedResp)
                    .forEach { embeds.add(extractor.cleanEscapedText(it.value)) }

                val root = runCatching { JSONObject(cleanedResp) }.getOrNull()
                val options = root?.optJSONObject("data")?.optJSONArray("options")
                if (options != null) {
                    val ptBrEmbeds = mutableListOf<String>()
                    val otherEmbeds = mutableListOf<String>()

                    for (i in 0 until options.length()) {
                        val item = options.optJSONObject(i) ?: continue
                        val embedUrl = item.optString("embed")
                            .replace("\\/", "/")
                            .trim()
                        if (embedUrl.isBlank() || embedUrl.equals("null", ignoreCase = true) || isBlocked(embedUrl)) {
                            continue
                        }
                        val lang = item.optString("lang")
                        if (lang.equals("pt-br", ignoreCase = true)) {
                            ptBrEmbeds.add(embedUrl)
                        } else {
                            otherEmbeds.add(embedUrl)
                        }
                    }

                    embeds.addAll(ptBrEmbeds)
                    embeds.addAll(otherEmbeds)
                }

                Regex("""https?://[^\s"'<>\\]*embedplayer2\.xyz/video[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(cleanedResp)
                    .forEach { m ->
                        val eUrl = m.value.replace("\\/", "/").trim()
                        if (!isBlocked(eUrl)) embeds.add(eUrl)
                    }
            } catch (_: Exception) {
            }
        }

        return embeds.toList()
    }

    private fun collectCookies(response: NiceResponse): MutableMap<String, String> {
        val map = response.cookies.toMutableMap()
        response.headers.values("Set-Cookie").forEach { rawCookie ->
            val pair = rawCookie.substringBefore(";").trim()
            val eqIdx = pair.indexOf('=')
            if (eqIdx > 0) {
                val k = pair.substring(0, eqIdx).trim()
                val v = pair.substring(eqIdx + 1).trim()
                if (k.isNotEmpty()) map[k] = v
            }
        }
        return map
    }

    private fun extractOrigin(url: String): String {
        val match = Regex("""^(https?://[^/]+)""").find(url)
        return match?.value ?: embedPlayer2MainUrl
    }

    private fun extractHashFromEmbed(embedUrl: String): String? {
        val cleaned = embedUrl.substringBefore("?").trimEnd('/')
        return cleaned.substringAfterLast("/").takeIf { it.isNotBlank() }
    }

    private fun normalizeStreamUrl(raw: String, baseHost: String): String {
        val clean = raw.trim().replace("\\/", "/")
        return when {
            clean.startsWith("http://") || clean.startsWith("https://") -> clean
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("/") -> "$baseHost$clean"
            else -> "$baseHost/$clean"
        }
    }

    private fun extractFvsVideoUrls(body: String, baseHost: String): List<String> {
        val results = linkedSetOf<String>()
        val unescaped = body.trim().replace("\\/", "/")
        if (unescaped.isEmpty()) return emptyList()

        runCatching {
            val obj = JSONObject(unescaped)
            val keys = listOf(
                "videoSource",
                "securedLink",
                "file",
                "src",
                "url",
                "stream",
                "hls",
                "master"
            )
            keys.forEach { key ->
                val v = obj.optString(key)
                if (v.isNotBlank() && !v.equals("null", ignoreCase = true)) {
                    results.add(normalizeStreamUrl(v, baseHost))
                }
            }

            val sources = obj.optJSONArray("sources")
            if (sources != null) {
                for (i in 0 until sources.length()) {
                    when (val s = sources.opt(i)) {
                        is String -> if (s.isNotBlank() && !s.equals("null", ignoreCase = true)) {
                            results.add(normalizeStreamUrl(s, baseHost))
                        }
                        is JSONObject -> {
                            val f = s.optString("file")
                                .ifBlank { s.optString("url") }
                                .ifBlank { s.optString("videoSource") }
                                .ifBlank { s.optString("securedLink") }
                            if (f.isNotBlank() && !f.equals("null", ignoreCase = true)) {
                                results.add(normalizeStreamUrl(f, baseHost))
                            }
                        }
                    }
                }
            }
        }

        val absRegex = Regex(
            """https?://[^\s"'<>\\]+(?:\.m3u8|master\.txt|\.mp4|/cdn/hls/|/m3/)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE
        )
        absRegex.findAll(unescaped).forEach { results.add(it.value) }

        val relRegex = Regex(
            """/(?:cdn/hls/|m3/)[^\s"'<>\\]+""",
            RegexOption.IGNORE_CASE
        )
        relRegex.findAll(unescaped).forEach { results.add(normalizeStreamUrl(it.value, baseHost)) }

        return results.toList()
    }

    private suspend fun extractFromEmbedPlayer2(
        embedUrl: String,
        refUrl: String,
        label: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHash = extractHashFromEmbed(embedUrl) ?: return false
        val baseHost = extractOrigin(embedUrl)
        val effectiveRef = refUrl.takeIf { it.isNotBlank() } ?: "$playerflixBaseUrl/"

        val embedResp = app.get(
            url = embedUrl,
            headers = mapOf(
                "User-Agent" to mobileUserAgent,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7",
                "Referer" to effectiveRef
            ),
            allowRedirects = true
        )

        val cookiesMap = collectCookies(embedResp)
        val cookieHeader = cookiesMap.entries.joinToString("; ") { "${it.key}=${it.value}" }

        val getVideoUrl = "$baseHost/player/index.php?data=$embedHash&do=getVideo"
        val postHeaders = mutableMapOf(
            "User-Agent" to mobileUserAgent,
            "Accept" to "*/*",
            "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7",
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to baseHost,
            "Referer" to embedUrl,
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        ).apply {
            if (cookieHeader.isNotEmpty()) put("Cookie", cookieHeader)
        }

        val videoResp = app.post(
            url = getVideoUrl,
            headers = postHeaders,
            data = mapOf(
                "hash" to embedHash,
                "r" to effectiveRef
            )
        )

        val candidates = linkedSetOf<String>()
        candidates.addAll(extractFvsVideoUrls(videoResp.text, baseHost))
        candidates.addAll(extractor.extractVideoPlaybackUrls(embedResp.text))

        val playbackHeaders = mutableMapOf(
            "User-Agent" to mobileUserAgent,
            "Referer" to embedUrl,
            "Origin" to baseHost
        ).apply {
            if (cookieHeader.isNotEmpty()) put("Cookie", cookieHeader)
        }

        var anyFound = false
        for (streamUrl in candidates) {
            if (emitted.add(streamUrl)) {
                val isHls = streamUrl.contains(".m3u8", ignoreCase = true) ||
                    streamUrl.contains("master.txt", ignoreCase = true) ||
                    streamUrl.contains("/hls/", ignoreCase = true) ||
                    streamUrl.contains("/m3/", ignoreCase = true)

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = if (isHls) "$label HLS (Interno)" else "$label (Interno)",
                        url = streamUrl,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = embedUrl
                        this.headers = playbackHeaders
                        this.quality = Qualities.Unknown.value
                    }
                )
                anyFound = true
            }
        }
        return anyFound
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data, headers = defaultHeaders)
        val rawHtml = response.text
        val document = response.document
        val emitted = mutableSetOf<String>()
        val visitedEmbeds = mutableSetOf<String>()
        var found = false

        val candidateEmbeds = mutableListOf<Pair<String, String>>()
        val discoveredUrls = mutableListOf<String>()

        document.select("#dooplay_player_content iframe, div.pframe iframe, iframe[src]").forEach { iframe ->
            val src = fixUrlNull(iframe.attr("src")) ?: return@forEach
            discoveredUrls.add(src)
            if (!isBlocked(src)) {
                candidateEmbeds.add(src to data)
            }
            val decodedParam = Regex("""[?&](?:video_url|url|src)=([^&"'<>\s]+)""", RegexOption.IGNORE_CASE)
                .find(src)?.groupValues?.getOrNull(1)
                ?.let { decodeMaybeBase64OrUrl(it) }
                ?.let { fixUrlNull(it) }
            if (!decodedParam.isNullOrBlank()) {
                discoveredUrls.add(decodedParam)
                if (!isBlocked(decodedParam)) {
                    candidateEmbeds.add(decodedParam to src)
                }
            }
        }

        if (candidateEmbeds.isEmpty()) {
            val postId = document.selectFirst("#player-option-1")?.attr("data-post")
            val nume = document.selectFirst("#player-option-1")?.attr("data-nume") ?: "1"
            val type = document.selectFirst("#player-option-1")?.attr("data-type") ?: "tv"
            if (!postId.isNullOrBlank()) {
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
                    val candidate = extractor.cleanEscapedText(match.value)
                    discoveredUrls.add(candidate)
                    if (!isBlocked(candidate)) candidateEmbeds.add(candidate to data)
                }
            }
        }

        fetchPlayerflixEmbeds(data, rawHtml, discoveredUrls).forEach { eUrl ->
            if (!isBlocked(eUrl)) candidateEmbeds.add(eUrl to "$playerflixBaseUrl/")
        }

        val queue = ArrayDeque(candidateEmbeds.distinctBy { it.first })
        var idx = 0

        while (queue.isNotEmpty()) {
            val (rawEmbedUrl, rawRefUrl) = queue.removeFirst()
            val (unwrappedUrl, refUrl) = unwrapProtectors(
                extractor.cleanEscapedText(rawEmbedUrl),
                rawRefUrl
            )
            val cleanedEmbed = extractor.cleanEscapedText(unwrappedUrl)
            if (!visitedEmbeds.add(cleanedEmbed) || isBlocked(cleanedEmbed)) continue
            idx++
            val label = "$name Player $idx"

            if (cleanedEmbed.contains("blogger.com/video.g", ignoreCase = true)) {
                if (extractor.extractFromBlogger(cleanedEmbed, refUrl, name, label, emitted, callback)) {
                    found = true
                }
                continue
            }

            if (cleanedEmbed.contains("embedplayer2.xyz/video", ignoreCase = true)) {
                if (extractFromEmbedPlayer2(cleanedEmbed, refUrl, label, emitted, callback)) {
                    found = true
                }
                continue
            }

            try {
                val embedResp = app.get(cleanedEmbed, headers = defaultHeaders + mapOf("Referer" to refUrl))
                val embedHtml = embedResp.text

                fetchPlayerflixEmbeds(cleanedEmbed, embedHtml, discoveredUrls).forEach { eUrl ->
                    if (!isBlocked(eUrl)) {
                        queue.addLast(eUrl to cleanedEmbed)
                    }
                }

                Regex("""https?://[^\s"'<>\\]*blogger\.com/video\.g[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(extractor.cleanEscapedText(embedHtml))
                    .forEach { m ->
                        val bUrl = extractor.cleanEscapedText(m.value)
                        if (extractor.extractFromBlogger(bUrl, cleanedEmbed, name, label, emitted, callback)) {
                            found = true
                        }
                    }

                extractor.extractVideoPlaybackUrls(embedHtml).forEach { streamUrl ->
                    if (emitted.add(streamUrl)) {
                        val linkType = if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        }
                        val finalReferer = if (
                            streamUrl.contains("googlevideo.com", ignoreCase = true) ||
                            streamUrl.contains("blogger.com", ignoreCase = true)
                        ) {
                            "https://blogger.com"
                        } else {
                            cleanedEmbed
                        }
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = label,
                                url = streamUrl,
                                type = linkType
                            ) {
                                this.referer = finalReferer
                                this.headers = defaultHeaders + mapOf("Referer" to finalReferer)
                            }
                        )
                        found = true
                    }
                }

                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(embedHtml)
                    .mapNotNull { fixUrlNull(it.groupValues[1]) }
                    .filterNot { isBlocked(it) }
                    .forEach { nestedUrl ->
                        queue.addLast(nestedUrl to cleanedEmbed)
                    }

                try {
                    if (loadExtractor(cleanedEmbed, refUrl, subtitleCallback, callback)) {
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
