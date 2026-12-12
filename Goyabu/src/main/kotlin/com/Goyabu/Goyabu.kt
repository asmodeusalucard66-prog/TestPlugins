package com.Goyabu

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

class Goyabu(override var mainUrl: String = "https://goyabu.io") : MainAPI() {
    override var name = "Goyabu"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val mobileUa =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun headersFor(referer: String = "$mainUrl/") = mapOf(
        "User-Agent" to mobileUa,
        "Referer" to referer,
        "Origin" to mainUrl
    )

    override val mainPage = mainPageOf(
        "$mainUrl/genero/dublado/page/" to "Animes Dublados",
        "$mainUrl/genero/legendado/page/" to "Animes Legendados",
        "$mainUrl/lancamentos/page/" to "Lançamentos"
    )

    private fun parseSearchCard(el: org.jsoup.nodes.Element): SearchResponse? {
        val linkEl = el.selectFirst("a[href*='/anime/']") ?: el.selectFirst("a[href]") ?: return null
        val rawHref: String? = linkEl.attr("href")
        if (rawHref.isNullOrBlank()) return null
        val href: String = fixUrl(rawHref)

        val rawTitle: String? = el.selectFirst("h2, h3, .title, .headTitle")?.text()
            ?: linkEl.attr("title")
        val title: String = rawTitle?.trim().orEmpty()
        if (title.isBlank()) return null

        val imgEl = el.selectFirst("img")
        val dataSrc: String? = imgEl?.attr("data-src")
        val src: String? = imgEl?.attr("src")
        val chosenImg: String = when {
            !dataSrc.isNullOrBlank() -> dataSrc
            !src.isNullOrBlank() -> src
            else -> ""
        }
        val poster: String? = if (chosenImg.isNotBlank()) fixUrl(chosenImg) else null

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            if (poster != null) {
                posterUrl = poster
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url: String = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val doc = app.get(url, headers = headersFor("$mainUrl/")).document
        val items = doc.select("article, .anime-card, .item, .post")
            .mapNotNull { el -> parseSearchCard(el) }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean: String = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded: String = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = headersFor("$mainUrl/")).document

        return doc.select("article, .anime-card, .item, .post")
            .mapNotNull { el -> parseSearchCard(el) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl: String = fixUrl(url)
        val doc = app.get(fixedUrl, headers = headersFor("$mainUrl/")).document

        val rawTitle: String? = doc.selectFirst("h1, .headTitle, .title-post")?.text()
        val title: String = rawTitle?.trim()?.ifBlank { "Anime" } ?: "Anime"

        val ogImg: String? = doc.selectFirst("meta[property='og:image']")?.attr("content")
        val coverImg: String? = doc.selectFirst("img.cover, .poster img, .thumb img")?.attr("src")
        val chosenPoster: String = when {
            !ogImg.isNullOrBlank() -> ogImg
            !coverImg.isNullOrBlank() -> coverImg
            else -> ""
        }
        val poster: String? = if (chosenPoster.isNotBlank()) fixUrl(chosenPoster) else null

        val rawPlot: String? = doc.selectFirst("meta[name='description']")?.attr("content")
            ?: doc.selectFirst(".sinopse, .wp-content p")?.text()
        val plot: String? = rawPlot?.trim()

        val episodes = doc.select("#episodios-player a[href], .episodes-list a[href], .episodios a[href]")
            .mapIndexedNotNull { index, a ->
                val rawEpUrl: String? = a.attr("href")
                if (rawEpUrl.isNullOrBlank()) return@mapIndexedNotNull null
                val epUrl: String = fixUrl(rawEpUrl)
                if (epUrl.isBlank() || epUrl == fixedUrl) return@mapIndexedNotNull null

                val rawEpNum: String? = a.selectFirst(".ep-num")?.text()
                val epNum: Int = rawEpNum?.trim()?.toIntOrNull()
                    ?: Regex("""(\d+)""").find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (index + 1)

                newEpisode(epUrl) {
                    name = "Episódio $epNum"
                    episode = epNum
                }
            }
            .distinctBy { it.data }
            .sortedBy { it.episode }

        val dubStatus = if (title.contains("Dublado", ignoreCase = true)) {
            DubStatus.Dubbed
        } else {
            DubStatus.Subbed
        }

        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
            if (poster != null) {
                posterUrl = poster
            }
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
        val episodeUrl: String = fixUrl(data)
        return GoyabuExtractor.extractVideoLinks(
            episodeUrl = episodeUrl,
            sourceName = name,
            labelPrefix = name,
            callback = callback
        )
    }
}
