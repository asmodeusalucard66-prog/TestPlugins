package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://www.redecanais.is"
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

    override val mainPage = mainPageOf(
        "$mainUrl/browse-filmes-videos-1-date.html" to "Filmes",
        "$mainUrl/browse-series-videos-1-date.html" to "Séries",
        "$mainUrl/browse-animacao-videos-1-date.html" to "Animação",
        "$mainUrl/newvideos.html" to "Novos Vídeos",
        "$mainUrl/topvideos.html" to "Mais Acessados"
    )

    private fun isInvalidUrl(href: String?): Boolean {
        if (href.isNullOrBlank()) return true
        val trimmed = href.trim().lowercase()
        return trimmed.startsWith("#") ||
            trimmed.startsWith("javascript:") ||
            trimmed.contains("#modal-login-form") ||
            trimmed.contains("/login.php") ||
            trimmed.contains("/register.html")
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val validAnchor: Element = this.select("a[href]")
            .firstOrNull { !isInvalidUrl(it.attr("href")) }
            ?: return null

        val href: String = fixUrlNull(validAnchor.attr("href")) ?: return null
        if (isInvalidUrl(href)) return null

        val img: Element? = this.selectFirst("img")
        val titleCandidate: String? = this.selectFirst(".caption h3 a, h3 a, .pm-video-li-title a, .caption h3, span")?.text()?.trim()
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
        val posterUrl: String? = fixUrlNull(rawPoster)

        val isSeries = href.contains("lista-de-episodios", ignoreCase = true) ||
            href.contains("temporada", ignoreCase = true) ||
            title.contains("Temporada", ignoreCase = true) ||
            title.contains("Episódio", ignoreCase = true)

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
        val url = if (page > 1 && request.data.contains("-1-")) {
            request.data.replace("-1-", "-$page-")
        } else {
            request.data
        }

        val doc = app.get(url).document
        val items = doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li, ul.pm-ul-carousel-videos li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/search.php?keywords=$encoded"
        val doc = app.get(url).document

        val results = mutableListOf<SearchResponse>()

        doc.select("div.listagem div").forEach { row ->
            val title: String = row.selectFirst("span")?.text()?.trim()
                ?: row.ownText().removeSuffix("-").trim()
            val href: String? = fixUrlNull(row.selectFirst("a[href]")?.attr("href"))

            if (!isInvalidUrl(href) && title.isNotBlank()) {
                val cleanHref = href!!
                val isSeries = cleanHref.contains("lista-de-episodios", ignoreCase = true) ||
                    title.contains("Temporada", ignoreCase = true) ||
                    title.contains("Episódio", ignoreCase = true)
                if (isSeries) {
                    results.add(newTvSeriesSearchResponse(title, cleanHref, TvType.TvSeries))
                } else {
                    results.add(newMovieSearchResponse(title, cleanHref, TvType.Movie))
                }
            }
        }

        if (results.isEmpty()) {
            doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li").mapNotNullTo(results) {
                it.toSearchResult()
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            if (isInvalidUrl(url)) return null
            val cleanUrl = fixUrl(url)
            if (isInvalidUrl(cleanUrl)) return null

            val doc = app.get(cleanUrl).document

            val rawTitle: String = doc.selectFirst("h1[itemprop=name], .pm-video-heading h1, h1")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" - RedeCanais")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: "Sem Título"

            val descContainer: Element? = doc.selectFirst("div[itemprop=description], div.pm-category-description")
            val descImgSrc: String? = descContainer?.selectFirst("p img, img")?.attr("src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val ogImage: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")
            val imgSrc: String? = doc.selectFirst(".pm-video-poster img, #video-wrapper img")?.attr("src")
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val poster: String? = fixUrlNull(descImgSrc ?: ogImage ?: imgSrc)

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

                val bodyNodes = descContainer.selectFirst("p")?.childNodes() ?: descContainer.childNodes()
                for (node in bodyNodes) {
                    if (node is Element) {
                        val nodeText = node.text().trim()
                        val seasonMatch = Regex("""(\d+)[ªa°]?\s*Temporada""", RegexOption.IGNORE_CASE)
                            .find(nodeText)
                        if (seasonMatch != null) {
                            seasonMatch.groupValues.getOrNull(1)?.toIntOrNull()?.let {
                                currentSeason = it
                            }
                        }

                        val links = if (node.tagName().equals("a", ignoreCase = true)) {
                            listOf(node)
                        } else {
                            node.select("a[href]")
                        }

                        for (a in links) {
                            val rawHref = a.attr("href")
                            if (isInvalidUrl(rawHref)) continue
                            val epUrl = fixUrlNull(rawHref) ?: continue
                            if (epUrl.contains("lista-de-episodios", ignoreCase = true)) continue

                            epCounter++
                            val prevText = node.previousSibling()?.toString()
                                ?.replace(Regex("<[^>]*>"), "")
                                ?.trim()
                                .orEmpty()

                            val epNumFromHref = Regex("""episodio-(\d+)""", RegexOption.IGNORE_CASE)
                                .find(rawHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            val epNum = epNumFromHref ?: epCounter

                            val epLabel = prevText.removeSuffix("-").trim()
                                .takeIf { it.isNotBlank() }
                                ?: "Episódio ${epNum.toString().padStart(2, '0')}"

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
            }

            val uniqueEpisodes = episodes.distinctBy { it.data }
            if (uniqueEpisodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(rawTitle, cleanUrl, TvType.TvSeries, uniqueEpisodes) {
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
            val pageUrl = fixUrl(data)
            val pageResp = app.get(pageUrl)
            val html = pageResp.text.replace("\\/", "/")
            val doc = pageResp.document

            val mobileUa = "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
            val baseHeaders = mapOf(
                "Referer" to pageUrl,
                "Origin" to mainUrl,
                "User-Agent" to mobileUa
            )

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
                val origin = Regex("""^(https?://[^/]+)""").find(referer)?.groupValues?.getOrNull(1) ?: mainUrl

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

            for (match in directMediaRegex.findAll(html)) {
                emitMedia(match.value, pageUrl, "Page")
            }

            val embedPath: String? = Regex("""embed_url\s*:\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.getOrNull(1)
                ?: doc.selectFirst("iframe[name=Player], iframe#rcPlayer, iframe[src*=/x/v/], iframe[src*=/player3/], iframe[src*=embed]")
                    ?.attr("src")

            val embedUrl = fixUrlNull(embedPath)
            if (embedUrl != null && !isInvalidUrl(embedUrl)) {
                val embedText = app.get(embedUrl, headers = baseHeaders).text.replace("\\/", "/")

                for (match in directMediaRegex.findAll(embedText)) {
                    emitMedia(match.value, embedUrl, "Embed")
                }

                val xRoutes = Regex(
                    """(?:/x/(?:p|v|api/play|leg)/[^\s"'<>\\]+|https?://[^\s"'<>\\]+/x/(?:p|v|api/play|leg)/[^\s"'<>\\]+)""",
                    RegexOption.IGNORE_CASE
                )
                    .findAll(embedText)
                    .mapNotNull { fixUrlNull(it.value) }
                    .distinct()
                    .toList()

                val playerReferer = xRoutes.firstOrNull { it.contains("/x/p/", ignoreCase = true) } ?: embedUrl

                for (routeUrl in xRoutes) {
                    if (routeUrl.contains("/x/leg/", ignoreCase = true)) {
                        subtitleCallback.invoke(SubtitleFile("Português", routeUrl))
                        continue
                    }

                    val routeResp = app.get(
                        routeUrl,
                        headers = baseHeaders + ("Referer" to playerReferer),
                        allowRedirects = false
                    )

                    val redirectLoc = routeResp.headers["Location"] ?: routeResp.headers["location"]
                    if (!redirectLoc.isNullOrBlank()) {
                        val resolvedRedirect = fixUrlNull(redirectLoc)
                        if (resolvedRedirect != null && (resolvedRedirect.contains(".mp4", true) || resolvedRedirect.contains(".m3u8", true))) {
                            emitMedia(resolvedRedirect, routeUrl, "Redirect")
                            continue
                        }
                    }

                    val routeText = routeResp.text.replace("\\/", "/")

                    for (match in directMediaRegex.findAll(routeText)) {
                        emitMedia(match.value, routeUrl, "X-API")
                    }

                    val jsonMatches = Regex(
                        """["']?(?:url|file|src|stream|link|playUrl|videoUrl)["']?\s*[:=]\s*["'](https?://[^"']+)["']""",
                        RegexOption.IGNORE_CASE
                    ).findAll(routeText)

                    for (m in jsonMatches) {
                        val candidate = m.groupValues.getOrNull(1).orEmpty()
                        if (candidate.contains(".mp4", true) || candidate.contains(".m3u8", true)) {
                            emitMedia(candidate, routeUrl, "JSON")
                        }
                    }
                }
            }

            if (!found) {
                val legacyPath = doc.selectFirst("iframe[data-antigo]")?.attr("data-antigo")
                val legacyUrl = fixUrlNull(legacyPath)
                if (legacyUrl != null && !isInvalidUrl(legacyUrl)) {
                    val legacyText = app.get(legacyUrl, headers = baseHeaders).text.replace("\\/", "/")
                    for (match in directMediaRegex.findAll(legacyText)) {
                        emitMedia(match.value, legacyUrl, "Legacy")
                    }
                }
            }

            found
        } catch (_: Exception) {
            false
        }
    }
}
