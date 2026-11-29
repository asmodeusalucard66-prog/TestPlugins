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

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/browse-animes-videos-1-date.html" to "Animes",
        "$mainUrl/browse-desenhos-videos-1-date.html" to "Desenhos",
        "$mainUrl/browse-series-videos-1-date.html" to "Séries",
        "$mainUrl/browse-filmes-videos-1-date.html" to "Filmes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data.replace("-1-date.html", "-$page-date.html")
        val document = app.get(url, headers = defaultHeaders).document
        val home = document.select("ul.pm-ul-browse-videos li, div.pm-video-thumb").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.extractPoster(): String? {
        val img = this.selectFirst("img") ?: return null
        val candidates = listOf(
            img.attr("data-src"),
            img.attr("data-original"),
            img.attr("data-lazy-src"),
            img.attr("src")
        )
        val raw = candidates.firstOrNull { it.isNotBlank() && !it.startsWith("data:") && !it.contains("blank") }
            ?: return null
        return fixUrlNull(raw)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("h3 a, div.pm-video-thumb a") ?: return null
        val title = link.attr("title").ifBlank { link.text() }.trim()
        if (title.isBlank()) return null
        val href = fixUrl(link.attr("href"))
        val posterUrl = this.extractPoster()
        val type = if (href.contains("serie") || href.contains("anime") || href.contains("desenho")) {
            TvType.TvSeries
        } else {
            TvType.Movie
        }
        return newAnimeSearchResponse(title, href, type) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=${query.trim().replace(" ", "+")}"
        val document = app.get(url, headers = defaultHeaders).document
        return document.select("ul.pm-ul-browse-videos li, div.pm-video-thumb").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = defaultHeaders).document
        val title = document.selectFirst("h1[itemprop=name], h1")?.text()?.trim() ?: "Título"
        val poster = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst("div.pm-video-thumb img")?.attr("src")
        )
        val plot = document.selectFirst("div[itemprop=description], div.pm-video-description")?.text()?.trim()

        val episodeLinks = document.select("div#list_episodes a, div.pm-video-description a[href*=.html], p a[href*=.html]")
            .filter { a ->
                val txt = a.text()
                txt.contains("Episódio", true) || txt.contains("Dublado", true) || txt.contains("Legendado", true)
            }

        return if (episodeLinks.size > 1) {
            val episodes = episodeLinks.mapNotNull { a ->
                val epUrl = fixUrl(a.attr("href"))
                val epName = a.text().trim()
                if (epName.isBlank()) null else newEpisode(epUrl) { this.name = epName }
            }.distinctBy { it.data }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, headers = defaultHeaders).document
        var found = false

        val iframeSrc = document.selectFirst("div#Player iframe, iframe[src*=player]")?.attr("src")
        if (!iframeSrc.isNullOrBlank()) {
            val fixedIframe = fixUrl(iframeSrc)
            val iframeDoc = app.get(fixedIframe, headers = defaultHeaders + ("Referer" to data)).document
            val videoUrl = iframeDoc.selectFirst("video source, source[type*=mp4]")?.attr("src")
                ?: Regex("""file\s*:\s*["']([^"']+\.mp4[^"']*)["']""").find(iframeDoc.html())?.groupValues?.get(1)

            if (!videoUrl.isNullOrBlank()) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} HD",
                        url = fixUrl(videoUrl),
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = fixedIframe
                    }
                )
                found = true
            }
        }
        return found
    }
}
