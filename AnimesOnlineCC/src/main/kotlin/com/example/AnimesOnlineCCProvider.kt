package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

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

    private val mobileUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to mobileUserAgent,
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
        val baseUrl: String = getActiveBaseUrl()
        val rawUrl: String = request.data.replace(Regex("^https?://[^/]+"), baseUrl)
        val url: String = if (page <= 1) rawUrl.removeSuffix("page/") else "${rawUrl}$page/"
        val document = app.get(url, headers = headersFor("$baseUrl/")).document
        val home: List<SearchResponse> = document
            .select("#archive-content article.item, div.items article.item, article.item")
            .mapNotNull { el: Element -> el.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleElement: Element? = this.selectFirst("div.data h3 a, h3 a, div.poster a")
        if (titleElement == null) return null

        val imgEl: Element? = this.selectFirst("div.poster img, img")
        val title: String = titleElement.text().trim()
            .ifEmpty { imgEl?.attr("alt")?.trim().orEmpty() }
            .ifEmpty { return null }

        val href: String? = fixUrlNull(titleElement.attr("href"))
        if (href.isNullOrBlank()) return null

        val rawPoster: String = imgEl?.let { img: Element ->
            val dataSrc: String = img.attr("data-src")
            val lazySrc: String = img.attr("data-lazy-src")
            val srcAttr: String = img.attr("src")
            when {
                dataSrc.isNotBlank() -> dataSrc
                lazySrc.isNotBlank() -> lazySrc
                else -> srcAttr
            }
        }.orEmpty()

        val posterUrl: String? = fixUrlNull(rawPoster)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery: String = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val baseUrl: String = getActiveBaseUrl()
        val results = mutableListOf<SearchResponse>()

        val plusQuery: String = cleanQuery.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .joinToString("+") { part: String -> URLEncoder.encode(part, "UTF-8") }

        val searchUrls: List<String> = listOf(
            "$baseUrl/search/$plusQuery/",
            "$baseUrl/?s=${URLEncoder.encode(cleanQuery, "UTF-8")}"
        )

        for (searchUrl in searchUrls) {
            try {
                val searchDoc = app.get(searchUrl, headers = headersFor("$baseUrl/")).document
                val found: List<SearchResponse> = searchDoc
                    .select("#archive-content article.item, div.items article.item, article.item")
                    .mapNotNull { el: Element -> el.toSearchResult() }
                if (found.isNotEmpty()) {
                    results.addAll(found)
                    break
                }
            } catch (_: Exception) {
            }
        }

        if (results.isEmpty()) {
            val pagesToCheck: List<String> = listOf(
                "$baseUrl/genero/dublado/",
                "$baseUrl/genero/legendado/",
                "$baseUrl/anime/"
            )

            for (sectionUrl in pagesToCheck) {
                for (page in 1..2) {
                    try {
                        val pageUrl: String = if (page == 1) sectionUrl else "${sectionUrl}page/$page/"
                        val doc = app.get(pageUrl, headers = headersFor("$baseUrl/")).document
                        doc.select("#archive-content article.item, div.items article.item, article.item")
                            .mapNotNull { el: Element -> el.toSearchResult() }
                            .filter { item: SearchResponse -> item.name.contains(cleanQuery, ignoreCase = true) }
                            .forEach { item: SearchResponse -> results.add(item) }
                    } catch (_: Exception) {
                    }
                }
                if (results.isNotEmpty()) break
            }
        }

        val firstChar: Char = cleanQuery.firstOrNull()?.lowercaseChar() ?: 'a'
        if (results.isEmpty() && firstChar in 'a'..'z') {
            val letterUrls: List<String> = listOf(
                "$baseUrl/genero/letra-$firstChar/",
                "$baseUrl/letra/$firstChar/"
            )
            for (letterUrl in letterUrls) {
                try {
                    val letterDoc = app.get(letterUrl, headers = headersFor("$baseUrl/")).document
                    val found: List<SearchResponse> = letterDoc
                        .select("#archive-content article.item, div.items article.item, table tbody tr")
                        .mapNotNull { row: Element ->
                            val link: Element? = row.selectFirst("div.data h3 a, td.bb a, a")
                            if (link == null) return@mapNotNull null
                            val title: String = link.text().trim()
                            if (!title.contains(cleanQuery, ignoreCase = true)) return@mapNotNull null
                            val href: String? = fixUrlNull(link.attr("href"))
                            if (href.isNullOrBlank()) return@mapNotNull null

                            val img: Element? = row.selectFirst("img")
                            val rawPoster: String = img?.let { el: Element ->
                                val dSrc: String = el.attr("data-src")
                                val lSrc: String = el.attr("data-lazy-src")
                                val sAttr: String = el.attr("src")
                                when {
                                    dSrc.isNotBlank() -> dSrc
                                    lSrc.isNotBlank() -> lSrc
                                    else -> sAttr
                                }
                            }.orEmpty()
                            val poster: String? = fixUrlNull(rawPoster)

                            newAnimeSearchResponse(title, href, TvType.Anime) {
                                this.posterUrl = poster
                            }
                        }
                    if (found.isNotEmpty()) {
                        results.addAll(found)
                        break
                    }
                } catch (_: Exception) {
                }
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val baseUrl: String = getActiveBaseUrl()
        val fixedUrl: String = fixUrl(url)
        val document = app.get(fixedUrl, headers = headersFor("$baseUrl/")).document

        val title: String = document.selectFirst("div.sheader div.data h1")?.text()
            ?.replace("Todos os Episodios Online", "", ignoreCase = true)
            ?.trim()
            ?.ifBlank { "Anime" }
            ?: "Anime"

        val posterImg: String = document.selectFirst("div.sheader div.poster img")?.attr("src").orEmpty()
        val ogImg: String = document.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()
        val poster: String? = fixUrlNull(if (ogImg.isNotBlank()) ogImg else posterImg)

        val plot: String? = document.selectFirst("div.resumotemp div.wp-content p")?.text()?.trim()
        val year: Int? = document.selectFirst("div.sheader div.extra span.date")?.text()?.trim()?.toIntOrNull()

        val episodes = mutableListOf<Episode>()
        document.select("div#seasons div.se-c").forEach { seasonBlock: Element ->
            val seasonNum: Int = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li").forEach { epItem: Element ->
                val link: Element? = epItem.selectFirst("div.episodiotitle a, div.imagen a")
                if (link == null) return@forEach
                val epUrl: String = fixUrl(link.attr("href"))
                val epName: String = epItem.selectFirst("div.episodiotitle a")?.text()?.trim()
                    ?.ifBlank { "Episódio" }
                    ?: "Episódio"
                val epThumb: String? = fixUrlNull(epItem.selectFirst("div.imagen img")?.attr("src"))
                val numText: String = epItem.selectFirst("div.numerando")?.text().orEmpty()
                val epNum: Int? = Regex("(\\d+)").findAll(numText).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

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

        val dubStatus: DubStatus = if (title.contains("Dublado", true)) DubStatus.Dubbed else DubStatus.Subbed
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
        val baseUrl: String = getActiveBaseUrl()
        val fixedData: String = fixUrl(data)
        val document = app.get(fixedData, headers = headersFor("$baseUrl/")).document
        var found = false

        val candidateEmbeds = linkedSetOf<String>()

        document.select("div.playex div.play-box-iframe iframe, div.playex iframe, iframe").forEach { iframe: Element ->
            val srcAttr: String = iframe.attr("src")
            val dataSrcAttr: String = iframe.attr("data-src")
            val lazySrcAttr: String = iframe.attr("data-lazy-src")
            val rawSrc: String = when {
                srcAttr.isNotBlank() -> srcAttr
                dataSrcAttr.isNotBlank() -> dataSrcAttr
                else -> lazySrcAttr
            }.trim()

            fixUrlNull(rawSrc)?.let { url: String -> candidateEmbeds.add(url) }
        }

        document.select("ul#playeroptionsul li.dooplay_player_option, [data-post][data-nume]").forEach { opt: Element ->
            val post: String = opt.attr("data-post").trim()
            val nume: String = opt.attr("data-nume").trim()
            val rawType: String = opt.attr("data-type").trim()
            val type: String = if (rawType.isBlank()) "tv" else rawType
            if (post.isBlank() || nume.equals("trailer", true)) return@forEach

            val ajaxResp: String = runCatching {
                app.post(
                    url = "$baseUrl/wp-admin/admin-ajax.php",
                    data = mapOf(
                        "action" to "doo_player_ajax",
                        "post" to post,
                        "nume" to nume,
                        "type" to type
                    ),
                    headers = headersFor(fixedData) + mapOf("X-Requested-With" to "XMLHttpRequest"),
                    timeout = 10
                ).text
            }.getOrNull().orEmpty()

            Regex("""(?:embed_url["']?\s*:\s*["']|src=["'])([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(ajaxResp)
                .forEach { m: MatchResult ->
                    val raw: String = m.groupValues[1].replace("\\/", "/").trim()
                    fixUrlNull(raw)?.let { url: String -> candidateEmbeds.add(url) }
                }
        }

        val bloggerExtractor = Extractor(
            defaultBaseUrl = baseUrl,
            defaultSourceName = name
        )
        val emittedUrls = mutableSetOf<String>()

        for (embedUrl in candidateEmbeds) {
            if (bloggerExtractor.isBlocked(embedUrl)) continue

            if (embedUrl.contains("blogger.com/video.g", ignoreCase = true) ||
                embedUrl.contains("/video.g", ignoreCase = true)
            ) {
                val ok: Boolean = bloggerExtractor.extractFromBlogger(
                    bloggerUrl = embedUrl,
                    refererUrl = fixedData,
                    sourceName = name,
                    labelPrefix = "$name Player",
                    emitted = emittedUrls,
                    callback = callback
                )
                if (ok) {
                    found = true
                    continue
                }
            }

            if (loadExtractor(embedUrl, fixedData, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }
}
