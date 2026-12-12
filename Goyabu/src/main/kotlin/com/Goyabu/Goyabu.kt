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

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url: String = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val doc = app.get(url, headers = headersFor("$mainUrl/")).document
        val items = doc.select("article, .anime-card, .item, .post").mapNotNull { el ->
            val link = el.selectFirst("a[href*='/anime/']") ?: el.selectFirst("a[href]") ?: return@mapNotNull null
            val href: String = fixUrl(link.attr("href"))
            val title: String = (el.selectFirst("h2, h3, .title, .headTitle")?.text()
                ?: link.attr("title")).trim()
            if (title.isBlank()) return@mapNotNull null

            val rawImg: String = el.selectFirst("img")?.let { img ->
                val ds = img.attr("data-src")
                if (ds.isNotBlank()) ds else img.attr("src")
            } ?: ""
            val poster: String? = if (rawImg.isNotBlank()) fixUrl(rawImg) else null

            newAnimeSearchResponse(title, href, TvType.Anime) {
                if (poster != null) {
                    posterUrl = poster
                }
            }
        }.distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean: String = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded: String = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = headersFor("$mainUrl/")).document

        return doc.select("article, .anime-card, .item, .post").mapNotNull { el ->
            val link = el.selectFirst("a[href*='/anime/']") ?: el.selectFirst("a[href]") ?: return@mapNotNull null
            val href: String = fixUrl(link.attr("href"))
            val title: String = (el.selectFirst("h2, h3, .title, .headTitle")?.text()
                ?: link.attr("title")).trim()
            if (title.isBlank()) return@mapNotNull null

            val rawImg: String = el.selectFirst("img")?.let { img ->
                val ds = img.attr("data-src")
                if (ds.isNotBlank()) ds else img.attr("src")
            } ?: ""
            val poster: String? = if (rawImg.isNotBlank()) fixUrl(rawImg) else null

            newAnimeSearchResponse(title, href, TvType.Anime) {
                if (poster != null) {
                    posterUrl = poster
                }
            }
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl: String = fixUrl(url)
        val doc = app.get(fixedUrl, headers = headersFor("$mainUrl/")).document

        val title: String = (doc.selectFirst("h1, .headTitle, .title-post")?.text()
            ?: "Anime").trim().ifBlank { "Anime" }

        val rawPoster: String = doc.selectFirst("meta[property='og:image']")?.attr("content")
            ?: doc.selectFirst("img.cover, .poster img, .thumb img")?.attr("src")
            ?: ""
        val poster: String? = if (rawPoster.isNotBlank()) fixUrl(rawPoster) else null

        val plot: String? = (doc.selectFirst("meta[name='description']")?.attr("content")
            ?: doc.selectFirst(".sinopse, .wp-content p")?.text())?.trim()

        val episodes = doc.select("#episodios-player a[href], .episodes-list a[href], .episodios a[href]")
            .mapIndexedNotNull { index, a ->
                val epUrl: String = fixUrl(a.attr("href"))
                if (epUrl.isBlank() || epUrl == fixedUrl) return@mapIndexedNotNull null
                val epNum: Int = a.selectFirst(".ep-num")?.text()?.trim()?.toIntOrNull()
                    ?: Regex("""(\d+)""").find(a.text())?.groupValues?.get(1)?.toIntOrNull()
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
