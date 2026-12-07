package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

class MeusAnimesProvider : MainAPI() {
    override var mainUrl = "https://meusanimes.blog"
    override var name = "MeusAnimes"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,application/json,*/*;q=0.8",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private val doramasHosts = listOf(
        "https://serv01.meusdoramas.club",
        "https://serv2.meusdoramas.club",
        "https://meusdoramas.club"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/g/dublado/page/" to "Animes Dublados",
        "$mainUrl/g/legendado/page/" to "Animes Legendados",
        "$mainUrl/a/page/" to "Todos os Animes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val document = app.get(url, headers = baseHeaders).document
        val home = document.select("div.items article.item").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleElement = this.selectFirst("div.data h3 a, h3 a") ?: return null
        val title = titleElement.text().trim()
        val href = fixUrl(titleElement.attr("href"))
        val posterUrl = fixUrlNull(this.selectFirst("div.poster img, img")?.attr("src"))
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${query.replace(" ", "+")}"
        val document = app.get(url, headers = baseHeaders).document
        return document.select("div.result-item article, div.items article.item").mapNotNull {
            val link = it.selectFirst("div.details div.title a, div.data h3 a, h3 a") ?: return@mapNotNull null
            val title = link.text().trim()
            val href = fixUrl(link.attr("href"))
            val posterUrl = fixUrlNull(it.selectFirst("img")?.attr("src"))
            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = posterUrl
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = baseHeaders).document
        val title = document.selectFirst("div.sheader div.data h1")?.text()
            ?.replace("Online", "", ignoreCase = true)
            ?.trim() ?: "Anime"

        val ogImg = document.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        val posterImg = document.selectFirst("div.sheader div.poster img")?.attr("src") ?: ""
        val poster = fixUrlNull(ogImg.ifBlank { posterImg })

        val plot = document.selectFirst("div.single_tabs div.wp-content p, div.resumotemp div.wp-content p")?.text()?.trim()

        val episodes = mutableListOf<Episode>()
        document.select("div#seasons div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li").forEach { epItem ->
                val link = epItem.selectFirst("div.episodiotitle a") ?: return@forEach
                val epUrl = fixUrl(link.attr("href"))
                val epName = link.text().trim()
                val epThumb = fixUrlNull(epItem.selectFirst("div.imagen img")?.attr("src"))
                val numText = epItem.selectFirst("div.numerando")?.text() ?: ""
                val epNum = Regex("(\\d+)").findAll(numText).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epNum
                        this.posterUrl = epThumb
                    }
                )
            }
        }

        val dubStatus = if (title.contains("Dublado", true)) DubStatus.Dubbed else DubStatus.Subbed
        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(dubStatus, episodes)
        }
    }

    private fun cleanUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val normalized = raw
            .replace("&amp;", "&")
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u002F", "/")
            .trim()
            .trim('"', '\'', '\\', ',', ';', ')')

        if (
            normalized.isBlank() ||
            normalized.startsWith("blob:", true) ||
            normalized.startsWith("data:", true) ||
            normalized.startsWith("javascript:", true)
        ) {
            return null
        }

        return when {
            normalized.startsWith("http://", true) || normalized.startsWith("https://", true) -> normalized
            normalized.startsWith("//") -> "https:$normalized"
            normalized.startsWith("/") -> "${mainUrl.trimEnd('/')}$normalized"
            else -> fixUrl(normalized)
        }
    }

    private fun isBrokenBloggerEmbed(url: String): Boolean =
        url.contains("blogger.com/video.g", ignoreCase = true)

    private fun isHlsSegment(url: String): Boolean =
        Regex("""/seg-\d+[^/?#]*\.ts(?:[?#]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url)

    private fun isRumbleMp4(url: String): Boolean =
        Regex("""https?://[a-zA-Z0-9.-]*cdn\.rumble\.cloud[^\s"'<>\\]*\.mp4(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .containsMatchIn(url)

    private fun isDirectVideoUrl(url: String): Boolean {
        if (isBrokenBloggerEmbed(url) || isHlsSegment(url)) return false
        return isRumbleMp4(url) ||
            Regex("""\.(?:mp4|m3u8)(?:[?#&]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url) ||
            url.contains("googlevideo.com/videoplayback", ignoreCase = true)
    }

    private fun detectQuality(source: String, formatId: Int? = null): Int {
        if (formatId != null) {
            when (formatId) {
                37 -> return Qualities.P1080.value
                22 -> return Qualities.P720.value
                18 -> return Qualities.P360.value
            }
        }
        return when {
            source.contains("1080", true) -> Qualities.P1080.value
            source.contains("720", true) -> Qualities.P720.value
            source.contains("480", true) -> Qualities.P480.value
            source.contains("360", true) -> Qualities.P360.value
            else -> Qualities.P720.value
        }
    }

    private fun extractTmdbParams(url: String): Triple<String, String, String>? {
        val match = Regex("""(\d+)/(\d+)/(\d+)""").find(url) ?: return null
        return Triple(match.groupValues[1], match.groupValues[2], match.groupValues[3])
    }

    private fun extractMediaUrlsFromText(text: String): List<String> {
        if (text.isBlank()) return emptyList()

        val rumbleMatches = Regex(
            """https?://[a-zA-Z0-9.-]*cdn\.rumble\.cloud[^\s"'<>\\]*\.mp4(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        ).findAll(text).mapNotNull { cleanUrl(it.value) }

        val genericMediaMatches = Regex(
            """https?://[^\s"'<>\\]+(?:\.mp4|\.m3u8|googlevideo\.com/videoplayback)(?:[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        ).findAll(text).mapNotNull { cleanUrl(it.value) }

        return (rumbleMatches + genericMediaMatches)
            .filter { isDirectVideoUrl(it) }
            .distinct()
            .sortedByDescending { if (isRumbleMp4(it) || it.contains(".m3u8", true)) 1 else 0 }
            .toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = runCatching { app.get(data, headers = baseHeaders, timeout = 15) }.getOrNull() ?: return false
        val html = response.text
        val document = response.document

        val emittedUrls = linkedSetOf<String>()
        val candidates = linkedSetOf<String>()

        val options = document.select("ul#playeroptionsul li.dooplay_player_option, ul.playeroptions li, [data-post][data-nume]")
        for (opt in options) {
            val post = opt.attr("data-post").trim()
            val nume = opt.attr("data-nume").trim()
            val type = opt.attr("data-type").trim().ifBlank { "movie" }
            if (post.isBlank() || nume.equals("trailer", true)) continue

            val ajaxText = runCatching {
                app.post(
                    url = "$mainUrl/wp-admin/admin-ajax.php",
                    data = mapOf(
                        "action" to "doo_player_ajax",
                        "post" to post,
                        "nume" to nume,
                        "type" to type
                    ),
                    headers = baseHeaders + mapOf(
                        "Referer" to data,
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    timeout = 10
                ).text
            }.getOrNull().orEmpty()

            extractUrlsFromPayload(ajaxText).forEach { candidates.add(it) }
        }

        document.select("iframe[src], video source[src], source[src], video[src]").forEach { el ->
            cleanUrl(el.attr("src"))?.let { candidates.add(it) }
        }

        Regex(
            """https?://[^\s"'<>\\]+(?:meusdoramas\.club/[^\s"'<>\\]+|cdn\.rumble\.cloud[^\s"'<>\\]+|[^\s"'<>\\]+\.(?:mp4|m3u8)[^\s"'<>\\]*)""",
            RegexOption.IGNORE_CASE
        )
            .findAll(html)
            .mapNotNull { cleanUrl(it.value) }
            .filterNot { isBrokenBloggerEmbed(it) || isHlsSegment(it) }
            .forEach { candidates.add(it) }

        val orderedCandidates = candidates.sortedByDescending {
            when {
                isRumbleMp4(it) || it.contains(".m3u8", true) -> 3
                it.contains("meusdoramas.club", true) -> 2
                else -> 1
            }
        }

        for (rawCandidate in orderedCandidates.take(15)) {
            val startUrl = cleanUrl(rawCandidate) ?: continue
            if (isBrokenBloggerEmbed(startUrl)) continue
            resolveCandidate(startUrl, data, subtitleCallback, callback, emittedUrls)
        }

        return emittedUrls.isNotEmpty()
    }

    private fun extractUrlsFromPayload(payload: String): List<String> {
        if (payload.isBlank()) return emptyList()
        val results = mutableListOf<String>()

        val keyRegex = Regex(
            """["'](?:embed_url|embed|url|iframe|src|link|file|videoUrl|video_url|stream)["']\s*:\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        keyRegex.findAll(payload).forEach { match ->
            cleanUrl(match.groupValues[1])?.let {
                if (!isBrokenBloggerEmbed(it) && !isHlsSegment(it)) results.add(it)
            }
        }

        Jsoup.parse(payload).select("iframe[src], video source[src], source[src]").forEach { el ->
            cleanUrl(el.attr("src"))?.let {
                if (!isBrokenBloggerEmbed(it) && !isHlsSegment(it)) results.add(it)
            }
        }

        extractMediaUrlsFromText(payload).forEach { results.add(it) }

        return results.distinct()
    }

    private suspend fun resolveMeusDoramas(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emittedUrls: MutableSet<String>
    ): Boolean {
        val params = extractTmdbParams(embedUrl) ?: return false
        val (tmdb, season, episode) = params
        val effectiveReferer = embedUrl.ifBlank { "$mainUrl/" }
        var foundAny = false

        for (host in doramasHosts) {
            val apiUrl = "$host/posts/get-video.php?episode_number=$episode&season_number=$season&tmdb=$tmdb"
            val body = runCatching {
                app.get(
                    url = apiUrl,
                    referer = effectiveReferer,
                    headers = baseHeaders + mapOf("X-Requested-With" to "XMLHttpRequest"),
                    timeout = 10
                ).text
            }.getOrNull().orEmpty()

            if (body.isBlank()) continue

            val directFromBody = extractMediaUrlsFromText(body)
            for (stream in directFromBody) {
                if (emitVideoLink(stream, apiUrl, callback, emittedUrls)) {
                    foundAny = true
                }
            }

            val jsonVideoUrl = runCatching {
                val json = JSONObject(body)
                if (json.optBoolean("success", true)) cleanUrl(json.optString("videoUrl")) else null
            }.getOrNull()

            val extraUrls = Regex("""https?://[^\s"'<>\\]+""")
                .findAll(body)
                .mapNotNull { cleanUrl(it.value) }
                .filterNot {
                    isBrokenBloggerEmbed(it) ||
                        isHlsSegment(it) ||
                        it.endsWith(".js", true) ||
                        it.endsWith(".css", true) ||
                        it.endsWith(".svg", true) ||
                        it.endsWith(".png", true) ||
                        it.endsWith(".woff2", true)
                }
                .toList()

            val targets = buildList {
                jsonVideoUrl?.let { if (!isBrokenBloggerEmbed(it)) add(it) }
                addAll(extraUrls)
            }.distinct()

            for (targetUrl in targets) {
                if (resolveEmbedPage(targetUrl, apiUrl, subtitleCallback, callback, emittedUrls)) {
                    foundAny = true
                }
            }
        }
        return foundAny
    }

    private suspend fun resolveEmbedPage(
        targetUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emittedUrls: MutableSet<String>
    ): Boolean {
        if (isBrokenBloggerEmbed(targetUrl)) return false

        if (isDirectVideoUrl(targetUrl)) {
            return emitVideoLink(targetUrl, referer, callback, emittedUrls)
        }

        if (targetUrl.contains("blogger.com", ignoreCase = true)) {
            val bHtml = runCatching {
                app.get(targetUrl, referer = referer, headers = baseHeaders, timeout = 10).text
            }.getOrNull().orEmpty()
            return emitBloggerStreamsFromHtml(bHtml, targetUrl, callback, emittedUrls)
        }

        val embedHtml = runCatching {
            app.get(targetUrl, referer = referer, headers = baseHeaders, timeout = 12).text
        }.getOrNull().orEmpty()

        if (embedHtml.isNotBlank()) {
            val directStreams = extractMediaUrlsFromText(embedHtml)
            if (directStreams.isNotEmpty()) {
                var emitted = false
                for (stream in directStreams) {
                    if (emitVideoLink(stream, targetUrl, callback, emittedUrls)) {
                        emitted = true
                    }
                }
                if (emitted) return true
            }
        }

        return resolveCandidate(targetUrl, referer, subtitleCallback, callback, emittedUrls)
    }

    private suspend fun resolveCandidate(
        startUrl: String,
        initialReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emittedUrls: MutableSet<String>
    ): Boolean {
        if (isBrokenBloggerEmbed(startUrl)) return false

        var currentUrl = startUrl
        var currentReferer = initialReferer
        var emittedAny = false

        if (currentUrl.contains("meusdoramas.club", ignoreCase = true) && extractTmdbParams(currentUrl) != null) {
            if (resolveMeusDoramas(currentUrl, subtitleCallback, callback, emittedUrls)) {
                emittedAny = true
            }
        }

        if (isDirectVideoUrl(currentUrl)) {
            return emitVideoLink(currentUrl, currentReferer, callback, emittedUrls)
        }

        for (step in 0..5) {
            if (isBrokenBloggerEmbed(currentUrl)) break

            val res = runCatching {
                app.get(
                    url = currentUrl,
                    referer = currentReferer,
                    headers = baseHeaders,
                    allowRedirects = false
                )
            }.getOrNull() ?: break

            val location = res.headers["Location"] ?: res.headers["location"]
            if (!location.isNullOrBlank()) {
                val nextLoc = cleanUrl(location) ?: fixUrl(location)
                if (isBrokenBloggerEmbed(nextLoc)) break
                currentReferer = currentUrl
                currentUrl = nextLoc
                if (isDirectVideoUrl(currentUrl)) {
                    if (emitVideoLink(currentUrl, currentReferer, callback, emittedUrls)) {
                        emittedAny = true
                    }
                    break
                }
                continue
            }

            val body = res.text
            if (body.isBlank()) break

            val parsedDoc = Jsoup.parse(body, currentUrl)
            val sourceTagUrl = parsedDoc.selectFirst("video source[src], source[src]")
                ?.attr("src")
                ?.let { cleanUrl(it) }
            if (!sourceTagUrl.isNullOrBlank() && isDirectVideoUrl(sourceTagUrl)) {
                if (emitVideoLink(sourceTagUrl, currentUrl, callback, emittedUrls)) {
                    emittedAny = true
                }
            }

            val directStreams = extractMediaUrlsFromText(body)
            if (directStreams.isNotEmpty()) {
                for (stream in directStreams) {
                    if (emitVideoLink(stream, currentUrl, callback, emittedUrls)) {
                        emittedAny = true
                    }
                }
                if (emittedAny) return true
            }

            if (currentUrl.contains("blogger.com", ignoreCase = true)) {
                if (emitBloggerStreamsFromHtml(body, currentUrl, callback, emittedUrls)) {
                    return true
                }
            }

            val nextIframe = parsedDoc.selectFirst("iframe[src]")?.attr("src")?.let { cleanUrl(it) }
            if (!nextIframe.isNullOrBlank() && nextIframe != currentUrl && !isBrokenBloggerEmbed(nextIframe)) {
                currentReferer = currentUrl
                currentUrl = nextIframe
            } else {
                break
            }
        }

        if (emittedAny) return true
        return loadExtractor(currentUrl, currentReferer, subtitleCallback, callback)
    }

    private suspend fun emitVideoLink(
        videoUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        emittedUrls: MutableSet<String>
    ): Boolean {
        val clean = cleanUrl(videoUrl) ?: return false
        if (!isDirectVideoUrl(clean) || !emittedUrls.add(clean)) return false

        val isM3u8 = clean.contains(".m3u8", ignoreCase = true)
        val isRumble = isRumbleMp4(clean)
        val quality = detectQuality(clean)
        val ua = baseHeaders["User-Agent"] ?: ""

        val label = when {
            isRumble -> "${this.name} Rumble MP4"
            isM3u8 -> "${this.name} HLS"
            else -> "${this.name} MP4"
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = label,
                url = clean,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = quality
                this.headers = mapOf("User-Agent" to ua)
            }
        )
        return true
    }

    private suspend fun emitBloggerStreamsFromHtml(
        html: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        emittedUrls: MutableSet<String>
    ): Boolean {
        val ua = baseHeaders["User-Agent"] ?: ""
        val streamMatches = Regex(""""play_url"\s*:\s*"([^"]+)"[^}]+"format_id"\s*:\s*(\d+)""")
            .findAll(html)
            .toList()

        if (streamMatches.isNotEmpty()) {
            var emitted = false
            streamMatches.forEach { match ->
                val videoUrl = cleanUrl(match.groupValues[1]) ?: return@forEach
                if (isBrokenBloggerEmbed(videoUrl) || !emittedUrls.add(videoUrl)) return@forEach
                val formatId = match.groupValues[2].toIntOrNull()
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - GoogleVideo",
                        url = videoUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.quality = detectQuality(videoUrl, formatId)
                        this.headers = mapOf("User-Agent" to ua)
                    }
                )
                emitted = true
            }
            return emitted
        }

        val fallbackUrl = Regex("""https?://[^\s"'<>\\]+googlevideo\.com/videoplayback[^\s"'<>\\]*""")
            .find(html)
            ?.value
            ?.let { cleanUrl(it) }
            ?: return false

        if (isBrokenBloggerEmbed(fallbackUrl) || !emittedUrls.add(fallbackUrl)) return false

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} - GoogleVideo",
                url = fallbackUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = detectQuality(fallbackUrl)
                this.headers = mapOf("User-Agent" to ua)
            }
        )
        return true
    }
}
