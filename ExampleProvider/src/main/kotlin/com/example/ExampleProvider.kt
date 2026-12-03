package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://redecanais.in"
    override var name = "RedeCanais"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon
    )

    private val backupUrls = listOf(
        "https://redecanais.in",
        "https://redecanais.in",
        "https://redecanais.ga",
        "https://redecanais.dev",
        "https://redecanais.ee",
        "https://redecanais.ps",
        "https://redecanais.la"
    )

    private var resolvedUrl: String? = null

    private suspend fun getActiveUrl(): String {
        resolvedUrl?.let { return it }
        for (url in backupUrls) {
            try {
                val res = app.get(url, timeout = 4)
                if (res.isSuccessful && res.text.contains("RedeCanais", ignoreCase = true)) {
                    resolvedUrl = url
                    mainUrl = url
                    return url
                }
            } catch (_: Exception) {
            }
        }
        return mainUrl
    }

    override val mainPage = mainPageOf(
        "browse-filmes-videos-1-date.html" to "Filmes Adicionados",
        "browse-series-videos-1-date.html" to "Séries Adicionadas",
        "browse-animes-videos-1-date.html" to "Animes Adicionados",
        "browse-desenhos-videos-1-date.html" to "Desenhos Adicionados"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val baseUrl = getActiveUrl()
        val pageUrl = request.data.replace("-1-date.html", "-$page-date.html")
        val document = app.get("$baseUrl/$pageUrl").document
        val items = document.select("li.col-xs-6, div.pm-video-thumb")
        val home = items.mapNotNull { it.toSearchResult(baseUrl) }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(baseUrl: String): SearchResponse? {
        val linkTag: Element = this.selectFirst("a[href]") ?: return null
        val href = fixUrl(linkTag.attr("href"), baseUrl)

        val titleEl: Element? = this.selectFirst("h3 a, .pm-title-link, img")
        val title: String = titleEl?.let {
            it.attr("title").ifBlank { it.attr("alt").ifBlank { it.text() } }
        }?.trim() ?: return null

        val imgEl: Element? = this.selectFirst("img")
        val rawImg: String? = imgEl?.let { it.attr("data-echo").ifBlank { it.attr("src") } }
        val posterUrl: String? = fixUrlNull(rawImg, baseUrl)

        val isMovie = href.contains("-dublado-", ignoreCase = true) &&
                !href.contains("temporada", ignoreCase = true) &&
                !href.contains("episodio", ignoreCase = true)

        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
            }
        }
    }

    private fun fixUrl(url: String, baseUrl: String): String {
        if (url.startsWith("http")) return url
        return if (url.startsWith("/")) "$baseUrl$url" else "$baseUrl/$url"
    }

    private fun fixUrlNull(url: String?, baseUrl: String): String? {
        if (url.isNullOrBlank()) return null
        return fixUrl(url, baseUrl)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val baseUrl = getActiveUrl()
        val document = app.get("$baseUrl/browse.php?keywords=${query.trim().replace(" ", "+")}").document
        val items = document.select("li.col-xs-6, div.pm-video-thumb")
        return items.mapNotNull { it.toSearchResult(baseUrl) }
    }

    override suspend fun load(url: String): LoadResponse {
        val baseUrl = getActiveUrl()
        val targetUrl = url.replace(Regex("https?://[^/]+"), baseUrl)
        val document = app.get(targetUrl).document

        val titleEl: Element? = document.selectFirst("h1, div.pm-video-heading h1")
        val title: String = titleEl?.text()?.trim() ?: "Sem título"

        val posterMeta: Element? = document.selectFirst("meta[property=og:image]")
        val poster: String? = fixUrlNull(posterMeta?.attr("content"), baseUrl)

        val descEl: Element? = document.selectFirst("div.pm-video-description p, meta[name=description]")
        val description: String? = descEl?.let { it.text().ifBlank { it.attr("content") } }

        val episodeLinks = document.select("div.pm-video-description a[href*=-episodio-], a[href*=player3]")
        if (episodeLinks.isEmpty()) {
            return newMovieLoadResponse(title, targetUrl, TvType.Movie, targetUrl) {
                this.posterUrl = poster
                this.plot = description
            }
        }

        var currentSeason = 1
        val episodes = mutableListOf<Episode>()
        val descNodes = document.select("div.pm-video-description p, div.pm-video-description a")

        for (el in descNodes) {
            val text = el.text().trim()
            val seasonMatch = Regex("(\\d+)[ªºa]?\\s*Temporada", RegexOption.IGNORE_CASE).find(text)
            if (seasonMatch != null) {
                currentSeason = seasonMatch.groupValues[1].toIntOrNull() ?: currentSeason
            }
            if (el.tagName() == "a" && el.attr("href").contains("episodio", ignoreCase = true)) {
                val epUrl = fixUrl(el.attr("href"), baseUrl)
                val epNum = Regex("Epis[oó]dio\\s*(\\d+)", RegexOption.IGNORE_CASE)
                    .find(text)?.groupValues?.get(1)?.toIntOrNull()
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = text.ifBlank { "Episódio ${episodes.size + 1}" }
                        this.season = currentSeason
                        this.episode = epNum ?: (episodes.size + 1)
                    }
                )
            }
        }

        return newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val baseUrl = getActiveUrl()
        val targetUrl = data.replace(Regex("https?://[^/]+"), baseUrl)
        val document = app.get(targetUrl, referer = baseUrl).document

        val iframeEl: Element? = document.selectFirst("iframe[src*=player], iframe[src*=redecanaistv], iframe[src*=rc]")
        val iframeSrc: String = iframeEl?.attr("src")?.let { fixUrl(it, baseUrl) } ?: targetUrl

        val playerDoc = app.get(iframeSrc, referer = targetUrl).text

        val directStream: String? = Regex("""["'](https?://[^"']+\.(?:mp4|m3u8)[^"']*)["']""")
            .find(playerDoc)?.groupValues?.getOrNull(1)

        if (!directStream.isNullOrBlank()) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name (1080p)",
                    url = directStream,
                    type = if (directStream.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = iframeSrc
                    this.quality = Qualities.P1080.value
                }
            )
            return true
        }

        loadExtractor(iframeSrc, targetUrl, subtitleCallback, callback)
        return true
    }
}
