package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.jsoup.nodes.Element

class AnimesOnlineCCProvider : MainAPI() {
    override var mainUrl = "https://animesonlinecc.to"
    override var name = "AnimesOnlineCC"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/genero/dublado/page/" to "Animes Dublados",
        "$mainUrl/genero/legendado/page/" to "Animes Legendados",
        "$mainUrl/anime/page/" to "Todos os Animes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val document = app.get(url, headers = defaultHeaders).document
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
        val encoded = query.trim().replace(" ", "%20")
        val apiUrl = "$mainUrl/wp-json/wp/v2/search?search=$encoded&per_page=20"
        val results = mutableListOf<SearchResponse>()

        try {
            val jsonText = app.get(apiUrl, headers = defaultHeaders).text
            val jsonArray = JSONArray(jsonText)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val href = obj.optString("url")
                val rawTitle = obj.optString("title")
                if (href.contains("/anime/") && rawTitle.isNotBlank()) {
                    val cleanTitle = rawTitle.replace("&#8211;", "-").replace("&#038;", "&").trim()
                    results.add(
                        newAnimeSearchResponse(cleanTitle, fixUrl(href), TvType.Anime)
                    )
                }
            }
        } catch (_: Exception) {
        }

        if (results.isNotEmpty()) return results.distinctBy { it.url }

        val htmlUrl = "$mainUrl/?s=${query.trim().replace(" ", "+")}"
        val document = app.get(htmlUrl, headers = defaultHeaders).document
        return document.select("div.result-item article, div.items article.item").mapNotNull {
            val link = it.selectFirst("div.details div.title a, div.data h3 a, h3 a") ?: return@mapNotNull null
            val title = link.text().ifBlank { it.selectFirst("img")?.attr("alt") ?: "" }.trim()
            if (title.isBlank()) return@mapNotNull null
            val href = fixUrl(link.attr("href"))
            val posterUrl = fixUrlNull(it.selectFirst("img")?.attr("src"))
            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = posterUrl
            }
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = defaultHeaders).document
        val title = document.selectFirst("div.sheader div.data h1")?.text()
            ?.replace("Todos os Episodios Online", "", ignoreCase = true)
            ?.trim() ?: "Anime"

        val posterImg = document.selectFirst("div.sheader div.poster img")?.attr("src") ?: ""
        val ogImg = document.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        val poster = fixUrlNull(ogImg.ifBlank { posterImg })

        val plot = document.selectFirst("div.resumotemp div.wp-content p")?.text()?.trim()
        val year = document.selectFirst("div.sheader div.extra span.date")?.text()?.trim()?.toIntOrNull()

        val episodes = mutableListOf<Episode>()
        document.select("div#seasons div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li").forEach { epItem ->
                val link = epItem.selectFirst("div.episodiotitle a, div.imagen a") ?: return@forEach
                val epUrl = fixUrl(link.attr("href"))
                val epName = epItem.selectFirst("div.episodiotitle a")?.text()?.trim() ?: "Episódio"
                val epThumb = fixUrlNull(epItem.selectFirst("div.imagen img")?.attr("src"))
                val numText = epItem.selectFirst("div.numerando")?.text() ?: ""
                val epNum = Regex("(\\d+)").findAll(numText).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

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
        var found = false

        document.select("div.playex div.play-box-iframe iframe").forEach { iframe ->
            val src = iframe.attr("src")
            if (src.isNotBlank()) {
                val fixedSrc = fixUrl(src)
                if (loadExtractor(fixedSrc, data, subtitleCallback, callback)) {
                    found = true
                }
            }
        }
        return found
    }
}
