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
        val baseUrl = getActiveBaseUrl()
        val rawUrl = request.data.replace(Regex("^https?://[^/]+"), baseUrl)
        val url = if (page <= 1) rawUrl.removeSuffix("page/") else "${rawUrl}$page/"
        val document = app.get(url, headers = headersFor("$baseUrl/")).document
        val home = document.select("#archive-content article.item, div.items article.item, article.item")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleElement = this.selectFirst("div.data h3 a, h3 a, div.poster a") ?: return null
        val title = titleElement.text().trim()
            .ifEmpty { this.selectFirst("div.poster img, img")?.attr("alt")?.trim() ?: "" }
            .ifEmpty { return null }
        val href = fixUrlNull(titleElement.attr("href")) ?: return null
        val imgEl = this.selectFirst("div.poster img, img")
        val rawPoster = imgEl?.let { img ->
            img.attr("data-src").ifBlank { img.attr("data-lazy-src") }.ifBlank { img.attr("src") }
        }
        val posterUrl = fixUrlNull(rawPoster)
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val baseUrl = getActiveBaseUrl()
        val results = mutableListOf<SearchResponse>()

        val plusQuery = cleanQuery.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .joinToString("+") { URLEncoder.encode(it, "UTF-8") }

        val searchUrls = listOf(
            "$baseUrl/search/$plusQuery/",
            "$baseUrl/?s=${URLEncoder.encode(cleanQuery, "UTF-8")}"
        )

        for (searchUrl in searchUrls) {
            try {
                val searchDoc = app.get(searchUrl, headers = headersFor("$baseUrl/")).document
                val found = searchDoc.select("#archive-content article.item, div.items article.item, article.item")
                    .mapNotNull { it.toSearchResult() }
                if (found.isNotEmpty()) {
                    results.addAll(found)
                    break
                }
            } catch (_: Exception) {
            }
        }

        if (results.isEmpty()) {
            val pagesToCheck = listOf(
                "$baseUrl/genero/dublado/",
                "$baseUrl/genero/legendado/",
                "$baseUrl/anime/"
            )

            for (sectionUrl in pagesToCheck) {
                for (page in 1..2) {
                    try {
                        val pageUrl = if (page == 1) sectionUrl else "${sectionUrl}page/$page/"
                        val doc = app.get(pageUrl, headers = headersFor("$baseUrl/")).document
                        doc.select("#archive-content article.item, div.items article.item, article.item")
                            .mapNotNull { it.toSearchResult() }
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
            val letterUrls = listOf(
                "$baseUrl/genero/letra-$firstChar/",
                "$baseUrl/letra/$firstChar/"
            )
            for (letterUrl in letterUrls) {
                try {
                    val letterDoc = app.get(letterUrl, headers = headersFor("$baseUrl/")).document
                    val found = letterDoc.select("#archive-content article.item, div.items article.item, table tbody tr")
                        .mapNotNull { row ->
                            val link = row.selectFirst("div.data h3 a, td.bb a, a") ?: return@mapNotNull null
                            val title = link.text().trim()
                            if (!title.contains(cleanQuery, ignoreCase = true)) return@mapNotNull null
                            val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                            val poster = fixUrlNull(
                                row.selectFirst("img")?.let { img ->
                                    img.attr("data-src").ifBlank { img.attr("data-lazy-src") }.ifBlank { img.attr("src") }
                                }
                            )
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

        val candidateEmbeds = linkedSetOf<String>()

        document.select("div.playex div.play-box-iframe iframe, div.playex iframe, iframe").forEach { iframe ->
            val src = iframe.attr("src")
                .ifBlank { iframe.attr("data-src") }
                .ifBlank { iframe.attr("data-lazy-src") }
                .trim()
            fixUrlNull(src)?.let { candidateEmbeds.add(it) }
        }

        document.select("ul#playeroptionsul li.dooplay_player_option, [data-post][data-nume]").forEach { opt ->
            val post = opt.attr("data-post").trim()
            val nume = opt.attr("data-nume").trim()
            val type = opt.attr("data-type").trim().ifBlank { "tv" }
            if (post.isBlank() || nume.equals("trailer", true)) return@forEach

            val ajaxResp = runCatching {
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
                .forEach { m ->
                    val raw = m.groupValues[1].replace("\\/", "/").trim()
                    fixUrlNull(raw)?.let { candidateEmbeds.add(it) }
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
                val ok = bloggerExtractor.extractFromBlogger(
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
