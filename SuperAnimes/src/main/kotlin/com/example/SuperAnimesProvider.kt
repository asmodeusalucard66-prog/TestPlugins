package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class SuperAnimesProvider : MainAPI() {
    override var mainUrl = "https://anitube22.vip"
    override var name = "Anitube"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Últimos Episódios",
        "$mainUrl/anime/page/" to "Animes Legendados",
        "$mainUrl/animes-dublado/page/" to "Animes Dublados",
        "$mainUrl/doramas/page/" to "Doramas",
        "$mainUrl/tokusatsu/page/" to "Tokusatsu"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (request.data == "$mainUrl/") request.data else "${request.data}$page"
        val document = app.get(targetUrl, headers = defaultHeaders).document
        val home = document.select("div.epi_loop_item, div.ani_loop_item, div.animepag_episodios_item, article").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a[href*=/anime/], a[href*=/video/], a") ?: return null
        val href = fixUrl(link.attr("href"))
        if (!href.contains("/anime/") && !href.contains("/video/")) return null

        val rawTitle = link.attr("title")
            .ifBlank { this.selectFirst("div.epi_loop_item_nome, div.ani_loop_item_nome, div.animepag_episodios_item_nome, h2, h3")?.text() ?: link.text() }
            .trim()
        if (rawTitle.isBlank()) return null

        val cleanTitle = rawTitle
            .replace(Regex("(?i)^Assistir\\s+"), "")
            .replace(Regex("(?i)\\s+(ep|epis[oó]dio)\\s*\\d+.*$"), "")
            .trim()
            .ifBlank { rawTitle }

        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newAnimeSearchResponse(cleanTitle, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = query.trim().replace(" ", "+")
        val document = app.get("$mainUrl/busca?s=$encoded", headers = defaultHeaders).document
        return document.select("div.ani_loop_item, div.epi_loop_item, div.animepag_episodios_item, article, div.mContainer a[href*=/anime/]").mapNotNull { el ->
            if (el.tagName() == "a") {
                val href = fixUrl(el.attr("href"))
                val title = el.attr("title").ifBlank { el.text() }.trim()
                if (title.isBlank()) null else newAnimeSearchResponse(title, href, TvType.Anime) {
                    this.posterUrl = fixUrlNull(el.selectFirst("img")?.attr("src"))
                }
            } else {
                el.toSearchResult()
            }
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var targetUrl = url
        var document = app.get(targetUrl, headers = defaultHeaders).document

        if (targetUrl.contains("/video/")) {
            val seriesHref = document.selectFirst("div.controles_ep a[href*=/anime/]")?.attr("href")
            if (!seriesHref.isNullOrBlank()) {
                targetUrl = fixUrl(seriesHref)
                document = app.get(targetUrl, headers = defaultHeaders).document
            }
        }

        val title = document.selectFirst("div.anime_container_titulo, h1.mContainer_title_small_content")
            ?.text()?.trim() ?: "Anime"

        val poster = fixUrlNull(
            document.selectFirst("div.anime_img img")?.attr("src")
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )

        val plot = document.selectFirst("div.sinopse_container_content")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val episodes = mutableListOf<Episode>()
        document.select("div.animepag_episodios_item").forEach { item ->
            val a = item.selectFirst("a[href*=/video/]") ?: return@forEach
            val epUrl = fixUrl(a.attr("href"))
            val epName = item.selectFirst("div.animepag_episodios_item_nome")?.text()?.trim()
                ?: a.attr("title").ifBlank { a.text() }.trim()
            val epThumb = fixUrlNull(item.selectFirst("img")?.attr("src"))
            episodes.add(
                newEpisode(epUrl) {
                    this.name = epName
                    this.posterUrl = epThumb
                }
            )
        }

        val finalEpisodes = episodes.distinctBy { it.data }.ifEmpty {
            listOf(newEpisode(url) { this.name = title })
        }

        val dubStatus = if (title.contains("Dublado", true) || targetUrl.contains("dublado", true)) {
            DubStatus.Dubbed
        } else {
            DubStatus.Subbed
        }

        return newAnimeLoadResponse(title, targetUrl, TvType.Anime) {
            this.posterUrl = poster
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
        val document = app.get(data, headers = defaultHeaders).document
        val contentUrl = document.selectFirst("meta[itemprop=contentURL]")?.attr("content")
        if (!contentUrl.isNullOrBlank()) {
            val hdUrl = contentUrl.replace("/iphonec/", "/app-hd/")
            if (hdUrl != contentUrl) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} HD",
                        url = hdUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = data
                    }
                )
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} SD",
                    url = contentUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = data
                }
            )
            return true
        }
        return false
    }
}
