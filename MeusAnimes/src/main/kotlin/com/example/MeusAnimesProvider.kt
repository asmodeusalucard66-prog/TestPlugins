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
            url.contains("remote_control.php", ignoreCase = true) ||
            url.contains("googlevideo.com/videoplayback", ignoreCase = true)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = runCatching { app.get(data, headers = baseHeaders) }.getOrNull() ?: return false
        val html = response.text
        val document = response.document
        var found = false

        val candidates = mutableListOf<String>()

        // 1. Opções do player via AJAX do DooPlay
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
                    )
                ).text
            }.getOrNull().orEmpty()

            extractUrlsFromPayload(ajaxText).forEach { candidates.add(it) }
        }

        // 2. Fallback direto no HTML do episódio
        document.select("iframe[src], video source[src], source[src], video[src]").forEach { el ->
            cleanUrl(el.attr("src"))?.let { candidates.add(it) }
        }
        Regex("""https?://[^\s"'<>\\]+(?:blogger\.com/video\.g\?[^\s"'<>\\]+|filevideo1\.com/remote_control\.php[^\s"'<>\\]+)""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { cleanUrl(it.value) }
            .forEach { candidates.add(it) }

        // 3. Resolve cada candidato
        for (rawCandidate in candidates.distinct()) {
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

    private suspend fun resolveCandidate(
        startUrl: String,
        initialReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var currentUrl = startUrl
        var currentReferer = initialReferer

        if (isDirectVideoUrl(currentUrl)) {
            return emitVideoLink(currentUrl, currentReferer, callback)
        }

        // Segue redirecionamentos HTTP passo a passo sem baixar o vídeo inteiro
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

            // 1. Verifica <video source src="..."> / <source src="..."> via Jsoup (já decodifica &amp;)
            val parsedDoc = Jsoup.parse(body, currentUrl)
            val sourceTagUrl = parsedDoc.selectFirst("video source[src], source[src]")
                ?.attr("src")
                ?.let { cleanUrl(it) }
            if (!sourceTagUrl.isNullOrBlank()) {
                return emitVideoLink(sourceTagUrl, currentUrl, callback)
            }

            // 2. Verifica remote_control.php ou .mp4 no HTML
            val directInHtml = Regex("""https?://[^\s"'<>\\]*(?:filevideo1\.com/remote_control\.php[^\s"'<>\\]*|[^\s"'<>\\]*\.mp4[^\s"'<>\\]*)""", RegexOption.IGNORE_CASE)
                .find(body)
                ?.value
                ?.let { cleanUrl(it) }
            if (!directInHtml.isNullOrBlank()) {
                return emitVideoLink(directInHtml, currentUrl, callback)
            }

            // 3. Se for página do Blogger com VIDEO_CONFIG ou googlevideo
            if (currentUrl.contains("blogger.com/video.g", ignoreCase = true)) {
                if (emitBloggerStreamsFromHtml(body, currentUrl, callback)) {
                    return true
                }
            }

            // 4. Se houver próximo iframe, avança nele no próximo passo
            val nextIframe = parsedDoc.selectFirst("iframe[src]")?.attr("src")?.let { cleanUrl(it) }
            if (!nextIframe.isNullOrBlank() && nextIframe != currentUrl) {
                currentReferer = currentUrl
                currentUrl = nextIframe
            } else {
                break
            }
        }

        // Último recurso: extractors padrão do CloudStream
        return loadExtractor(currentUrl, currentReferer, subtitleCallback, callback)
    }

    private suspend fun emitVideoLink(
        videoUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val clean = cleanUrl(videoUrl) ?: return false
        val quality = detectQuality(clean)
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} 720p",
                url = clean,
                isM3u8 = false
            ) {
                this.referer = referer
                this.quality = quality
            }
        )
        return true
    }

        private suspend fun emitVideoLink(
        videoUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val clean = cleanUrl(videoUrl) ?: return false
        val quality = detectQuality(clean)
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} 720p",
                url = clean,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = quality
            }
        )
        return true
    }

    private suspend fun emitBloggerStreamsFromHtml(
        html: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val streamMatches = Regex(""""play_url"\s*:\s*"([^"]+)"[^}]*"format_id"\s*:\s*(\d+)""")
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
            }
        )
        return true
    }
    
