package com.Goyabu

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Element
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

    private fun headersFor(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to mobileUa,
        "Referer" to referer,
        "Origin" to mainUrl
    )

    override val mainPage = mainPageOf(
        "$mainUrl/genero/dublado/page/" to "Animes Dublados",
        "$mainUrl/genero/legendado/page/" to "Animes Legendados",
        "$mainUrl/lancamentos/page/" to "Lançamentos"
    )

    private fun parseSearchCard(el: Element): SearchResponse? {
        val linkEl = el.selectFirst("a[href*='/anime/']") ?: el.selectFirst("a[href]") ?: return null
        val rawHref = linkEl.attr("href")
        if (rawHref.isBlank()) return null

        val href = fixUrl(rawHref)
        val rawTitle = el.selectFirst("h2, h3, .title, .headTitle")?.text()
            ?: linkEl.attr("title")
        val title = rawTitle.orEmpty().trim()
        if (title.isBlank()) return null

        val imgEl = el.selectFirst("img")
        val dataSrc = imgEl?.attr("data-src").orEmpty()
        val src = imgEl?.attr("src").orEmpty()
        val chosenImg = dataSrc.ifBlank { src }
        val poster = if (chosenImg.isNotBlank()) fixUrl(chosenImg) else null

        val isDub = el.text().contains("Dublado", ignoreCase = true) ||
            title.contains("Dublado", ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            if (poster != null) {
                this.posterUrl = poster
            }
            addDubStatus(dubExist = isDub, subExist = !isDub)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val doc = app.get(url, headers = headersFor("$mainUrl/")).document
        val items = doc.select("article, .anime-card, .item, .post")
            .mapNotNull { el -> parseSearchCard(el) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = headersFor("$mainUrl/")).document
        return doc.select("article, .anime-card, .item, .post")
            .mapNotNull { el -> parseSearchCard(el) }
            .distinctBy { it.url }
    }

    private fun extractEpisodesFromElement(root: Element, pageUrl: String): List<Episode> {
        return root.select("#episodios-player a[href], .episodes-list a[href], .episodios a[href]")
            .mapIndexedNotNull { index, a ->
                val rawEpUrl = a.attr("href")
                if (rawEpUrl.isBlank()) return@mapIndexedNotNull null
                val epUrl = fixUrl(rawEpUrl)
                if (epUrl.isBlank() || epUrl == pageUrl || epUrl.contains("/anime/")) {
                    return@mapIndexedNotNull null
                }

                val isEpLink = Regex("""/\d+/?$""").containsMatchIn(epUrl) ||
                    epUrl.contains("/episodio", ignoreCase = true) ||
                    a.text().contains("epis", ignoreCase = true)
                if (!isEpLink) return@mapIndexedNotNull null

                val rawEpNum = a.selectFirst(".ep-num")?.text().orEmpty()
                val epNum = rawEpNum.trim().toIntOrNull()
                    ?: Regex("""(\d+)""").find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (index + 1)

                newEpisode(epUrl) {
                    this.name = "Episódio $epNum"
                    this.episode = epNum
                }
            }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(fixedUrl, headers = headersFor("$mainUrl/")).document
        val rawHtml = doc.html()

        val rawTitle = doc.selectFirst("h1, .headTitle, .title-post")?.text().orEmpty()
        val title = rawTitle.trim().ifBlank { "Anime" }

        val ogImg = doc.selectFirst("meta[property='og:image']")?.attr("content").orEmpty()
        val coverImg = doc.selectFirst("img.cover, .poster img, .thumb img")?.attr("src").orEmpty()
        val chosenPoster = ogImg.ifBlank { coverImg }
        val poster = if (chosenPoster.isNotBlank()) fixUrl(chosenPoster) else null

        val rawPlot = doc.selectFirst("meta[name='description']")?.attr("content")
            ?: doc.selectFirst(".sinopse, .wp-content p")?.text()
        val plot = rawPlot?.trim()

        val episodes = mutableListOf<Episode>()

        // Tenta carregar a lista completa paginada via admin-ajax.php (get_anime_episodes)
        val animeId = Regex("""anime_id["']?\s*[:=]\s*["']?(\d+)""")
            .find(rawHtml)?.groupValues?.getOrNull(1)
        if (!animeId.isNullOrBlank()) {
            val ajaxDoc = try {
                app.get(
                    "$mainUrl/wp-admin/admin-ajax.php?action=get_anime_episodes&anime_id=$animeId",
                    headers = headersFor(fixedUrl)
                ).document
            } catch (_: Exception) {
                null
            }
            if (ajaxDoc != null) {
                episodes.addAll(extractEpisodesFromElement(ajaxDoc, fixedUrl))
            }
        }

        // Complementa com os episódios presentes no HTML inicial
        episodes.addAll(extractEpisodesFromElement(doc, fixedUrl))

        val finalEpisodes = episodes
            .distinctBy { it.data }
            .sortedBy { it.episode }

        val badgeText = doc.select(".dub, .audio, .tag, .badge, .info, h1").text()
        val dubStatus = if (
            title.contains("Dublado", ignoreCase = true) ||
            badgeText.contains("Dublado", ignoreCase = true)
        ) {
            DubStatus.Dubbed
        } else {
            DubStatus.Subbed
        }

        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
            if (poster != null) {
                this.posterUrl = poster
            }
            this.plot = plot
            addEpisodes(dubStatus, finalEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = fixUrl(data)
        return GoyabuExtractor.extractVideoLinks(
            episodeUrl = episodeUrl,
            sourceName = name,
            labelPrefix = name,
            callback = callback
        )
    }
}
