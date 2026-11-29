package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class SuperAnimesProvider : MainAPI() {
    override var mainUrl = "https://superanimes.in"
    override var name = "Super Animes"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Últimos Lançamentos",
        "$mainUrl/animes-dublado?page=" to "Animes Dublados",
        "$mainUrl/anime?page=" to "Animes Legendados",
        "$mainUrl/tokusatsu?page=" to "Tokusatsu"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (request.data == "$mainUrl/") request.data else "${request.data}$page"
        val document = app.get(targetUrl, headers = defaultHeaders).document
        val home = document.select("div.box-anime, ul.lista-animes li").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a.tt, a.thumb, a[href*=/anime/], a[href*=/videos/]") ?: return null
        val href = fixUrl(link.attr("href"))
        if (!href.contains("/anime/") && !href.contains("/videos/")) return null
        if (href.contains("/letra-")) return null

        val title = link.attr("title").ifBlank { this.selectFirst("a.tt, h2, h3, span")?.text() ?: link.text() }.trim()
        if (title.isBlank()) return null

        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        val firstChar = cleanQuery.firstOrNull()?.lowercaseChar() ?: 'a'
        val letter = if (firstChar in 'a'..'z') firstChar.toString() else "todos"

        val urls = listOf(
            "$mainUrl/animes-dublado/letra-$letter",
            "$mainUrl/anime/letra-$letter"
        )

        val results = mutableListOf<SearchResponse>()
        for (url in urls) {
            val doc = app.get(url, headers = defaultHeaders).document
            doc.select("div.box-anime, ul.lista-animes li").mapNotNull { it.toSearchResult() }
                .filter { it.name.contains(cleanQuery, ignoreCase = true) }
                .forEach { results.add(it) }
        }
        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = defaultHeaders).document
        val title = document.selectFirst("h1, h2.tt-padrao")?.text()?.replace("//", "")?.trim() ?: "Anime"
        val imgSrc = document.selectFirst("div.img-anime img")?.attr("src") ?: ""
        val ogImg = document.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        val poster = fixUrlNull(imgSrc.ifBlank { ogImg })

        val sinopseTxt = document.selectFirst("div.sinopse")?.text() ?: ""
        val metaDesc = document.selectFirst("meta[name=description]")?.attr("content") ?: ""
        val plot = sinopseTxt.ifBlank { metaDesc }

        val seasonLink = document.selectFirst("a:contains(Ver todos Epis)")?.attr("href")
        val epDoc = if (!seasonLink.isNullOrBlank() && url.contains("/videos/")) {
            app.get(fixUrl(seasonLink), headers = defaultHeaders).document
        } else {
            document
        }

        val episodes = epDoc.select("a[href*=/videos/]").mapNotNull { a ->
            val epUrl = fixUrl(a.attr("href"))
            val epTitle = a.attr("title").ifBlank { a.text() }.trim()
            if (epTitle.isBlank() || epTitle.contains("Anterior", true) || epTitle.contains("Proximo", true)) {
                null
            } else {
                newEpisode(epUrl) {
                    this.name = epTitle
                }
            }
        }.distinctBy { it.data }.ifEmpty {
            listOf(newEpisode(url) { this.name = title })
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Dubbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, headers = defaultHeaders).document
        val sdUrl = document.selectFirst("link[itemprop=embedURL]")?.attr("href")
        if (!sdUrl.isNullOrBlank()) {
            val hdUrl = sdUrl.replace("/appsd2/", "/apphd2/")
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
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} SD",
                    url = sdUrl,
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
