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
            ?: "Sem Título"

        val descContainer: Element? = doc.selectFirst("div.pm-category-description")
        val descImgSrc: String? = descContainer?.selectFirst("p img, img")?.attr("src")
        val ogImage: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val imgSrc: String? = doc.selectFirst(".pm-video-poster img, #video-wrapper img")?.attr("src")
        val poster: String? = fixUrlNull(descImgSrc ?: ogImage ?: imgSrc)

        val descEl: Element? = doc.selectFirst("div.pm-video-description, div[itemprop=description], meta[name=description]")
        val plot: String? = if (descEl == null) {
            null
        } else if (descEl.tagName().equals("meta", ignoreCase = true)) {
            descEl.attr("content").trim()
        } else {
            descEl.text().trim()
        }

        // Extrai episódios da lista em div.pm-category-description respeitando as temporadas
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
        val doc = app.get(pageUrl).document

        val rawIframeSrc: String? = doc.selectFirst("iframe[name=Player], iframe[src*=/player3/], iframe[src*=player]")
            ?.attr("src")
        val iframeSrc: String? = fixUrlNull(rawIframeSrc)
        if (iframeSrc.isNullOrBlank()) return false

        val playerHeaders = mapOf(
            "Referer" to pageUrl,
            "Origin" to mainUrl,
            "X-Requested-With" to "XMLHttpRequest"
        )

        val playerHtml: String = app.get(iframeSrc, headers = playerHeaders).text

        val directMediaRegex = Regex("""https?://[^\s"'<>]+?\.(?:mp4|m3u8)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
        directMediaRegex.findAll(playerHtml).forEach { match ->
            val mediaUrl = match.value.replace("\\/", "/")
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name Direct",
                    url = mediaUrl
                ) {
                    this.referer = iframeSrc
                    this.quality = Qualities.Unknown.value
                }
            )
        }

        val vid: String? = Regex("""[?&](?:vid|id)=([^&"']+)""").find(iframeSrc)?.groupValues?.getOrNull(1)
            ?: Regex("""(?:vid|video_id|data-id)\s*[:=]\s*["']([^"']+)["']""").find(playerHtml)?.groupValues?.getOrNull(1)

        if (!vid.isNullOrBlank()) {
            val resolveUrl = "$mainUrl/player3/server.php?action=resolve&vid=$vid"
            val resolveText: String = app.get(resolveUrl, headers = playerHeaders + ("Referer" to iframeSrc)).text

            directMediaRegex.findAll(resolveText).forEach { match ->
                val resolvedMedia = match.value.replace("\\/", "/")
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name Server",
                        url = resolvedMedia
                    ) {
                        this.referer = iframeSrc
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        return true
    }
}
