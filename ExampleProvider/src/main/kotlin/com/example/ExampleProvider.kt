package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://www.redecanais.ge"
    override var name = "RedeCanais"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon
    )

    private val cfKiller = CloudflareKiller()
    private val mobileUa = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var resolvedBaseUrl: String? = null

    private fun baseHeaders(referer: String? = null): Map<String, String> {
        val currentBase = (resolvedBaseUrl ?: mainUrl).trimEnd('/')
        val ref = referer ?: "$currentBase/"
        val origin = Regex("""^(https?://[^/]+)""").find(ref)?.groupValues?.getOrNull(1) ?: currentBase
        return mapOf(
            "User-Agent" to mobileUa,
            "Referer" to ref,
            "Origin" to origin,
            "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7"
        )
    }

    private suspend fun getActiveBaseUrl(): String {
        resolvedBaseUrl?.let { return it }
        val configured = mainUrl.trimEnd('/')
        val candidates = linkedSetOf(
            configured,
            if (configured.contains("://www.")) configured.replace("://www.", "://") else configured.replace("://", "://www.")
        )
        for (candidate in candidates) {
            try {
                val resp = app.get(
                    url = "$candidate/",
                    headers = mapOf("User-Agent" to mobileUa),
                    interceptor = cfKiller,
                    allowRedirects = true
                )
                val finalOrigin = Regex("""^(https?://[^/]+)""")
                    .find(resp.url.ifBlank { candidate })
                    ?.groupValues?.getOrNull(1)
                if (!finalOrigin.isNullOrBlank() && resp.code in 200..399) {
                    resolvedBaseUrl = finalOrigin
                    mainUrl = finalOrigin
                    return finalOrigin
                }
            } catch (_: Exception) {
            }
        }
        resolvedBaseUrl = configured
        return configured
    }

    private fun normalizeToActiveHost(rawUrl: String?, activeBase: String): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return if (trimmed.contains("redecanais.", ignoreCase = true)) {
                trimmed.replace(Regex("""^https?://[^/]+"""), activeBase)
            } else {
                trimmed
            }
        }
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return "$activeBase$path"
    }

    override val mainPage = mainPageOf(
        "/browse-filmes-videos-1-date.html" to "Filmes",
        "/browse-series-videos-1-date.html" to "Séries",
        "/browse-animacao-videos-1-date.html" to "Animes & Desenhos",
        "/newvideos.html" to "Novos Vídeos",
        "/topvideos.html" to "Mais Acessados"
    )

    private fun isInvalidUrl(href: String?): Boolean {
        if (href.isNullOrBlank()) return true
        val trimmed = href.trim().lowercase()
        return trimmed.startsWith("#") ||
            trimmed.startsWith("javascript:") ||
            trimmed.contains("#modal-login-form") ||
            trimmed.contains("/login.php") ||
            trimmed.contains("/register.html") ||
            trimmed.contains("/contact_us.html")
    }

    private fun Element.toSearchResult(activeBase: String): SearchResponse? {
        val validAnchor: Element = this.select("a[href]")
            .firstOrNull { !isInvalidUrl(it.attr("href")) } ?: return null
        val href: String = normalizeToActiveHost(validAnchor.attr("href"), activeBase) ?: return null
        if (isInvalidUrl(href)) return null

        val img: Element? = this.selectFirst("img")
        val titleCandidate: String? = this.selectFirst(".caption h3 a, h3 a, .pm-video-li-title a, .caption h3, h3, span")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: validAnchor.attr("title").trim().takeIf { it.isNotBlank() }
            ?: validAnchor.text().trim().takeIf { it.isNotBlank() }

        val title = titleCandidate ?: return null
        if (title.equals("Acessar", ignoreCase = true) || title.equals("Assistir", ignoreCase = true)) {
            return null
        }

        val rawPoster: String? = img?.attr("data-echo")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?: img?.attr("data-src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }

        val posterUrl: String? = normalizeToActiveHost(rawPoster, activeBase)

        val isSeries = href.contains("lista-de-episodios", ignoreCase = true) ||
            href.contains("temporada", ignoreCase = true) ||
            title.contains("Temporada", ignoreCase = true) ||
            title.contains("Episódio", ignoreCase = true) ||
            title.contains("Episodio", ignoreCase = true)

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
            }
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val activeBase = getActiveBaseUrl()
        val path = if (page > 1 && request.data.contains("-1-")) {
            request.data.replace("-1-", "-$page-")
        } else {
            request.data
        }
        val url = normalizeToActiveHost(path, activeBase) ?: "$activeBase$path"
        val doc = app.get(
            url = url,
            headers = baseHeaders("$activeBase/"),
            interceptor = cfKiller
        ).document

        val items = doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li, ul.pm-ul-carousel-videos li, .pm-video-thumb")
            .mapNotNull { it.toSearchResult(activeBase) }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val activeBase = getActiveBaseUrl()
        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
        val url = "$activeBase/search.php?keywords=$encoded"

        val doc = app.get(
            url = url,
            headers = baseHeaders("$activeBase/"),
            interceptor = cfKiller
        ).document

        val results = mutableListOf<SearchResponse>()

        doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li, ul.pm-ul-carousel-videos li")
            .mapNotNullTo(results) { it.toSearchResult(activeBase) }

        if (results.isEmpty()) {
            doc.select("div.listagem div, div.pm-section-highlighted div").forEach { row ->
                val anchor = row.selectFirst("a[href]") ?: return@forEach
                val cleanHref = normalizeToActiveHost(anchor.attr("href"), activeBase) ?: return@forEach
                if (isInvalidUrl(cleanHref)) return@forEach

                val title: String = row.selectFirst("span, h3, b, strong")?.text()?.trim()
                    ?: anchor.text().trim()
                        .ifBlank { row.ownText().removeSuffix("-").trim() }

                if (title.isNotBlank()) {
                    val isSeries = cleanHref.contains("lista-de-episodios", ignoreCase = true) ||
                        cleanHref.contains("temporada", ignoreCase = true) ||
                        title.contains("Temporada", ignoreCase = true) ||
                        title.contains("Episódio", ignoreCase = true)
                    if (isSeries) {
                        results.add(newTvSeriesSearchResponse(title, cleanHref, TvType.TvSeries))
                    } else {
                        results.add(newMovieSearchResponse(title, cleanHref, TvType.Movie))
                    }
                }
            }
        }

        if (results.isEmpty()) {
            doc.select("a[href$='.html']").forEach { a ->
                val href = normalizeToActiveHost(a.attr("href"), activeBase) ?: return@forEach
                if (isInvalidUrl(href) || !href.contains("_")) return@forEach
                val title = a.attr("title").ifBlank { a.text() }.trim()
                if (title.length > 2) {
                    val isSeries = href.contains("lista-de-episodios", ignoreCase = true)
                    if (isSeries) {
                        results.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries))
                    } else {
                        results.add(newMovieSearchResponse(title, href, TvType.Movie))
                    }
                }
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            if (isInvalidUrl(url)) return null
            val activeBase = getActiveBaseUrl()
            val cleanUrl = normalizeToActiveHost(url, activeBase) ?: return null
            if (isInvalidUrl(cleanUrl)) return null

            val resp = app.get(
                url = cleanUrl,
                headers = baseHeaders("$activeBase/"),
                interceptor = cfKiller
            )
            val html = resp.text
            val doc = resp.document
            val rawTitle: String = doc.selectFirst("h1[itemprop=name], .pm-video-heading h1, h1")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" - RedeCanais")
                    ?.substringBefore(" | RedeCanais")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: "Sem Título"
            val descContainer: Element? = doc.selectFirst("div[itemprop=description], div.pm-category-description, div.pm-video-description, #content")
            val descImgSrc: String? = descContainer?.selectFirst("p img, img")?.attr("src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val ogImage: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")
            val imgSrc: String? = doc.selectFirst(".pm-video-poster img, #video-wrapper img")?.attr("src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val poster: String? = normalizeToActiveHost(descImgSrc ?: ogImage ?: imgSrc, activeBase)
            val descEl: Element? = doc.selectFirst("div.pm-video-description, div[itemprop=description], meta[name=description]")
            val plot: String? = if (descEl == null) {
                null
            } else if (descEl.tagName().equals("meta", ignoreCase = true)) {
                descEl.attr("content").trim()
            } else {
                descEl.text().trim()
            }
            val episodes = mutableListOf<Episode>()
            if (descContainer != null) {
                var currentSeason = 1
                var epCounter = 0
                for (el in descContainer.allElements) {
                    if (el == descContainer) continue
                    if (el.children().isEmpty() || el.tagName() in setOf("p", "strong", "b", "span", "h2", "h3", "h4")) {
                        val ownOrText = el.ownText().ifBlank { el.text() }.trim()
                        val seasonMatch = Regex("""^(\d+)[ªa°]?\s*Temporada""", RegexOption.IGNORE_CASE)
                            .find(ownOrText)
                        if (seasonMatch != null) {
                            seasonMatch.groupValues.getOrNull(1)?.toIntOrNull()?.let {
                                if (it != currentSeason) {
                                    currentSeason = it
                                    epCounter = 0
                                }
                            }
                        }
                    }

                    if (el.tagName().equals("a", ignoreCase = true)) {
                        val rawHref = el.attr("href")
                        if (isInvalidUrl(rawHref)) continue
                        val epUrl = normalizeToActiveHost(rawHref, activeBase) ?: continue
                        if (epUrl == cleanUrl || epUrl.contains("lista-de-episodios", ignoreCase = true)) continue
                        if (!epUrl.endsWith(".html", ignoreCase = true) && !epUrl.contains("episodio", ignoreCase = true)) continue
                        epCounter++
                        val epNumFromHref = Regex("""episodio-(\d+)""", RegexOption.IGNORE_CASE)
                            .find(rawHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        val epNumFromText = Regex("""Epis[oó]dio\s*(\d+)""", RegexOption.IGNORE_CASE)
                            .find(el.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                        val epNum = epNumFromHref ?: epNumFromText ?: epCounter
                        val epTitleSuffix = el.parent()?.ownText()
                            ?.substringAfter("-")
                            ?.trim()
                            ?.takeIf { it.length in 2..80 }
                        val epLabel = if (epTitleSuffix != null) {
                            "Episódio ${epNum.toString().padStart(2, '0')} - $epTitleSuffix"
                        } else {
                            "Episódio ${epNum.toString().padStart(2, '0')}"
                        }
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epLabel
                                this.season = currentSeason
                                this.episode = epNum
                                this.posterUrl = poster
                            }
                        )
                    }
                }
            }

            if (episodes.isEmpty()) {
                val epsJsonMatch = Regex("""eps\s*=\s*{([^}]+)}""").find(html)?.groupValues?.getOrNull(1)
                if (!epsJsonMatch.isNullOrBlank()) {
                    val epEntryRegex = Regex(""""(\d+)-(\d+)"\s*:\s*"([^"]+)"""")
                    val parsedEps = epEntryRegex.findAll(epsJsonMatch).mapNotNull { m ->
                        val s = m.groupValues[1].toIntOrNull() ?: 1
                        val e = m.groupValues[2].toIntOrNull() ?: 1
                        val epHref = normalizeToActiveHost(m.groupValues[3].replace("\\/", "/"), activeBase)
                            ?: return@mapNotNull null
                        Triple(s, e, epHref)
                    }.sortedWith(compareBy({ it.first }, { it.second })).toList()
                    for ((s, e, epHref) in parsedEps) {
                        episodes.add(
                            newEpisode(epHref) {
                                this.name = "Episódio ${e.toString().padStart(2, '0')}"
                                this.season = s
                                this.episode = e
                                this.posterUrl = poster
                            }
                        )
                    }
                }
            }

            val uniqueEpisodes = episodes.distinctBy { it.data }
            if (uniqueEpisodes.isNotEmpty()) {
                val seriesTitle = rawTitle
                    .substringBefore(" - Lista de Episódios")
                    .substringBefore(" - 1ª Temporada")
                    .substringBefore(" - Temporada")
                    .trim()
                    .ifBlank { rawTitle }
                return newTvSeriesLoadResponse(seriesTitle, cleanUrl, TvType.TvSeries, uniqueEpisodes) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            }

            newMovieLoadResponse(rawTitle, cleanUrl, TvType.Movie, cleanUrl) {
                this.posterUrl = poster
                this.plot = plot
            }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            if (isInvalidUrl(data)) return false
            val activeBase = getActiveBaseUrl()
            val pageUrl = normalizeToActiveHost(data, activeBase) ?: return false

            val pageResp = app.get(
                url = pageUrl,
                headers = baseHeaders("$activeBase/"),
                interceptor = cfKiller
            )
            val html = pageResp.text.replace("\\/", "/")
            val doc = pageResp.document

            val currentHeaders = baseHeaders(pageUrl)
            val directMediaRegex = Regex(
                """https?://[^\s"'<>\\]+?\.(?:mp4|m3u8)(?:\?[^\s"'<>\\]*)?""",
                RegexOption.IGNORE_CASE
            )

            var found = false
            val seenStreams = mutableSetOf<String>()

            suspend fun emitMedia(rawUrl: String, referer: String, label: String) {
                val cleanMedia = rawUrl.replace("\\/", "/").trim()
                if (cleanMedia.isBlank() || isInvalidUrl(cleanMedia)) return
                if (!seenStreams.add(cleanMedia)) return

                val isM3u8 = cleanMedia.contains(".m3u8", ignoreCase = true)
                val origin = Regex("""^(https?://[^/]+)""").find(referer)?.groupValues?.getOrNull(1) ?: activeBase
                found = true

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name $label",
                        url = cleanMedia,
                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf(
                            "User-Agent" to mobileUa,
                            "Referer" to referer,
                            "Origin" to origin
                        )
                    }
                )
            }

            val iframeSrc: String? = doc.selectFirst("iframe#rcPlayer, iframe[name=Player], iframe[src*=/x/v/], iframe[src*=/player3/]")
                ?.attr("src")
                ?.takeIf { !isInvalidUrl(it) }
                ?: Regex("""embed_url\s*:\s*["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)

            val embedUrl = normalizeToActiveHost(iframeSrc, activeBase)
            if (embedUrl != null && !isInvalidUrl(embedUrl)) {
                val playerResp = app.get(
                    url = embedUrl,
                    headers = currentHeaders,
                    interceptor = cfKiller,
                    allowRedirects = true
                )
                val playerUrl = playerResp.url.ifBlank { embedUrl }
                val playerHtml = playerResp.text.replace("\\/", "/")

                val blocked = playerResp.code == 403 ||
                    playerHtml.contains("Acesso negado.", ignoreCase = true) ||
                    playerHtml.contains("challenge-platform", ignoreCase = true)

                if (!blocked) {
                    for (match in directMediaRegex.findAll(playerHtml)) {
                        emitMedia(match.value, playerUrl, "Player")
                    }

                    val tokenFromUrl = Regex("""[?&]p=([^&"'\s]+)""").find(playerUrl)?.groupValues?.getOrNull(1)
                    val tokenFromHtml = Regex("""qCID-[A-Za-z0-9_-]+""").find(playerHtml)?.value
                    val token = tokenFromUrl ?: tokenFromHtml

                    val apiCandidates = mutableListOf<String>()
                    if (!token.isNullOrBlank()) {
                        apiCandidates.add("$activeBase/x/api/play/$token")
                        subtitleCallback.invoke(SubtitleFile("Português", "$activeBase/x/leg/$token"))
                    }

                    Regex("""(?:/x/api/play/[^\s"'<>\\]+|https?://[^\s"'<>\\]+/x/api/play/[^\s"'<>\\]+)""")
                        .findAll(playerHtml)
                        .mapNotNullTo(apiCandidates) { normalizeToActiveHost(it.value, activeBase) }

                    val playerHeaders = mapOf(
                        "User-Agent" to mobileUa,
                        "Referer" to playerUrl,
                        "Origin" to activeBase,
                        "X-Requested-With" to "XMLHttpRequest"
                    )

                    for (apiUrl in apiCandidates.distinct()) {
                        val apiResp = app.get(
                            url = apiUrl,
                            headers = playerHeaders,
                            interceptor = cfKiller,
                            allowRedirects = true
                        )
                        val finalApiUrl = apiResp.url
                        if (finalApiUrl.contains(".mp4", true) || finalApiUrl.contains(".m3u8", true)) {
                            emitMedia(finalApiUrl, playerUrl, "Stream")
                            continue
                        }

                        val apiText = apiResp.text.replace("\\/", "/")
                        for (match in directMediaRegex.findAll(apiText)) {
                            emitMedia(match.value, playerUrl, "API")
                        }

                        val jsonMatches = Regex(
                            """["']?(?:url|file|src|stream|link|playUrl|videoUrl|source)["']?\s*[:=]\s*["'](https?://[^"']+)["']""",
                            RegexOption.IGNORE_CASE
                        ).findAll(apiText)

                        for (m in jsonMatches) {
                            val candidate = m.groupValues.getOrNull(1).orEmpty()
                            if (candidate.contains(".mp4", true) || candidate.contains(".m3u8", true)) {
                                emitMedia(candidate, playerUrl, "JSON")
                            }
                        }
                    }
                }

                if (!found) {
                    loadExtractor(embedUrl, pageUrl, subtitleCallback, callback)
                }
            }

            if (!found) {
                val legacyPath = doc.selectFirst("iframe[data-antigo]")?.attr("data-antigo")
                val legacyUrl = normalizeToActiveHost(legacyPath, activeBase)
                if (legacyUrl != null && !isInvalidUrl(legacyUrl)) {
                    val legacyResp = app.get(
                        url = legacyUrl,
                        headers = currentHeaders,
                        interceptor = cfKiller,
                        allowRedirects = true
                    )
                    val legacyText = legacyResp.text.replace("\\/", "/")
                    for (match in directMediaRegex.findAll(legacyText)) {
                        emitMedia(match.value, legacyResp.url.ifBlank { legacyUrl }, "Legacy")
                    }
                }
            }

            found
        } catch (_: Exception) {
            false
        }
    }
}
