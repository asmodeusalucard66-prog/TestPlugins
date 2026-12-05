package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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

    private fun inferQuality(url: String): Int = when {
        url.contains("1080p", ignoreCase = true) -> Qualities.P1080.value
        url.contains("720p", ignoreCase = true) -> Qualities.P720.value
        url.contains("480p", ignoreCase = true) -> Qualities.P480.value
        url.contains("360p", ignoreCase = true) -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private suspend fun emitStreamsFromPayload(
        payload: String,
        playerOriginReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emitted = false
        val videoplaybackRegex = Regex("""https?://[^\s"'<>\\]+googlevideo\.com/videoplayback[^\s"'<>\\]*""")
        val bloggerRegex = Regex("""https?://[^\s"'<>\\]*blogger\.com/video\.g\?[^\s"'<>\\]*""")
        val remoteControlRegex = Regex("""https?://[^\s"'<>\\]+/remote_control\.php[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
        val mediaRegex = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

        val directVideos = videoplaybackRegex.findAll(payload)
            .map { normalizeUrl(it.value) }
            .distinct()
            .toList()

        directVideos.forEachIndexed { idx, streamUrl ->
            val label = if (directVideos.size > 1) "$name - Blogger #${idx + 1}" else "$name - Blogger"
            callback.invoke(
                newExtractorLink(
                    source = this.name,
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
            emitted = true
        }

        if (emitted) return true

        val bloggerUrls = bloggerRegex.findAll(payload)
            .map { normalizeUrl(it.value) }
            .distinct()
            .toList()

        for (bloggerUrl in bloggerUrls) {
            try {
                val bloggerBody = app.get(
                    bloggerUrl,
                    headers = defaultHeaders + mapOf("Referer" to playerOriginReferer)
                ).text
                val resolvedVideos = videoplaybackRegex.findAll(bloggerBody)
                    .map { normalizeUrl(it.value) }
                    .distinct()
                    .toList()

                resolvedVideos.forEachIndexed { idx, streamUrl ->
                    val label = if (resolvedVideos.size > 1) "$name - Blogger #${idx + 1}" else "$name - Blogger"
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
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
                    emitted = true
                }
            } catch (_: Exception) {
            }
        }

        if (emitted) return true

        val remoteControlUrls = remoteControlRegex.findAll(payload)
            .map { normalizeUrl(it.value) }
            .distinct()
            .toList()

        remoteControlUrls.forEachIndexed { idx, rcUrl ->
            val label = if (remoteControlUrls.size > 1) "$name - FileVideo #${idx + 1}" else "$name - FileVideo"
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = label,
                    url = rcUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = playerOriginReferer
                    this.headers = mapOf(
                        "User-Agent" to defaultHeaders["User-Agent"]!!,
                        "Referer" to playerOriginReferer
                    )
                    this.quality = inferQuality(rcUrl)
                }
            )
            emitted = true
        }

        if (emitted) return true

        val mediaUrls = mediaRegex.findAll(payload)
            .map { normalizeUrl(it.value) }
            .distinct()
            .toList()

        mediaUrls.forEachIndexed { idx, mediaUrl ->
            val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
            val label = if (mediaUrls.size > 1) "$name Player #${idx + 1}" else "$name Player"
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = label,
                    url = mediaUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = playerOriginReferer
                    this.headers = mapOf(
                        "User-Agent" to defaultHeaders["User-Agent"]!!,
                        "Referer" to playerOriginReferer
                    )
                    this.quality = inferQuality(mediaUrl)
                }
            )
            emitted = true
        }

        return emitted
    }

    private suspend fun resolveMeusDoramaPlayer(
        iframeUrl: String,
        pageReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val baseDomain = iframeUrl.substringBefore("/#").substringBefore("/e/").trimEnd('/')
        val hashMatch = Regex("""#/video/([^/]+)/(\d+)/(\d+)""").find(iframeUrl)
        val paramAMatch = Regex("""[?&]a=([^&]+)""").find(iframeUrl)

        val mediaId = hashMatch?.groupValues?.get(1) ?: paramAMatch?.groupValues?.get(1) ?: return false
        val seasonNum = hashMatch?.groupValues?.get(2) ?: "1"
        val episodeNum = hashMatch?.groupValues?.get(3) ?: "1"

        val domainsToTry = buildList {
            if (baseDomain.isNotBlank()) add(baseDomain)
            add("https://serv2.meusdoramas.club")
            add("https://serv01.meusdoramas.club")
        }.distinct()

        val nextUrls = mutableListOf<String>()

        for (domain in domainsToTry) {
            val headers = defaultHeaders + mapOf(
                "Referer" to "$domain/",
                "Origin" to domain,
                "Accept" to "application/json, text/plain, */*"
            )
            val apiUrl = "$domain/posts/get-video.php?episode_number=$episodeNum&season_number=$seasonNum&tmdb=$mediaId"
            val apiBody = runCatching { app.get(apiUrl, headers = headers).text }.getOrNull().orEmpty()

            if (apiBody.isNotBlank() && emitStreamsFromPayload(apiBody, "$domain/", callback)) {
                return true
            }

            Regex(""""(?:videoUrl|url|file|src)"\s*:\s*"([^"]+)"""").findAll(apiBody).forEach { match ->
                val foundUrl = normalizeUrl(match.groupValues[1])
                if (foundUrl.isNotBlank()) nextUrls.add(foundUrl)
            }

            Regex("""https?://video\.meusdoramas\.club/embed/[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
                .findAll(apiBody)
                .forEach { match -> nextUrls.add(normalizeUrl(match.value)) }
        }

        val candidates = buildList {
            addAll(nextUrls)
            for (domain in domainsToTry) {
                add("$domain/e/iframe.php?a=$mediaId/$seasonNum/$episodeNum/")
            }
            add(iframeUrl)
        }.distinct()

        for (target in candidates) {
            val targetOrigin = runCatching {
                val uri = java.net.URI(target)
                "${uri.scheme}://${uri.host}/"
            }.getOrDefault("$baseDomain/")

            val body = runCatching {
                app.get(
                    target,
                    headers = defaultHeaders + mapOf(
                        "Referer" to if (target.contains("video.meusdoramas.club")) "$baseDomain/" else pageReferer,
                        "Origin" to targetOrigin.removeSuffix("/")
                    )
                ).text
            }.getOrNull() ?: continue

            if (emitStreamsFromPayload(body, targetOrigin, callback)) {
                return true
            }
        }
        return false
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data)
        val rawHtml = response.text
        val document = response.document
        var found = false

        if (rawHtml.isNotBlank() && emitStreamsFromPayload(rawHtml, data, callback)) {
            found = true
        }

        document.select("div.playex div.play-box-iframe iframe, div#playex iframe, iframe").forEach { iframe ->
            val rawSrc = iframe.attr("src").trim()
            if (rawSrc.isNotBlank()) {
                val fixedSrc = fixUrl(rawSrc)
                if (loadExtractor(fixedSrc, data, subtitleCallback, callback)) {
                    found = true
                }

                if (fixedSrc.contains("meusdoramas.club", ignoreCase = true)) {
                    if (resolveMeusDoramaPlayer(fixedSrc, data, callback)) {
                        found = true
                    }
                }
            }
        }
        return found
    }
}
