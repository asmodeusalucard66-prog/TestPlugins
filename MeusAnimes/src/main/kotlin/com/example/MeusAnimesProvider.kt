package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

class MeusAnimesProvider : MainAPI() {
    override var mainUrl = "https://meusanimes.blog"
    override var name = "MeusAnimes"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept" to "application/json, text/plain, */*;q=0.8",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/g/dublado/page/" to "Animes Dublados",
        "$mainUrl/g/legendado/page/" to "Animes Legendados",
        "$mainUrl/a/page/" to "Todos os Animes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val document = app.get(url).document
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
        val url = "$mainUrl/?s=${query.replace(" ", "+")}"
        val document = app.get(url).document
        return document.select("div.result-item article, div.items article.item").mapNotNull {
            val link = it.selectFirst("div.details div.title a, div.data h3 a, h3 a") ?: return@mapNotNull null
            val title = link.text().trim()
            val href = fixUrl(link.attr("href"))
            val posterUrl = fixUrlNull(it.selectFirst("img")?.attr("src"))
            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = posterUrl
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url).document
        val title = document.selectFirst("div.sheader div.data h1")?.text()
            ?.replace("Online", "", ignoreCase = true)
            ?.trim() ?: "Anime"

        val ogImg = document.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        val posterImg = document.selectFirst("div.sheader div.poster img")?.attr("src") ?: ""
        val poster = fixUrlNull(ogImg.ifBlank { posterImg })

        val plot = document.selectFirst("div.single_tabs div.wp-content p, div.resumotemp div.wp-content p")?.text()?.trim()

        val episodes = mutableListOf<Episode>()
        document.select("div#seasons div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li").forEach { epItem ->
                val link = epItem.selectFirst("div.episodiotitle a") ?: return@forEach
                val epUrl = fixUrl(link.attr("href"))
                val epName = link.text().trim()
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
            addEpisodes(dubStatus, episodes)
        }
    }

    private fun normalizeUrl(raw: String): String =
        raw.replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim()

    private fun resolveRelativeUrl(raw: String?, baseUrl: String): String? {
        val clean = normalizeUrl(raw.orEmpty())
        if (clean.isBlank()) return null
        return when {
            clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true) -> clean
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("/") -> "${baseUrl.trimEnd('/')}$clean"
            else -> fixUrl(clean)
        }
    }

    private fun decodeBase64ParamIfPresent(url: String): String? {
        val encodedParam = Regex("""[?&](?:url|token|link|src)=([^&]+)""", RegexOption.IGNORE_CASE)
            .find(url)
            ?.groupValues
            ?.get(1)
            ?: if ("url=" in url) url.substringAfter("url=").substringBefore("&") else null

        if (encodedParam.isNullOrBlank()) return null

        return runCatching {
            val decoded = normalizeUrl(base64Decode(encodedParam))
            if (decoded.startsWith("http://", ignoreCase = true) ||
                decoded.startsWith("https://", ignoreCase = true)
            ) {
                decoded
            } else {
                null
            }
        }.getOrNull()
    }

    private fun extractNextHopFromHtml(html: String, baseUrl: String): String? {
        val metaUrl = Regex("""url=(https?://[^"'\s>]+)""", RegexOption.IGNORE_CASE)
            .find(html)
            ?.groupValues
            ?.get(1)

        val jsUrl = Regex("""window\.location(?:\.href)?\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)
            ?.groupValues
            ?.get(1)

        val iframeUrl = runCatching {
            Jsoup.parse(html, baseUrl).selectFirst("iframe[src]")?.attr("src")
        }.getOrNull()

        return resolveRelativeUrl(metaUrl ?: jsUrl ?: iframeUrl, baseUrl)
    }

    private fun inferQuality(url: String): Int = when {
        url.contains("1080p", ignoreCase = true) -> Qualities.P1080.value
        url.contains("720p", ignoreCase = true) -> Qualities.P720.value
        url.contains("480p", ignoreCase = true) -> Qualities.P480.value
        url.contains("360p", ignoreCase = true) -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, headers = defaultHeaders).document
        var found = false

        // 1. Pega as opções de player do tema DooPlay
        val playerOptions = document.select("ul#playeroptionsul li.dooplay_player_option")

        for (option in playerOptions) {
            val post = option.attr("data-post")
            val nume = option.attr("data-nume")
            val type = option.attr("data-type")
            if (post.isBlank() || nume == "trailer") continue

            // 2. Faz o POST no admin-ajax.php para pegar o embed real
            val ajaxResponse = app.post(
                url = "$mainUrl/wp-admin/admin-ajax.php",
                data = mapOf(
                    "action" to "doo_player_ajax",
                    "post" to post,
                    "nume" to nume,
                    "type" to type
                ),
                headers = defaultHeaders + mapOf("Referer" to data)
            ).text

            // Extrai a URL do JSON retornado (ex: {"embed_url":"https:\/\/...","type":"iframe"})
            val rawEmbedUrl = Regex(""""embed_url"\s*:\s*"([^"]+)"""")
                .find(ajaxResponse)
                ?.groupValues
                ?.get(1)
                ?.let { normalizeUrl(it) }
                ?: continue

            val embedUrl = resolveRelativeUrl(rawEmbedUrl, mainUrl) ?: continue

            // 3. Resolve redirecionamentos ou parâmetros Base64 até chegar no Blogger / Player final
            val resolvedUrl = resolveRedirectChain(embedUrl, data)

            // 4. Se for Blogger, extrai o VIDEO_CONFIG -> googlevideo.com
            if (resolvedUrl.contains("https://blogger.com", ignoreCase = true)) {
                if (extractFromBlogger(resolvedUrl, data, callback)) {
                    found = true
                }
            } else {
                // Caso seja outro player (Streamwish, Filemoon, etc.), o CloudStream resolve nativamente
                if (loadExtractor(resolvedUrl, data, subtitleCallback, callback)) {
                    found = true
                }
            }
        }

        return found
    }

    private suspend fun resolveRedirectChain(startUrl: String, referer: String): String {
        var currentUrl = decodeBase64ParamIfPresent(startUrl) ?: startUrl
        var currentReferer = referer

        // Segue até 4 saltos (301/302, meta-refresh, window.location ou iframe)
        repeat(4) {
            if (currentUrl.contains("https://blogger.com", ignoreCase = true)) return currentUrl

            val response = app.get(
                url = currentUrl,
                referer = currentReferer,
                headers = defaultHeaders,
                allowRedirects = true
            )

            // Se houve redirecionamento HTTP 301/302
            if (response.url != currentUrl) {
                currentReferer = currentUrl
                currentUrl = decodeBase64ParamIfPresent(response.url) ?: response.url
                return@repeat
            }

            // Verifica se o HTML tem iframe, meta refresh ou window.location para o Blogger
            val bloggerMatch = Regex("""https?://[^\s"'<>\\]*blogger\.com/video\.g\?[^\s"'<>\\]*""")
                .find(response.text)
                ?.value
                ?.let { normalizeUrl(it) }

            if (bloggerMatch != null) return bloggerMatch

            val nextHop = extractNextHopFromHtml(response.text, currentUrl)
            if (nextHop != null && nextHop != currentUrl) {
                currentReferer = currentUrl
                currentUrl = decodeBase64ParamIfPresent(nextHop) ?: nextHop
            } else {
                return currentUrl
            }
        }
        return currentUrl
    }

    private suspend fun extractFromBlogger(
        bloggerUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(
            url = bloggerUrl,
            referer = referer,
            headers = defaultHeaders
        ).text

        // O Blogger guarda os streams dentro de var VIDEO_CONFIG = {"streams":[...]}
        val streamRegex = Regex(""""play_url"\s*:\s*"([^"]+)"[^}]*"format_id"\s*:\s*(\d+)""")
        val matches = streamRegex.findAll(html).toList()

        if (matches.isEmpty()) {
            // Fallback para qualquer https://googlevideo.com no HTML
            val fallbackRegex = Regex("""https?://[^\s"'<>\\]+googlevideo\.com/videoplayback[^\s"'<>\\]*""")
            val fallbackUrl = fallbackRegex.find(html)?.value?.let { normalizeUrl(it) } ?: return false

            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} - Blogger",
                    url = fallbackUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://blogger.com"
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }

        matches.forEach { match ->
            val videoUrl = normalizeUrl(match.groupValues[1])
            val formatId = match.groupValues[2].toIntOrNull()
            // format_id 18 = 360p, 22 = 720p, 37 = 1080p no Blogger/GoogleVideo
            val quality = when (formatId) {
                37 -> Qualities.P1080.value
                22 -> Qualities.P720.value
                18 -> Qualities.P360.value
                else -> inferQuality(videoUrl)
            }

            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} - Blogger",
                    url = videoUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://blogger.com"
                    this.quality = quality
                }
            )
        }
        return true
    }
}
