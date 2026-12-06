package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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
            .trim()
            .trim('"', '\'')
        if (normalized.isBlank()) return null
        return when {
            normalized.startsWith("http://", true) || normalized.startsWith("https://", true) -> normalized
            normalized.startsWith("//") -> "https:$normalized"
            normalized.startsWith("/") -> "${mainUrl.trimEnd('/')}$normalized"
            else -> fixUrl(normalized)
        }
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

    private fun isDirectVideoUrl(url: String): Boolean =
        url.contains(".mp4", ignoreCase = true) ||
            url.contains(".m3u8", ignoreCase = true) ||
            url.contains("remote_control.php", ignoreCase = true) ||
            url.contains("googlevideo.com/videoplayback", ignoreCase = true)

    private fun extractTmdbParams(url: String): Triple<String, String, String>? {
        val match = Regex("""(\d+)/(\d+)/(\d+)""").find(url) ?: return null
        return Triple(match.groupValues[1], match.groupValues[2], match.groupValues[3])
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
            """https?://[^\s"'<>\\]+(?:meusdoramas\.club/[^\s"'<>\\]+|blogger\.com/video\.g\?[^\s"'<>\\]+|filevideo1\.com/remote_control\.php[^\s"'<>\\]+|[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*)""",
            RegexOption.IGNORE_CASE
        )
            .findAll(html)
            .mapNotNull { cleanUrl(it.value) }
            .forEach { candidates.add(it) }

        var found = false
        for (rawCandidate in candidates.take(15)) {
            val startUrl = cleanUrl(rawCandidate) ?: continue
            if (resolveCandidate(startUrl, data, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }

    private fun extractUrlsFromPayload(payload: String): List<String> {
        if (payload.isBlank()) return emptyList()
        val results = mutableListOf<String>()

        val keyRegex = Regex("""["'](?:embed_url|embed|url|iframe|src|link)["']\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        keyRegex.findAll(payload).forEach { match ->
            cleanUrl(match.groupValues[1])?.let { results.add(it) }
        }

        Jsoup.parse(payload).select("iframe[src], video source[src], source[src]").forEach { el ->
            cleanUrl(el.attr("src"))?.let { results.add(it) }
        }

        return results
    }

    private suspend fun resolveMeusDoramas(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val params = extractTmdbParams(embedUrl) ?: return false
        val (tmdb, season, episode) = params
        var anyFound = false
        val effectiveReferer = embedUrl.ifBlank { "$mainUrl/" }

        val hosts = listOf(
            "https://serv01.meusdoramas.club",
            "https://serv2.meusdoramas.club",
            "https://meusdoramas.club"
        )

        for (host in hosts) {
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

            val urlsInBody = Regex("""https?://[^\s"'<>\\]+""")
                .findAll(body)
                .mapNotNull { cleanUrl(it.value) }
                .filterNot {
                    it.endsWith(".js", true) ||
                        it.endsWith(".css", true) ||
                        it.endsWith(".svg", true) ||
                        it.endsWith(".png", true)
                }
                .distinct()
                .toList()

            for (foundUrl in urlsInBody) {
                when {
                    foundUrl.contains("blogger.com", ignoreCase = true) -> {
                        val bHtml = runCatching {
                            app.get(foundUrl, referer = effectiveReferer, headers = baseHeaders, timeout = 10).text
                        }.getOrNull().orEmpty()
                        if (emitBloggerStreamsFromHtml(bHtml, foundUrl, callback)) anyFound = true
                    }
                    foundUrl.contains("video.meusdoramas.club", ignoreCase = true) -> {
                        val playerHtml = runCatching {
                            app.get(foundUrl, referer = effectiveReferer, headers = baseHeaders, timeout = 10).text
                        }.getOrNull().orEmpty()

                        val directMatch = Regex(
                            """(?:file|src|url)\s*[:=]\s*["']?(https?://[^\s"'<>\\]+(?:filevideo1\.com/remote_control\.php[^\s"'<>\\]*|[^\s"'<>\\]*\.(?:mp4|m3u8)[^\s"'<>\\]*))""",
                            RegexOption.IGNORE_CASE
                        ).find(playerHtml)?.groupValues?.getOrNull(1)?.let { cleanUrl(it) }
                            ?: Regex(
                                """https?://[^\s"'<>\\]*(?:filevideo1\.com/remote_control\.php[^\s"'<>\\]*|[^\s"'<>\\]*\.(?:mp4|m3u8)[^\s"'<>\\]*)""",
                                RegexOption.IGNORE_CASE
                            ).find(playerHtml)?.value?.let { cleanUrl(it) }

                        if (!directMatch.isNullOrBlank() && emitVideoLink(directMatch, foundUrl, callback)) {
                            anyFound = true
                        } else if (resolveCandidate(foundUrl, effectiveReferer, subtitleCallback, callback)) {
                            anyFound = true
                        }
                    }
                    isDirectVideoUrl(foundUrl) -> {
                        val ref = if (foundUrl.contains("uqload", true)) "https://uqload.vc/" else effectiveReferer
                        if (emitVideoLink(foundUrl, ref, callback)) anyFound = true
                    }
                    else -> {
                        if (resolveCandidate(foundUrl, effectiveReferer, subtitleCallback, callback)) anyFound = true
                    }
                }
            }
        }
        return anyFound
    }

    private suspend fun resolveCandidate(
        startUrl: String,
        initialReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var currentUrl = startUrl
        var currentReferer = initialReferer

        if (currentUrl.contains("meusdoramas.club", ignoreCase = true) && extractTmdbParams(currentUrl) != null) {
            if (resolveMeusDoramas(currentUrl, subtitleCallback, callback)) return true
        }

        if (isDirectVideoUrl(currentUrl)) {
            val ref = if (currentUrl.contains("uqload", true)) "https://uqload.vc/" else currentReferer
            return emitVideoLink(currentUrl, ref, callback)
        }

        for (step in 0..5) {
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
                currentReferer = currentUrl
                currentUrl = cleanUrl(location) ?: fixUrl(location)
                if (isDirectVideoUrl(currentUrl)) {
                    return emitVideoLink(currentUrl, currentReferer, callback)
                }
                continue
            }

            val body = res.text
            if (body.isBlank()) break

            val parsedDoc = Jsoup.parse(body, currentUrl)
            val sourceTagUrl = parsedDoc.selectFirst("video source[src], source[src]")
                ?.attr("src")
                ?.let { cleanUrl(it) }
            if (!sourceTagUrl.isNullOrBlank()) {
                return emitVideoLink(sourceTagUrl, currentUrl, callback)
            }

            val directInHtml = Regex(
                """https?://[^\s"'<>\\]*(?:filevideo1\.com/remote_control\.php[^\s"'<>\\]*|[^\s"'<>\\]*\.(?:mp4|m3u8)[^\s"'<>\\]*)""",
                RegexOption.IGNORE_CASE
            )
                .find(body)
                ?.value
                ?.let { cleanUrl(it) }
            if (!directInHtml.isNullOrBlank()) {
                return emitVideoLink(directInHtml, currentUrl, callback)
            }

            if (currentUrl.contains("blogger.com/video.g", ignoreCase = true) || currentUrl.contains("blogger.com", ignoreCase = true)) {
                if (emitBloggerStreamsFromHtml(body, currentUrl, callback)) {
                    return true
                }
            }

            val nextIframe = parsedDoc.selectFirst("iframe[src]")?.attr("src")?.let { cleanUrl(it) }
            if (!nextIframe.isNullOrBlank() && nextIframe != currentUrl) {
                currentReferer = currentUrl
                currentUrl = nextIframe
            } else {
                break
            }
        }

        return loadExtractor(currentUrl, currentReferer, subtitleCallback, callback)
    }

    private suspend fun emitVideoLink(
        videoUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val clean = cleanUrl(videoUrl) ?: return false
        val quality = detectQuality(clean)
        val isM3u8 = clean.contains(".m3u8", ignoreCase = true)
        val ua = baseHeaders["User-Agent"] ?: ""
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} ${if (isM3u8) "HLS" else "MP4"}",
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
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ua = baseHeaders["User-Agent"] ?: ""
        val streamMatches = Regex(""""play_url"\s*:\s*"([^"]+)"[^}]+"format_id"\s*:\s*(\d+)""")
            .findAll(html)
            .toList()

        if (streamMatches.isNotEmpty()) {
            var emitted = false
            streamMatches.forEach { match ->
                val videoUrl = cleanUrl(match.groupValues[1]) ?: return@forEach
                val formatId = match.groupValues[2].toIntOrNull()
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - Blogger",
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

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} - Blogger",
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
