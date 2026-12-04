package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class AnimesOnlineCCProvider : MainAPI() {
    private val knownDomains = listOf(
        "https://animesonlinecc.to"
    )

    override var mainUrl = knownDomains.first()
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

    private fun headersFor(refererUrl: String = "$mainUrl/"): Map<String, String> =
        defaultHeaders + mapOf("Referer" to refererUrl)

    private suspend fun getActiveBaseUrl(): String {
        for (domain in knownDomains) {
            try {
                val res = app.get(domain, headers = headersFor("$domain/"), timeout = 10)
                if (res.isSuccessful) {
                    mainUrl = domain
                    return domain
                }
            } catch (_: Exception) {
            }
        }
        return mainUrl
    }

    override val mainPage = mainPageOf(
        "$mainUrl/genero/dublado/page/" to "Animes Dublados",
        "$mainUrl/genero/legendado/page/" to "Animes Legendados",
        "$mainUrl/anime/page/" to "Todos os Animes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val baseUrl = getActiveBaseUrl()
        val rawUrl = request.data.replace(Regex("^https?://[^/]+"), baseUrl)
        val url = if (page <= 1) rawUrl.removeSuffix("page/") else "${rawUrl}$page/"
        val document = app.get(url, headers = headersFor("$baseUrl/")).document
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
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val baseUrl = getActiveBaseUrl()
        val results = mutableListOf<SearchResponse>()

        try {
            val encoded = java.net.URLEncoder.encode(cleanQuery, "UTF-8")
            val searchDoc = app.get("$baseUrl/?s=$encoded", headers = headersFor("$baseUrl/")).document
            searchDoc.select("div.items article.item").mapNotNull { it.toSearchResult() }
                .forEach { results.add(it) }
        } catch (_: Exception) {
        }

        if (results.isEmpty()) {
            val pagesToCheck = listOf(
                "$baseUrl/genero/dublado/",
                "$baseUrl/genero/legendado/",
                "$baseUrl/anime/"
            )

            for (sectionUrl in pagesToCheck) {
                for (page in 1..3) {
                    try {
                        val pageUrl = if (page == 1) sectionUrl else "${sectionUrl}page/$page/"
                        val doc = app.get(pageUrl, headers = headersFor("$baseUrl/")).document
                        doc.select("div.items article.item").mapNotNull { it.toSearchResult() }
                            .filter { it.name.contains(cleanQuery, ignoreCase = true) }
                            .forEach { results.add(it) }
                    } catch (_: Exception) {
                    }
                }
                if (results.isNotEmpty()) break
            }
        }

        val firstChar = cleanQuery.firstOrNull()?.lowercaseChar() ?: 'a'
        if (results.isEmpty() && firstChar in 'a'..'z') {
            try {
                val letterDoc = app.get("$baseUrl/letra/$firstChar/", headers = headersFor("$baseUrl/")).document
                letterDoc.select("div.items article.item, table tbody tr").mapNotNull { row ->
                    val link = row.selectFirst("div.data h3 a, td.bb a, a") ?: return@mapNotNull null
                    val title = link.text().trim()
                    if (!title.contains(cleanQuery, ignoreCase = true)) return@mapNotNull null
                    val href = fixUrl(link.attr("href"))
                    val poster = fixUrlNull(row.selectFirst("img")?.attr("src"))
                    newAnimeSearchResponse(title, href, TvType.Anime) {
                        this.posterUrl = poster
                    }
                }.forEach { results.add(it) }
            } catch (_: Exception) {
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val baseUrl = getActiveBaseUrl()
        val fixedUrl = fixUrl(url)
        val document = app.get(fixedUrl, headers = headersFor("$baseUrl/")).document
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
        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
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
        val baseUrl = getActiveBaseUrl()
        val fixedData = fixUrl(data)
        val document = app.get(fixedData, headers = headersFor("$baseUrl/")).document
        var found = false

        val iframes = document.select("div.playex div.play-box-iframe iframe, iframe").mapNotNull { iframe ->
            val src = iframe.attr("src").trim()
            if (src.isBlank()) null else fixUrl(src)
        }.distinct()

        val videoplaybackRegex = Regex("""https?://[^\s"'<>\\]+googlevideo\.com/videoplayback[^\s"'<>\\]*""")

        for (iframeUrl in iframes) {
            if (iframeUrl.contains("blogger.com/video.g", ignoreCase = true)) {
                try {
                    val bloggerHtml = app.get(iframeUrl, headers = headersFor(fixedData)).text
                    val streamUrls = videoplaybackRegex.findAll(bloggerHtml)
                        .map { match ->
                            match.value
                                .replace("\\u0026", "&")
                                .replace("\\/", "/")
                                .replace("&amp;", "&")
                        }
                        .distinct()
                        .toList()

                    if (streamUrls.isNotEmpty()) {
                        streamUrls.forEachIndexed { idx, streamUrl ->
                            val label = if (streamUrls.size > 1) "$name - Blogger #${idx + 1}" else "$name - Blogger"
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = label,
                                    url = streamUrl,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "https://www.blogger.com/"
                                    this.headers = mapOf(
                                        "User-Agent" to defaultHeaders["User-Agent"]!!,
                                        "Referer" to "https://www.blogger.com/"
                                    )
                                    this.quality = Qualities.Unknown.value
                                }
                            )
                            found = true
                        }
                        continue
                    }
                } catch (_: Exception) {
                }
            }

            if (loadExtractor(iframeUrl, fixedData, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }
}
