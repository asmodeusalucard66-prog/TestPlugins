package com.example

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import org.jsoup.nodes.Element

class TokyvideoProvider : MainAPI() {
    override var mainUrl = "https://animesorion.cc"
    override var name = "Animes Orion"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val playerflixBaseUrl = "https://playerflix.ink"
    private val mobileUserAgent =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to mobileUserAgent,
        "Referer" to "$mainUrl/"
    )

    private val extractor = Extractor(
        defaultBaseUrl = mainUrl,
        defaultSourceName = name
    )

    private val blockedHosts = listOf(
        "iframeonline.com",
        "mypopads.com",
        "developersone.com.br",
        "21wiz.com",
        "ads-us.",
        "1winsa.com",
        "cat-bolt.com",
        "adstag",
        "adokutrtb.com",
        "agenteimmobiliare.info",
        "ufouxbwn.com",
        "adseedtech.com",
        "bidster.net",
        "tynt.com",
        "dtscout.com",
        "dtscdn.com",
        "whos.amung.us",
        "waust.at",
        "onaudience.com",
        "mrktmtrs.net",
        "crwdcntrl.net",
        "googlesyndication.com",
        "doubleclick.net",
        "chatbro.com",
        "cloudflareinsights.com"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/tag/animes-dublado/page/" to "Animes Dublados",
        "$mainUrl/tag/animes-legendado/page/" to "Animes Legendados",
        "$mainUrl/tag/filmes-dublado/page/" to "Filmes Dublados",
        "$mainUrl/tag/filmes-legendado/page/" to "Filmes Legendados"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val document = app.get(url, headers = defaultHeaders).document
        val home = document.select("article.item, div.items article, div.result-item article").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("div.data h3 a, div.title a, a[href*=/animes/], a[href*=/filmes/], a") ?: return null
        val href = fixUrl(link.attr("href"))
        if (!href.contains("/animes/") && !href.contains("/filmes/") && !href.contains("/episodios/")) return null

        val title = link.text().ifBlank { this.selectFirst("img")?.attr("alt") ?: "" }.trim()
        if (title.isBlank()) return null

        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = query.trim().replace(" ", "+")
        val document = app.get("$mainUrl/?s=$encoded", headers = defaultHeaders).document
        return document.select("div.result-item article, article.item, div.search-page article").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var targetUrl = url
        var document = app.get(targetUrl, headers = defaultHeaders).document

        if (targetUrl.contains("/episodios/")) {
            val seriesHref = document.selectFirst("div.pag_episodes a[href*=/animes/]")?.attr("href")
            if (!seriesHref.isNullOrBlank()) {
                targetUrl = fixUrl(seriesHref)
                document = app.get(targetUrl, headers = defaultHeaders).document
            }
        }

        val title = document.selectFirst("div.sheader div.data h1, h1")?.text()?.trim() ?: "Anime"
        val poster = fixUrlNull(
            document.selectFirst("div.sheader div.poster img")?.attr("src")
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot = document.selectFirst("#info div.wp-content p")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val episodes = mutableListOf<Episode>()
        document.select("#seasons div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li").forEach { li ->
                val a = li.selectFirst("div.episodiotitle a") ?: return@forEach
                val epUrl = fixUrl(a.attr("href"))
                val epName = a.text().trim()
                val epNumText = li.selectFirst("div.numerando")?.text()?.substringAfter("-")?.trim()?.toIntOrNull()
                val epThumb = fixUrlNull(li.selectFirst("div.imagen img")?.attr("src"))
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epNumText
                        this.posterUrl = epThumb
                    }
                )
            }
        }

        val finalEpisodes = episodes.ifEmpty {
            listOf(newEpisode(url) { this.name = title })
        }

        return newAnimeLoadResponse(title, targetUrl, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Dubbed, finalEpisodes)
        }
    }

    private fun isBlocked(url: String): Boolean =
        blockedHosts.any { host -> url.contains(host, ignoreCase = true) }

    private fun decodeMaybeBase64OrUrl(raw: String): String {
        val urlDecoded = try {
            URLDecoder.decode(raw, "UTF-8").trim()
        } catch (_: Exception) {
            raw.trim()
        }
        if (urlDecoded.startsWith("http")) return urlDecoded

        val cleanedB64 = urlDecoded.replace('-', '+').replace('_', '/')
        val padded = cleanedB64 + "=".repeat((4 - cleanedB64.length % 4) % 4)
        return try {
            val decodedBytes = Base64.decode(padded, Base64.DEFAULT)
            String(decodedBytes, Charsets.UTF_8).trim()
        } catch (_: Exception) {
            urlDecoded
        }
    }

    private suspend fun fetchPlayerflixEmbeds(
        episodeUrl: String,
        htmlText: String,
        discoveredUrls: List<String>
    ): List<String> {
        val embeds = mutableListOf<String>()
        val combinedText = buildString {
            append(episodeUrl)
            append(" ")
            append(htmlText)
            discoveredUrls.forEach { append(" ").append(it) }
        }

        val serieMatch = Regex("""(?:playerflix\.ink|myembed\.biz)/serie/(\d+)/(\d+)/(\d+)""")
            .find(combinedText)

        if (serieMatch != null) {
            val (id, season, episode) = serieMatch.destructured
            val ajaxUrl = "$playerflixBaseUrl/inc/Ajax.php?type=tv&id=$id&season=$season&episode=$episode"
            val referer = "$playerflixBaseUrl/serie/$id/$season/$episode"

            try {
                val resp = app.get(
                    ajaxUrl,
                    headers = mapOf(
                        "User-Agent" to mobileUserAgent,
                        "Referer" to referer,
                        "Origin" to playerflixBaseUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    )
                ).text

                Regex("""https?://[^\s"'<>\\]*blogger\.com/video\.g[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(extractor.cleanEscapedText(resp))
                    .forEach { embeds.add(extractor.cleanEscapedText(it.value)) }
            } catch (_: Exception) {
            }
        }

        return embeds.distinct()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data, headers = defaultHeaders)
        val rawHtml = response.text
        val document = response.document
        val emitted = mutableSetOf<String>()
        val visitedEmbeds = mutableSetOf<String>()
        var found = false

        val candidateEmbeds = mutableListOf<Pair<String, String>>()
        val discoveredUrls = mutableListOf<String>()

        // 1. Iframes e parâmetros decodificados na página do episódio
        document.select("#dooplay_player_content iframe, div.pframe iframe, iframe[src]").forEach { iframe ->
            val src = fixUrlNull(iframe.attr("src")) ?: return@forEach
            discoveredUrls.add(src)
            if (!isBlocked(src)) {
                candidateEmbeds.add(src to data)
            }
            val decodedParam = Regex("""[?&](?:video_url|url|src)=([^&"'<>\s]+)""", RegexOption.IGNORE_CASE)
                .find(src)?.groupValues?.getOrNull(1)
                ?.let { decodeMaybeBase64OrUrl(it) }
                ?.let { fixUrlNull(it) }
            if (!decodedParam.isNullOrBlank()) {
                discoveredUrls.add(decodedParam)
                if (!isBlocked(decodedParam)) {
                    candidateEmbeds.add(decodedParam to src)
                }
            }
        }

        // 2. Fallback via admin-ajax.php caso não haja iframe direto
        if (candidateEmbeds.isEmpty()) {
            val postId = document.selectFirst("#player-option-1")?.attr("data-post")
            val nume = document.selectFirst("#player-option-1")?.attr("data-nume") ?: "1"
            val type = document.selectFirst("#player-option-1")?.attr("data-type") ?: "tv"
            if (!postId.isNullOrBlank()) {
                val ajaxResp = app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    data = mapOf(
                        "action" to "doo_player_ajax",
                        "post" to postId,
                        "nume" to nume,
                        "type" to type
                    ),
                    headers = defaultHeaders + mapOf("Referer" to data)
                ).text
                Regex("""https?://[^"'\s\\]+""").findAll(ajaxResp).forEach { match ->
                    val candidate = extractor.cleanEscapedText(match.value)
                    discoveredUrls.add(candidate)
                    if (!isBlocked(candidate)) candidateEmbeds.add(candidate to data)
                }
            }
        }

        // 3. Embeds vindos do Ajax.php do Playerflix (usando id/season/episode achados na página ou iframe)
        fetchPlayerflixEmbeds(data, rawHtml, discoveredUrls).forEach { bUrl ->
            if (!isBlocked(bUrl)) candidateEmbeds.add(bUrl to "$playerflixBaseUrl/")
        }

        val queue = ArrayDeque(candidateEmbeds.distinctBy { it.first })
        var idx = 0

        while (queue.isNotEmpty()) {
            val (embedUrl, refUrl) = queue.removeFirst()
            val cleanedEmbed = extractor.cleanEscapedText(embedUrl)
            if (!visitedEmbeds.add(cleanedEmbed) || isBlocked(cleanedEmbed)) continue
            idx++
            val label = "$name Player $idx"

            if (cleanedEmbed.contains("blogger.com/video.g", ignoreCase = true)) {
                if (extractor.extractFromBlogger(cleanedEmbed, refUrl, name, label, emitted, callback)) {
                    found = true
                }
                continue
            }

            try {
                val embedResp = app.get(cleanedEmbed, headers = defaultHeaders + mapOf("Referer" to refUrl))
                val embedHtml = embedResp.text

                // Se este embed aponta para /serie/{id}/{season}/{episode}, tenta buscar no Ajax.php também
                fetchPlayerflixEmbeds(cleanedEmbed, embedHtml, discoveredUrls).forEach { bUrl ->
                    if (!isBlocked(bUrl) && visitedEmbeds.add(bUrl)) {
                        if (extractor.extractFromBlogger(bUrl, cleanedEmbed, name, label, emitted, callback)) {
                            found = true
                        }
                    }
                }

                Regex("""https?://[^\s"'<>\\]*blogger\.com/video\.g[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                    .findAll(extractor.cleanEscapedText(embedHtml))
                    .forEach { m ->
                        val bUrl = extractor.cleanEscapedText(m.value)
                        if (extractor.extractFromBlogger(bUrl, cleanedEmbed, name, label, emitted, callback)) {
                            found = true
                        }
                    }

                extractor.extractVideoPlaybackUrls(embedHtml).forEach { streamUrl ->
                    if (emitted.add(streamUrl)) {
                        val linkType = if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        }
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = label,
                                url = streamUrl,
                                type = linkType
                            ) {
                                this.referer = cleanedEmbed
                                this.headers = defaultHeaders + mapOf("Referer" to cleanedEmbed)
                            }
                        )
                        found = true
                    }
                }

                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(embedHtml)
                    .mapNotNull { fixUrlNull(it.groupValues[1]) }
                    .filterNot { isBlocked(it) }
                    .forEach { nestedUrl ->
                        queue.addLast(nestedUrl to cleanedEmbed)
                    }

                try {
                    if (loadExtractor(cleanedEmbed, refUrl, subtitleCallback, callback)) {
                        found = true
                    }
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }

        return found
    }
}
