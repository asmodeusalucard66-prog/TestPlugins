package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import org.jsoup.nodes.Element

class SuperAnimesProvider : MainAPI() {
    private val knownDomains = listOf(
        "https://www.gashita.info",
        "https://anitube22.vip"
    )

    override var mainUrl = "https://www.gashita.info"
    override var name = "Anitube"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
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
        "$mainUrl/" to "Últimos Episódios",
        "$mainUrl/anime/page/" to "Animes Legendados",
        "$mainUrl/animes-dublado/page/" to "Animes Dublados",
        "$mainUrl/doramas/page/" to "Doramas",
        "$mainUrl/tokusatsu/page/" to "Tokusatsu"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val baseUrl = getActiveBaseUrl()
        val rawUrl = request.data.replace(Regex("^https?://[^/]+"), baseUrl)
        val targetUrl = if (rawUrl == "$baseUrl/") rawUrl else "$rawUrl$page"
        val document = app.get(targetUrl, headers = headersFor("$baseUrl/")).document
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
        val baseUrl = getActiveBaseUrl()
        val encoded = query.trim().replace(" ", "+")
        val document = app.get("$baseUrl/busca?s=$encoded", headers = headersFor("$baseUrl/")).document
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
        val baseUrl = getActiveBaseUrl()
        var targetUrl = fixUrl(url)
        var document = app.get(targetUrl, headers = headersFor("$baseUrl/")).document

        if (targetUrl.contains("/video/")) {
            val seriesHref = document.selectFirst("div.controles_ep a[href*=/anime/]")?.attr("href")
            if (!seriesHref.isNullOrBlank()) {
                targetUrl = fixUrl(seriesHref)
                document = app.get(targetUrl, headers = headersFor("$baseUrl/")).document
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

    private fun decodeParamUrl(raw: String): String =
        try {
            URLDecoder.decode(raw, "UTF-8").trim()
        } catch (_: Exception) {
            raw.trim()
        }

    private suspend fun emitStreamUrl(
        rawUrl: String,
        refererUrl: String,
        label: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = rawUrl
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim()
        if (cleanUrl.isBlank() || !cleanUrl.startsWith("http") || !emittedUrls.add(cleanUrl)) {
            return false
        }

        val linkType = if (cleanUrl.contains(".m3u8", ignoreCase = true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = label,
                url = cleanUrl,
                type = linkType
            ) {
                this.referer = refererUrl
            }
        )
        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val baseUrl = getActiveBaseUrl()
        val fixedData = fixUrl(data)
        val response = app.get(fixedData, headers = headersFor("$baseUrl/"))
        val document = response.document
        val html = response.text
        val emittedUrls = mutableSetOf<String>()
        var found = false

        val contentUrl = document.selectFirst("meta[itemprop=contentURL]")?.attr("content")?.trim()
        if (!contentUrl.isNullOrBlank()) {
            val fixedContent = fixUrl(contentUrl)
            if (emitStreamUrl(fixedContent, fixedData, "$name Principal", emittedUrls, callback)) {
                found = true
            }
            for (pair in listOf("/iphoneb/" to "/app-hd/", "/iphonec/" to "/app-hd/", "/iphone/" to "/app-hd/")) {
                if (fixedContent.contains(pair.first)) {
                    val altUrl = fixedContent.replace(pair.first, pair.second)
                    if (emitStreamUrl(altUrl, fixedData, "$name HD", emittedUrls, callback)) {
                        found = true
                    }
                }
            }
        }

        val queryUrlRegex = Regex("""[?&](?:url|d)=([^&"'<>\s]+)""")
        val mediaRegex = Regex("""https?://[^\s"'<>\\]+(?:r2\.cloudflarestorage\.com|merceriadajoanasd21\.online|mywallpaper-4k-image\.net|[^\s"'<>\\]+\.(?:mp4|m3u8))[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

        val candidateSources = buildList {
            add(html)
            document.select("iframe[src], script[src]").forEach { el ->
                val src = fixUrl(el.attr("src").trim())
                if (src.isNotBlank()) {
                    queryUrlRegex.findAll(src).forEach { match ->
                        val decoded = decodeParamUrl(match.groupValues[1])
                        if (decoded.startsWith("http")) add(decoded)
                    }
                    if (src.contains("gashita", ignoreCase = true) || src.contains("anitube", ignoreCase = true) || src.contains("anivideo", ignoreCase = true)) {
                        try {
                            add(app.get(src, headers = headersFor(fixedData)).text)
                        } catch (_: Exception) {
                        }
                    } else if (el.tagName() == "iframe") {
                        try {
                            if (loadExtractor(src, fixedData, subtitleCallback, callback)) {
                                found = true
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        candidateSources.forEachIndexed { idx, sourceText ->
            queryUrlRegex.findAll(sourceText).forEach { match ->
                val decoded = decodeParamUrl(match.groupValues[1])
                if (decoded.contains("http") && emitStreamUrl(decoded, fixedData, "$name Fonte ${idx + 1}", emittedUrls, callback)) {
                    found = true
                }
            }
            mediaRegex.findAll(sourceText).forEach { match ->
                if (emitStreamUrl(match.value, fixedData, "$name Stream ${idx + 1}", emittedUrls, callback)) {
                    found = true
                }
            }
        }

        return found
    }
}
