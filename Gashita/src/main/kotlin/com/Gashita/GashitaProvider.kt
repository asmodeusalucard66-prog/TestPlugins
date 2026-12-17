Bom dia


package com.Gashita

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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
        val title: String = rawTitle?.trim()?.takeIf { it.isNotBlank() } ?: return null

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
        val title: String = rawTitle?.trim()?.takeIf { it.isNotBlank() } ?: return null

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
            val epSub: String = card.selectFirst(".epi_loop_nome_sub")?.text()?.trim().orEmpty()
            val rawBaseTitle: String? = card.selectFirst(".epi_loop_nome")?.text()?.trim()
                ?.ifBlank { linkEl.attr("title") }
            val baseTitle: String = rawBaseTitle?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null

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

        // Se a URL já for uma página de episódio (/video/...), resolve direto como item único
        if (startUrl.contains("/video/")) {
            val rawEpTitle: String? = firstDoc.selectFirst("h1, meta[property=og:title]")
                ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            val epTitle: String = rawEpTitle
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

        val rawTitle: String = firstDoc.selectFirst(".anime_container_titulo")?.text()?.trim()
            ?: firstDoc.selectFirst("h1")?.text()?.trim()
            ?: firstDoc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.removeSuffix(" - Gashita")?.trim()
            ?: return null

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
            ?.let { Jsoup.parse(it).text().trim() }
            ?.takeIf { it.isNotBlank() }

        val infoBlocks = firstDoc.select(".anime_infos .anime_info")
        val genres: List<String> = firstDoc.select(".anime_infos .anime_info a[href*='/genero/']")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val seasonText: String? = firstDoc.selectFirst(".anime_infos .anime_info a[href*='/temporada/']")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }

        val statusText: String = infoBlocks
            .firstOrNull { it.text().contains("Status:", ignoreCase = true) }
            ?.text()?.substringAfter(":")?.trim().orEmpty()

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
                val epNameRaw: String = card.selectFirst(".animepag_episodios_item_nome")?.text()?.trim()
                    ?.ifBlank { linkEl.attr("title") }
                    ?.ifBlank { linkEl.text() }
                    ?.trim()
                    .orEmpty()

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
                    val rawText: String = el.attr("title").ifBlank { el.text() }.trim()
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
        val response = app.get(data, headers = defaultHeaders)
        val epHtml = response.text
        val doc = response.document

        val directSources = mutableListOf<Pair<String, Int>>()

        doc.select("video source[src], video[src]")
            .mapNotNull { el ->
                val rawSrc = el.attr("src").trim()
                if (rawSrc.isBlank()) null else fixUrl(rawSrc)
            }
            .distinct()
            .forEach { src ->
                val quality = when {
                    src.contains("1080") || src.contains("fullhd", ignoreCase = true) || src.contains("/zful/") -> Qualities.P1080.value
                    src.contains("720") || src.contains("hd", ignoreCase = true) || src.contains("/z333/") -> Qualities.P720.value
                    src.contains("sd", ignoreCase = true) || src.contains("iphonec", ignoreCase = true) || src.contains("/ziphonec/") -> Qualities.P480.value
                    else -> Qualities.Unknown.value
                }
                directSources.add(src to quality)
            }

        doc.select("meta[itemprop='contentURL'][content]")
            .mapNotNull { el ->
                val rawUrl = el.attr("content").trim()
                if (rawUrl.isBlank()) null else fixUrl(rawUrl)
            }
            .distinct()
            .forEach { contentUrl ->
                if (directSources.none { it.first == contentUrl }) {
                    val quality = when {
                        contentUrl.contains("1080") || contentUrl.contains("fullhd", ignoreCase = true) -> Qualities.P1080.value
                        contentUrl.contains("720") || contentUrl.contains("hd", ignoreCase = true) -> Qualities.P720.value
                        contentUrl.contains("sd", ignoreCase = true) || contentUrl.contains("iphonec", ignoreCase = true) -> Qualities.P480.value
                        else -> Qualities.Unknown.value
                    }
                    directSources.add(contentUrl to quality)
                }
            }

        var foundAny = false

        directSources.distinctBy { it.first }.forEachIndexed { idx, (videoUrl, quality) ->
            val qualityLabel = when (quality) {
                Qualities.P1080.value -> "FullHD"
                Qualities.P720.value -> "HD"
                Qualities.P480.value -> "SD"
                else -> "Player ${idx + 1}"
            }

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name ($qualityLabel)",
                    url = videoUrl,
                    type = if (videoUrl.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("User-Agent" to userAgent)
                    this.quality = quality
                }
            )
            foundAny = true
        }

        val iframes = doc.select("iframe[src]")
            .mapNotNull { el ->
                val src = el.attr("src").trim()
                if (src.isBlank()) null else fixUrl(src)
            }
            .filterNot { it.contains("ads", ignoreCase = true) || it.contains("waust", ignoreCase = true) }
            .distinct()

        for (iframeUrl in iframes) {
            val loaded = loadExtractor(iframeUrl, data, subtitleCallback, callback)
            if (loaded) foundAny = true
        }

        if (foundAny) return true

        val tabLabels = Regex("""aba-tg=["']([^"']+)["'][^>]*>([^<]+)<""")
            .findAll(epHtml)
            .associate { it.groupValues[1].trim() to it.groupValues[2].trim() }

        val filez4Links = Regex("""https?://fatshark\.xyz/filez4\.php\?t=[^"' <>]+""")
            .findAll(epHtml)
            .map { it.value }
            .distinct()
            .toList()

        if (filez4Links.isEmpty()) return false

        val tfaJs = app.get(
            url = "https://cdn.taboola.com/libtrc/unpkg/tfa.js",
            headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
        ).text

        filez4Links.forEachIndexed { idx, fzUrl ->
            try {
                val fzHtml = app.get(
                    fzUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to data)
                ).text
                val d15Url = Regex("""https?://rs12fbv\.lol/data15\.php\?token=[^"' <>]+""")
                    .find(fzHtml)?.value ?: return@forEachIndexed

                val d15Html = app.get(
                    d15Url,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to fzUrl)
                ).text
                val coempUrl = Regex("""https?://www\.coempregos\.com\.br/[^"' <>]+""")
                    .find(d15Html)?.value ?: return@forEachIndexed

                val coempHtml = app.get(
                    coempUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to d15Url)
                ).text
                val playerUrl = Regex("""https?://www\.gashita\.info/playerricas\.php\?[^"' <>]+""")
                    .find(coempHtml.replace("\n", " "))?.value ?: return@forEachIndexed

                val playerHtml = app.get(
                    playerUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to coempUrl)
                ).text
                val vidUrl = Regex("""var\s+vid\s*=\s*["']([^"']+)["']""")
                    .find(playerHtml)?.groupValues?.get(1) ?: return@forEachIndexed

                val step1Text = app.post(
                    url = "https://ads.animeyabu.net/adblock2.php",
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Origin" to mainUrl,
                        "Referer" to "$mainUrl/"
                    ),
                    data = mapOf(
                        "category" to "client",
                        "type" to "premium",
                        "ad" to tfaJs,
                        "url" to vidUrl
                    )
                ).text

                val token1 = Regex(""""publicidade"\s*:\s*"([^"]+)"""")
                    .find(step1Text)?.groupValues?.get(1) ?: return@forEachIndexed

                val step2Text = app.get(
                    url = "https://ads.animeyabu.net/adblock2.php",
                    params = mapOf(
                        "token" to token1,
                        "url" to vidUrl
                    ),
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Origin" to mainUrl,
                        "Referer" to "$mainUrl/"
                    )
                ).text

                val sigSuffix = Regex(""""publicidade"\s*:\s*"([^"]+)"""")
                    .find(step2Text)?.groupValues?.get(1) ?: return@forEachIndexed

                val finalUrl = vidUrl + sigSuffix

                val tabKey = "p${idx + 1}"
                val tabLabel = tabLabels[tabKey]

                val (defaultLabel, quality) = when {
                    vidUrl.contains("/zful/") -> "FullHD" to Qualities.P1080.value
                    vidUrl.contains("/z333/") -> "HD" to Qualities.P720.value
                    vidUrl.contains("/ziphonec/") -> "SD" to Qualities.P480.value
                    else -> "Player ${idx + 1}" to Qualities.Unknown.value
                }

                val label = tabLabel?.takeIf { it.isNotBlank() } ?: defaultLabel

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name ($label)",
                        url = finalUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf("User-Agent" to userAgent)
                        this.quality = quality
                    }
                )
                foundAny = true
            } catch (_: Exception) {
            }
        }

        return foundAny
    }
   }
