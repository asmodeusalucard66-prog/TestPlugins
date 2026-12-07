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

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor: Element = this.selectFirst("a[href]") ?: return null
        val href: String? = fixUrlNull(anchor.attr("href"))
        if (href.isNullOrBlank()) return null

        val titleCandidate: String? = this.selectFirst("h3 a, .pm-video-li-title a, span")?.text()?.trim()
        val title: String = titleCandidate?.takeIf { it.isNotEmpty() }
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: anchor.text().trim()

        if (title.isBlank() || title.equals("Acessar", ignoreCase = true)) return null

        val img: Element? = this.selectFirst("img")
        val rawPoster: String? = img?.attr("data-echo")?.takeIf { it.isNotBlank() }
            ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: img?.attr("src")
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

            if (!href.isNullOrBlank() && title.isNotBlank()) {
                val isSeries = href.contains("lista-de-episodios", ignoreCase = true) ||
                        title.contains("Temporada", ignoreCase = true)
                if (isSeries) {
                    results.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries))
                } else {
                    results.add(newMovieSearchResponse(title, href, TvType.Movie))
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
        val cleanUrl = fixUrl(url)
        val doc = app.get(cleanUrl).document

        val rawTitle: String = doc.selectFirst("h1[itemprop=name], .pm-video-heading h1, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - RedeCanais")?.trim()
            ?: return null

        val descContainer: Element? = doc.selectFirst("div[itemprop=description], div.pm-category-description")
        val descImgSrc: String? = descContainer?.selectFirst("p img, img")?.attr("src")
        val ogImage: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val imgSrc: String? = doc.selectFirst(".pm-video-poster img, #video-wrapper img")?.attr("src")
        val poster: String? = fixUrlNull(descImgSrc ?: ogImage ?: imgSrc)

        val metaDesc: String? = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val plot: String? = doc.selectFirst("div.pm-video-description")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: metaDesc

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
                        val epUrl = fixUrlNull(rawHref) ?: continue
                        if (epUrl.contains("lista-de-episodios", ignoreCase = true)) continue

                        epCounter++
                        val epNumFromHref = Regex("""episodio-(\d+)""", RegexOption.IGNORE_CASE)
                            .find(rawHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        val epNum = epNumFromHref ?: epCounter

                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = "Episódio ${epNum.toString().padStart(2, '0')}"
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

        return newMovieLoadResponse(rawTitle, cleanUrl, TvType.Movie, cleanUrl) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = fixUrl(data)
        val pageResp = app.get(pageUrl)
        val html = pageResp.text
        val doc = pageResp.document

        val embedPath: String? = Regex("""embed_url\s*:\s*["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
            ?: doc.selectFirst("iframe[name=Player], iframe[src*=/x/v/], iframe[src*=/player3/], iframe[src*=embed]")
                ?.attr("src")

        val embedUrl = fixUrlNull(embedPath) ?: return false

        val headers = mapOf(
            "Referer" to pageUrl,
            "Origin" to mainUrl,
            "User-Agent" to "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )

        val embedText = app.get(embedUrl, headers = headers).text
        val directMediaRegex = Regex("""https?://[^\s"'<>]+?\.(?:mp4|m3u8)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)

        var found = false
        directMediaRegex.findAll(embedText).forEach { match ->
            val mediaUrl = match.value.replace("\\/", "/")
            found = true
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name Direct",
                    url = mediaUrl
                ) {
                    this.referer = embedUrl
                    this.quality = Qualities.Unknown.value
                }
            )
        }

        // Segue possíveis tokens /x/v/<token> ou /x/api/play/<token> encontrados no embed
        val xPaths = Regex("""(?:/x/(?:v|api/play|leg)/[A-Za-z0-9_\-]+|https?://[^"'<\s]+/x/(?:v|api/play|leg)/[A-Za-z0-9_\-]+)""")
            .findAll(embedText)
            .mapNotNull { fixUrlNull(it.value) }
            .distinct()

        for (xUrl in xPaths) {
            if (xUrl.contains("/x/leg/")) {
                subtitleCallback.invoke(SubtitleFile("Português", xUrl))
                continue
            }
            val xResp = app.get(xUrl, headers = headers + ("Referer" to embedUrl)).text
            directMediaRegex.findAll(xResp).forEach { match ->
                val mediaUrl = match.value.replace("\\/", "/")
                found = true
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name Stream",
                        url = mediaUrl
                    ) {
                        this.referer = xUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        return found
    }
}
