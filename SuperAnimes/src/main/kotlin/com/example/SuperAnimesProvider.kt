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
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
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
        val home = document.select("div.box-anime").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a.tt, a.thumb") ?: return null
        val href = fixUrl(link.attr("href"))
        if (href.contains("/letra-")) return null

        val title = link.attr("title").ifBlank { link.text() }.trim()
        if (title.isBlank()) return null

        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        val encoded = cleanQuery.replace(" ", "+")
        val results = mutableListOf<SearchResponse>()

        try {
            val searchDoc = app.get(
                "$mainUrl/busca/?search_query=$encoded&btn-busca=",
                headers = defaultHeaders
            ).document
            searchDoc.select("div.box-anime").mapNotNull { it.toSearchResult() }
                .forEach { results.add(it) }
        } catch (_: Exception) {
        }

        if (results.isEmpty()) {
            val firstChar = cleanQuery.firstOrNull()?.lowercaseChar() ?: 'a'
            val letter = if (firstChar in 'a'..'z') firstChar.toString() else "todos"
            val fallbackUrls = listOf(
                "$mainUrl/animes-dublado/letra-$letter",
                "$mainUrl/anime/letra-$letter"
            )
            for (url in fallbackUrls) {
                try {
                    val doc = app.get(url, headers = defaultHeaders).document
                    doc.select("div.box-anime").mapNotNull { it.toSearchResult() }
                        .filter { it.name.contains(cleanQuery, ignoreCase = true) }
                        .forEach { results.add(it) }
                } catch (_: Exception) {
                }
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var targetUrl = url
        var document = app.get(targetUrl, headers = defaultHeaders).document

        if (targetUrl.contains("/videos/")) {
            val seriesHref = document.selectFirst("a:has(strong:contains(Ver todos Epis))")?.attr("href")
            if (!seriesHref.isNullOrBlank()) {
                targetUrl = fixUrl(seriesHref)
                document = app.get(targetUrl, headers = defaultHeaders).document
            }
        }

        val title = document.selectFirst("h1.tt-episodios span[itemprop=name], h1.tt-episodios, h2.tt-padrao")
            ?.text()?.replace("//", "")?.trim() ?: "Anime"

        val poster = fixUrlNull(
            document.selectFirst("div.info-anime div.thumb img")?.attr("src")
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )

        val plot = document.selectFirst("span[itemprop=description] p, span[itemprop=description]")
            ?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val year = document.selectFirst("span[itemprop=copyrightYear]")?.text()?.trim()?.toIntOrNull()

        val episodes = document.select("div.lista-episodios div.box-anime").mapNotNull { box ->
            val a = box.selectFirst("a.tt, a.thumb") ?: return@mapNotNull null
            val epUrl = fixUrl(a.attr("href"))
            if (!epUrl.contains("/videos/")) return@mapNotNull null
            val epName = a.attr("title").ifBlank { a.text() }.trim()
            val epThumb = fixUrlNull(box.selectFirst("img")?.attr("src"))
            newEpisode(epUrl) {
                this.name = epName
                this.posterUrl = epThumb
            }
        }.distinctBy { it.data }.ifEmpty {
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
            this.year = year
            addEpisodes(dubStatus, episodes)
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
