package com.Gashita

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import kotlin.random.Random
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

class GashitaProvider : MainAPI() {
    override var mainUrl = "https://www.gashita.info"
    override var name = "Gashita"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to userAgent,
        "Referer" to "$mainUrl/"
    )

    private val spoofedReferrers = listOf(
        "https://www.facebook.com/",
        "https://google.com.br/",
        "https://google.com/",
        "https://youtube.com/",
        "https://bing.com/",
        "https://br.pinterest.com/",
        "https://br.search.yahoo.com/",
        "https://t.co/"
    )

    private fun pickSpoofedReferer(): String =
        spoofedReferrers[Random.nextInt(spoofedReferrers.size)]

    private fun fixMojibake(input: String): String {
        if (!input.contains("Ã")) return input
        return runCatching {
            val bytes = input.toByteArray(Charsets.ISO_8859_1)
            val decoded = String(bytes, Charsets.UTF_8)
            if (decoded.contains("\uFFFD")) input else decoded
        }.getOrDefault(input)
    }

    private fun extractMetaRefreshUrl(html: String, baseUrl: String): String? {
        val docMatch = Jsoup.parse(html, baseUrl)
            .selectFirst("meta[http-equiv~=(?i)^refresh$][content]")
            ?.attr("content")

        val rawTarget = docMatch?.let { content ->
            Regex("""url\s*=\s*([^;'" >]+)""", RegexOption.IGNORE_CASE)
                .find(content)?.groupValues?.get(1)
        } ?: Regex(
            """<meta[^>]+http-equiv=["']?refresh["']?[^>]+content=["'][^"']*url\s*=\s*([^"'>\s;]+)""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)

        val cleaned = rawTarget?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")
            ?.replace("&amp;", "&")
            ?.takeIf { it.isNotBlank() } ?: return null

        return fixUrlNull(cleaned) ?: if (cleaned.startsWith("http")) cleaned else null
    }

    private fun appendQuerySuffix(baseUrl: String, suffix: String): String {
        val cleanSuffix = suffix.trim()
        if (cleanSuffix.isBlank()) return baseUrl
        return if (baseUrl.contains("?")) {
            if (cleanSuffix.startsWith("?")) baseUrl + "&" + cleanSuffix.drop(1)
            else if (cleanSuffix.startsWith("&")) baseUrl + cleanSuffix
            else "$baseUrl&$cleanSuffix"
        } else {
            if (cleanSuffix.startsWith("?")) baseUrl + cleanSuffix
            else "$baseUrl?$cleanSuffix"
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/anime" to "Animes",
        "$mainUrl/animes-dublado" to "Dublados",
        "$mainUrl/donghua" to "Donghua"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) "${request.data}/page/$page" else request.data
        val doc = app.get(url, headers = defaultHeaders).document

        val cardItems: List<SearchResponse> = doc.select(".ani_loop_item")
            .mapNotNull { it.toCardSearchResult() }
            .distinctBy { it.url }

        val items: List<SearchResponse> = if (cardItems.isNotEmpty()) {
            cardItems
        } else {
            doc.select("a[href*='/anime/'], a[href*='/animes-dublado/'], a[href*='/donghua/']")
                .filterNot { it.attr("href").contains("/letra/") }
                .distinctBy { it.attr("abs:href") }
                .mapNotNull { it.toAnimeSearchResult() }
        }

        return newHomePageResponse(request.name, items)
    }

    private fun Element.toCardSearchResult(): SearchResponse? {
        val linkEl = this.selectFirst(".ani_loop_item_infos_nome[href], .ani_loop_item_img a[href], a[href]")
            ?: return null
        val href: String = fixUrlNull(linkEl.attr("href")) ?: return null

        val imgEl = this.selectFirst("img")
        val rawTitle: String? = this.selectFirst(".ani_loop_item_infos_nome")?.text()
            ?: imgEl?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: imgEl?.attr("title")?.takeIf { it.isNotBlank() }
            ?: linkEl.text()
        val title: String = rawTitle?.let(::fixMojibake)?.trim()?.takeIf { it.isNotBlank() } ?: return null

        val posterUrl: String? = fixUrlNull(
            imgEl?.let { img ->
                val dataSrc: String = img.attr("data-src")
                dataSrc.ifBlank { img.attr("src") }
            }
        )

        val isDub: Boolean = title.endsWith("- Dublado", ignoreCase = true) ||
            title.contains("dublado", ignoreCase = true) ||
            href.contains("/animes-dublado/", ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(isDub, !isDub)
        }
    }

    private fun Element.toAnimeSearchResult(): SearchResponse? {
        val href: String = fixUrlNull(this.attr("href")) ?: return null
        val rawTitle: String? = this.attr("title").ifBlank {
            this.selectFirst("h2, h3, .title, .animeTitle, span")?.text()
        }
        val title: String = rawTitle?.let(::fixMojibake)?.trim()?.takeIf { it.isNotBlank() } ?: return null

        val posterUrl: String? = fixUrlNull(
            this.selectFirst("img")?.let { img ->
                val dataSrc: String = img.attr("data-src")
                dataSrc.ifBlank { img.attr("src") }
            }
        )

        val isDub: Boolean = title.contains("dublado", ignoreCase = true) ||
            href.contains("/animes-dublado/", ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(isDub, !isDub)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get(
            url = "$mainUrl/busca",
            params = mapOf(
                "s" to query,
                "submit" to "Buscar"
            ),
            headers = defaultHeaders
        ).document

        val searchItems: List<SearchResponse> = doc.select(".lista_de_animes .ani_loop_item, .ani_loop_item")
            .mapNotNull { it.toCardSearchResult() }
            .distinctBy { it.url }

        if (searchItems.isNotEmpty()) return searchItems

        val legacyItems: List<SearchResponse> = doc.select(".epi_loop_item").mapNotNull { card ->
            val linkEl: Element = card.selectFirst("a[href]") ?: return@mapNotNull null
            val href: String = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            val epSub: String = card.selectFirst(".epi_loop_nome_sub")?.text()?.let(::fixMojibake)?.trim().orEmpty()
            val rawBaseTitle: String? = card.selectFirst(".epi_loop_nome")?.text()?.trim()
                ?.ifBlank { linkEl.attr("title") }
            val baseTitle: String = rawBaseTitle?.let(::fixMojibake)?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null

            val fullTitle: String = if (epSub.isNotBlank() && !baseTitle.contains(epSub, ignoreCase = true)) {
                "$baseTitle - $epSub"
            } else {
                baseTitle
            }

            val posterUrl: String? = fixUrlNull(
                card.selectFirst("img")?.let { img ->
                    val dataSrc: String = img.attr("data-src")
                    dataSrc.ifBlank { img.attr("src") }
                }
            )

            val isDub: Boolean = fullTitle.contains("dublado", ignoreCase = true)
            newAnimeSearchResponse(fullTitle, href, TvType.Anime) {
                this.posterUrl = posterUrl
                addDubStatus(isDub, !isDub)
            }
        }

        if (legacyItems.isNotEmpty()) return legacyItems

        return doc.select("a[href*='/anime/'], a[href*='/animes-dublado/'], a[href*='/donghua/']")
            .filterNot { it.attr("href").contains("/letra/") }
            .distinctBy { it.attr("abs:href") }
            .mapNotNull { it.toAnimeSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val startUrl: String = fixUrl(url)
        val firstDoc = app.get(startUrl, headers = defaultHeaders).document

        if (startUrl.contains("/video/")) {
            val rawEpTitle: String? = firstDoc.selectFirst("h1, meta[property=og:title]")
                ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            val epTitle: String = rawEpTitle
                ?.let(::fixMojibake)
                ?.removeSuffix(" - Gashita")
                ?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Episódio"

            val poster: String? = fixUrlNull(firstDoc.selectFirst("meta[property=og:image]")?.attr("content"))
            val ep = newEpisode(startUrl) {
                this.name = epTitle
                this.episode = Regex("""(\d+)""").find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            }

            return newAnimeLoadResponse(epTitle, startUrl, TvType.Anime) {
                this.posterUrl = poster
                addEpisodes(DubStatus.Subbed, listOf(ep))
            }
        }

        val rawTitle: String = (
            firstDoc.selectFirst(".anime_container_titulo")?.text()?.trim()
                ?: firstDoc.selectFirst("h1")?.text()?.trim()
                ?: firstDoc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.removeSuffix(" - Gashita")?.trim()
            )?.let(::fixMojibake) ?: return null

        val isDubbed: Boolean = rawTitle.contains("dublado", ignoreCase = true) ||
            startUrl.contains("/animes-dublado/", ignoreCase = true)

        val cleanTitle: String = rawTitle
            .replace(Regex("""\s*-\s*Dublado\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { rawTitle }

        val poster: String? = fixUrlNull(
            firstDoc.selectFirst(".anime_img img")?.attr("src")
                ?: firstDoc.selectFirst("meta[property=og:image]")?.attr("content")
        )

        val rawSynopsisHtml: String? = firstDoc.selectFirst(".sinopse_container_content")?.html()
            ?: firstDoc.selectFirst("meta[property=og:description]")?.attr("content")
        val description: String? = rawSynopsisHtml
            ?.let { Jsoup.parse(it).text().let(::fixMojibake).trim() }
            ?.takeIf { it.isNotBlank() }

        val infoBlocks = firstDoc.select(".anime_infos .anime_info")
        val genres: List<String> = firstDoc.select(".anime_infos .anime_info a[href*='/genero/']")
            .mapNotNull { it.text().let(::fixMojibake).trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val seasonText: String? = firstDoc.selectFirst(".anime_infos .anime_info a[href*='/temporada/']")
            ?.text()?.let(::fixMojibake)?.trim()?.takeIf { it.isNotBlank() }

        val statusText: String = infoBlocks
            .firstOrNull { it.text().contains("Status:", ignoreCase = true) }
            ?.text()?.substringAfter(":")?.let(::fixMojibake)?.trim().orEmpty()

        val showStatus: ShowStatus? = when {
            statusText.contains("Completo", ignoreCase = true) -> ShowStatus.Completed
            statusText.contains("Andamento", ignoreCase = true) ||
                statusText.contains("Lançando", ignoreCase = true) -> ShowStatus.Ongoing
            else -> null
        }

        val pageDocs = mutableListOf(firstDoc)
        val extraPageUrls: List<String> = firstDoc.select(".mContainer_pagination .pagination a[href*='/page/']")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filterNot { it == startUrl }
            .distinct()

        for (pageUrl in extraPageUrls) {
            runCatching {
                app.get(pageUrl, headers = defaultHeaders).document
            }.getOrNull()?.let { pageDocs.add(it) }
        }

        val episodeCards = pageDocs
            .flatMap { doc -> doc.select(".animepag_episodios_container .animepag_episodios_item") }
            .distinctBy { card ->
                val href = card.selectFirst("a[href*='/video/']")?.attr("href").orEmpty()
                fixUrlNull(href) ?: href
            }

        val episodes: List<Episode> = if (episodeCards.isNotEmpty()) {
            episodeCards.mapIndexedNotNull { index, card ->
                val linkEl = card.selectFirst("a[href*='/video/']") ?: return@mapIndexedNotNull null
                val epUrl: String = fixUrlNull(linkEl.attr("href")) ?: return@mapIndexedNotNull null

                val epCode: String? = card.selectFirst(".animepag_episodios_item_views")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                val epNameRaw: String = (
                    card.selectFirst(".animepag_episodios_item_nome")?.text()?.trim()
                        ?.ifBlank { linkEl.attr("title") }
                        ?.ifBlank { linkEl.text() }
                        ?.trim()
                        .orEmpty()
                    ).let(::fixMojibake)

                val epNum: Int = Regex("""\d+""").find(epCode ?: "")?.value?.toIntOrNull()
                    ?: Regex("""(?:ep(?:is[oó]dio)?\s*)?(\d+)""", RegexOption.IGNORE_CASE)
                        .find(epNameRaw)?.groupValues?.get(1)?.toIntOrNull()
                    ?: (index + 1)

                val epName: String = epCode ?: epNameRaw.ifBlank { "Episódio $epNum" }
                val epPoster: String? = fixUrlNull(
                    card.selectFirst(".animepag_episodios_item_img img")?.attr("src")
                )

                newEpisode(epUrl) {
                    this.name = epName
                    this.episode = epNum
                    this.posterUrl = epPoster
                }
            }.sortedBy { it.episode }
        } else {
            firstDoc.select("a[href*='/video/']")
                .distinctBy { it.attr("abs:href") }
                .mapIndexedNotNull { index, el ->
                    val epUrl: String = fixUrlNull(el.attr("href")) ?: return@mapIndexedNotNull null
                    val rawText: String = el.attr("title").ifBlank { el.text() }.let(::fixMojibake).trim()
                    val epNum: Int = Regex("""(?:ep(?:is[oó]dio)?\s*)?(\d+)""", RegexOption.IGNORE_CASE)
                        .find(rawText)?.groupValues?.get(1)?.toIntOrNull()
                        ?: (index + 1)
                    val epName: String = rawText.ifBlank { "Episódio $epNum" }

                    newEpisode(epUrl) {
                        this.name = epName
                        this.episode = epNum
                    }
                }.sortedBy { it.episode }
        }

        val combinedTags: List<String> = buildList {
            if (!seasonText.isNullOrBlank()) add(seasonText)
            addAll(genres)
        }.distinct()

        return newAnimeLoadResponse(cleanTitle, startUrl, TvType.Anime) {
            this.posterUrl = poster
            this.plot = description
            if (combinedTags.isNotEmpty()) {
                this.tags = combinedTags
            }
            if (showStatus != null) {
                this.showStatus = showStatus
            }
            addEpisodes(
                if (isDubbed) DubStatus.Dubbed else DubStatus.Subbed,
                episodes
            )
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epHtml = app.get(data, headers = defaultHeaders).text
        var foundAny = false

        val epDoc = Jsoup.parse(epHtml, data)
        val tabLabels = buildMap<String, String> {
            epDoc.select("[aba-tg]").forEach { el ->
                val key = el.attr("aba-tg").trim()
                val label = el.text().trim()
                if (key.isNotBlank() && label.isNotBlank()) put(key, label)
            }
            Regex("""aba-tg=["']([^"']+)["'][^>]*>([^<]+)<""").findAll(epHtml).forEach { m ->
                val key = m.groupValues[1].trim()
                val label = m.groupValues[2].trim()
                if (key.isNotBlank() && label.isNotBlank() && !containsKey(key)) put(key, label)
            }
        }

        val filez4Links = Regex("""https?://[^"' <>&\\]*fatshark[^"' <>&\\]*/filez4\.php\?t=[^"' <>&\\]+""")
            .findAll(epHtml)
            .map { it.value.replace("&amp;", "&") }
            .distinct()
            .toList()

        val tfaJs = runCatching {
            app.get(
                url = "https://cdn.taboola.com/libtrc/unpkg/tfa.js",
                headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
            ).text
        }.getOrDefault("")

        filez4Links.forEachIndexed { idx, fzUrl ->
            try {
                val refFromEp = pickSpoofedReferer()
                val fzHtml = app.get(
                    fzUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to data)
                ).text
                val d15Url = extractMetaRefreshUrl(fzHtml, fzUrl)
                    ?: Regex("""https?://[^"' <>&\\]+/data15\.php\?[^"' <>&\\]+""")
                        .find(fzHtml)?.value?.replace("&amp;", "&")
                    ?: return@forEachIndexed

                val d15Html = app.get(
                    d15Url,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to refFromEp)
                ).text
                val coempUrl = extractMetaRefreshUrl(d15Html, d15Url)
                    ?: Regex("""https?://[^"' <>&\\]*coempregos[^"' <>&\\]*""")
                        .find(d15Html)?.value?.replace("&amp;", "&")
                    ?: return@forEachIndexed

                val refToCoemp = pickSpoofedReferer()
                val coempHtml = app.get(
                    coempUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to refToCoemp)
                ).text
                val playerUrl = Regex("""https?://[^"' <>&\\]+/playerricas\.php\?[^"' <>&\\]+""")
                    .find(coempHtml.replace("\n", " "))?.value?.replace("&amp;", "&")
                    ?: return@forEachIndexed

                val playerHtml = app.get(
                    playerUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to coempUrl)
                ).text

                val queryUrl = Regex("""[?&]url=([^&"'\s<>]+)""")
                    .find(playerUrl)?.groupValues?.get(1)
                    ?.let { URLDecoder.decode(it, "UTF-8") }

                val jsVid = Regex("""var\s+vid\s*=\s*["']([^"']+)["']""")
                    .find(playerHtml)?.groupValues?.get(1)
                    ?.takeIf { it.isNotBlank() }

                val vidUrl = jsVid ?: queryUrl ?: return@forEachIndexed
                if (vidUrl.contains("pixverse_mp4_media", ignoreCase = true)) return@forEachIndexed

                val isR2Url = vidUrl.contains(".r2.cloudflarestorage.com", ignoreCase = true)

                val finalStreamUrl: String? = if (tfaJs.isNotBlank() && !vidUrl.contains(".m3u8", ignoreCase = true)) {
                    val step1Text = runCatching {
                        app.post(
                            url = "https://ads.animeyabu.net/adblock2.php",
                            headers = mapOf(
                                "User-Agent" to userAgent,
                                "Origin" to "https://www.gashita.info",
                                "Referer" to playerUrl
                            ),
                            data = mapOf(
                                "category" to "client",
                                "type" to "premium",
                                "ad" to tfaJs,
                                "url" to vidUrl
                            )
                        ).text
                    }.getOrDefault("")

                    val token1 = Regex(""""publicidade"\s*:\s*"([^"]+)"""")
                        .find(step1Text)?.groupValues?.get(1)

                    if (!token1.isNullOrBlank()) {
                        val step2Text = runCatching {
                            app.get(
                                url = "https://ads.animeyabu.net/adblock2.php",
                                params = mapOf(
                                    "token" to token1,
                                    "url" to vidUrl
                                ),
                                headers = mapOf(
                                    "User-Agent" to userAgent,
                                    "Origin" to "https://www.gashita.info",
                                    "Referer" to playerUrl
                                )
                            ).text
                        }.getOrDefault("")

                        val sigSuffix = Regex(""""publicidade"\s*:\s*"([^"]+)"""")
                            .find(step2Text)?.groupValues?.get(1).orEmpty()

                        val hasValidSig = sigSuffix.isNotBlank() &&
                            !sigSuffix.equals("undefined", ignoreCase = true) &&
                            sigSuffix.contains("X-Amz-Signature", ignoreCase = true)

                        when {
                            hasValidSig -> appendQuerySuffix(vidUrl, sigSuffix)
                            isR2Url -> null
                            else -> vidUrl
                        }
                    } else {
                        if (isR2Url) null else vidUrl
                    }
                } else {
                    if (isR2Url) null else vidUrl
                }

                val playableUrl = finalStreamUrl ?: return@forEachIndexed
                val tabKey = "p${idx + 1}"
                val tabLabel = tabLabels[tabKey]

                val (defaultLabel, quality) = when {
                    vidUrl.contains("/zful/", ignoreCase = true) || vidUrl.contains("1080") ->
                        "FullHD" to Qualities.P1080.value
                    vidUrl.contains("/z333/", ignoreCase = true) || vidUrl.contains("720") ->
                        "HD" to Qualities.P720.value
                    vidUrl.contains("/ziphonec/", ignoreCase = true) || vidUrl.contains("480") || vidUrl.contains("sd", ignoreCase = true) ->
                        "SD" to Qualities.P480.value
                    else -> "Player ${idx + 1}" to Qualities.Unknown.value
                }

                val label = tabLabel?.takeIf { it.isNotBlank() } ?: defaultLabel

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name ($label)",
                        url = playableUrl,
                        type = if (playableUrl.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = playerUrl
                        this.headers = mapOf(
                            "User-Agent" to userAgent,
                            "Referer" to playerUrl
                        )
                        this.quality = quality
                    }
                )
                foundAny = true
            } catch (_: Exception) {
            }
        }

        if (!foundAny) {
            val fallbackUrls = buildList {
                epDoc.select("video source[src], video[src]").forEach { el ->
                    fixUrlNull(el.attr("src").trim())?.let { add(it) }
                }
                epDoc.select("meta[itemprop='contentURL'][content]").forEach { el ->
                    fixUrlNull(el.attr("content").trim())?.let { add(it) }
                }
            }.filterNot { it.contains("pixverse_mp4_media", ignoreCase = true) }
                .distinct()

            fallbackUrls.forEachIndexed { idx, videoUrl ->
                val quality = when {
                    videoUrl.contains("1080") || videoUrl.contains("fullhd", ignoreCase = true) || videoUrl.contains("/zful/") -> Qualities.P1080.value
                    videoUrl.contains("720") || videoUrl.contains("hd", ignoreCase = true) || videoUrl.contains("/z333/") -> Qualities.P720.value
                    videoUrl.contains("sd", ignoreCase = true) || videoUrl.contains("iphonec", ignoreCase = true) || videoUrl.contains("/ziphonec/") -> Qualities.P480.value
                    else -> Qualities.Unknown.value
                }
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name (Direto ${idx + 1})",
                        url = videoUrl,
                        type = if (videoUrl.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = data
                        this.headers = mapOf("User-Agent" to userAgent, "Referer" to data)
                        this.quality = quality
                    }
                )
                foundAny = true
            }

            epDoc.select("iframe[src]")
                .mapNotNull { fixUrlNull(it.attr("src").trim()) }
                .filterNot { it.contains("ads", ignoreCase = true) || it.contains("waust", ignoreCase = true) }
                .distinct()
                .forEach { iframeUrl ->
                    if (loadExtractor(iframeUrl, data, subtitleCallback, callback)) {
                        foundAny = true
                    }
                }
        }

        return foundAny
    }
}
