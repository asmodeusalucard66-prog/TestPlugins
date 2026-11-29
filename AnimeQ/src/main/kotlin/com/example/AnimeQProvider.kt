package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class AnimeQProvider : MainAPI() {
    override var mainUrl = "https://animeq.cloud"
    override var name = "AnimeQ"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/tipo/dublado/page/" to "Animes Dublados",
        "$mainUrl/tipo/legendado/page/" to "Animes Legendados",
        "$mainUrl/anime/page/" to "Todos os Animes",
        "$mainUrl/filme/page/" to "Filmes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page"
        val document = app.get(url).document
        val home = document.select("div.items article.item").mapNotNull {
            it.toSearchResult()
        }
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
        val document = app.get(url).document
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
        val document = app.get(url).document
        val title = document.selectFirst("div.sheader div.data h1")?.text()?.trim() ?: "Anime"

        val ogImg = document.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        val posterImg = document.selectFirst("div.sheader div.poster img")?.attr("src") ?: ""
        val poster = fixUrlNull(ogImg.ifBlank { posterImg })

        val refinedPlot = document.selectFirst("div.aq-mobile-refined-overview")?.text() ?: ""
        val normalPlot = document.selectFirst("div.animeq-single-overview, div.wp-content p")?.text() ?: ""
        val plot = refinedPlot.ifBlank { normalPlot }

        val episodes = mutableListOf<Episode>()
        document.select("div#seasons div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("div.episodios-grid div.episode-card").forEach { card ->
                val link = card.selectFirst("h3.episode-title a, a") ?: return@forEach
                val epUrl = fixUrl(link.attr("href"))
                val epName = link.text().trim()
                val epThumb = fixUrlNull(card.selectFirst("img.episode-thumbnail")?.attr("src"))
                val epNum = card.attr("data-episode-number").toIntOrNull()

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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        var found = false

        val qualityLabels = listOf("SD", "HD", "FHD")
        document.select("div.animeq-player__source").forEachIndexed { index, sourceDiv ->
            val label = qualityLabels.getOrElse(index) { "Servidor ${index + 1}" }

            val videoSrc = sourceDiv.selectFirst("video source")?.attr("src") ?: ""
            if (videoSrc.isNotBlank()) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} $label",
                        url = fixUrl(videoSrc),
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = data
                    }
                )
                found = true
            }

            val iframeSrc = sourceDiv.selectFirst("iframe")?.attr("src") ?: ""
            if (iframeSrc.isNotBlank()) {
                if (loadExtractor(fixUrl(iframeSrc), data, subtitleCallback, callback)) {
                    found = true
                }
            }
        }
        return found
    }
}
