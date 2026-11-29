package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://redecanais.ga"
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
        "$mainUrl/browse-desenhos-videos-" to "Desenhos",
        "$mainUrl/browse-series-videos-" to "Séries",
        "$mainUrl/browse-animes-videos-" to "Animes",
        "$mainUrl/browse-filmes-videos-" to "Filmes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "${request.data}$page-date.html"
        val document = app.get(url).document
        val home = document.select("ul#pm-grid li").mapNotNull {
            it.toSearchResult()
        }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleElement = this.selectFirst("h3 a") ?: return null
        val title = titleElement.text().trim()
        val href = fixUrl(titleElement.attr("href"))
        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=${query.replace(" ", "+")}"
        val document = app.get(url).document
        return document.select("ul#pm-grid li").mapNotNull {
            it.toSearchResult()
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url).document
        val title = document.selectFirst("h1")?.text()?.trim() ?: "Sem Título"
        val poster = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
        val description = document.selectFirst("meta[name=description]")?.attr("content")

        val episodes = mutableListOf<Episode>()
        var currentSeason = 1

        document.select("div[itemprop=description] p").forEach { p ->
            val seasonText = p.selectFirst("span strong")?.text()
            if (seasonText != null && seasonText.contains("Temporada", ignoreCase = true)) {
                currentSeason = seasonText.filter { it.isDigit() }.toIntOrNull() ?: currentSeason
            }
            p.select("a").forEach { link ->
                val epUrl = fixUrl(link.attr("href"))
                val epName = link.parent()?.parent()?.text()
                    ?.replace("Assistir", "")
                    ?.replace("-", "")
                    ?.trim() ?: "Episódio"
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.season = currentSeason
                    }
                )
            }
        }

        return if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        val iframeSrc = document.selectFirst("iframe[name=Player]")?.attr("src") ?: return false
        val playerUrl = fixUrl(iframeSrc)

        val playerHtml = app.get(playerUrl, referer = data).text
        val videoRegex = Regex("""(https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*)""")
        val match = videoRegex.find(playerHtml)?.groupValues?.get(1)

        if (match != null) {
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = this.name,
                    url = match,
                    type = if (match.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = playerUrl
                }
            
            )
            return true
        }

        loadExtractor(playerUrl, data, subtitleCallback, callback)
        return true
    }
}
