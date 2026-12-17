package com.Gashita

import android.util.Log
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

    private val logTag = "GashitaDebug"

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

    private val blockedDomains = listOf(
        "taboola.com",
        "waust.at",
        "histats.com",
        "doubleclick.net",
        "googlesyndication.com",
        "adservice.google",
        "popads.net",
        "exoclick.com",
        "juicyads.com",
        "pixverse_mp4_media",
        "errorfile.mp4",
        "streamimage-error.png"
    )

    private fun isBlockedOrAdUrl(url: String): Boolean =
        blockedDomains.any { url.contains(it, ignoreCase = true) }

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
            else if (cleanSuffix.startsWith("&")) baseUrl + "?" + cleanSuffix.drop(1)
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
            val isDubEp = startUrl.contains("dublado", ignoreCase = true) ||
                epTitle.contains("dublado", ignoreCase = true)
            val ep = newEpisode(startUrl) {
                this.name = epTitle
                this.episode = Regex("""(\d+)""").find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            }

            return newAnimeLoadResponse(epTitle, startUrl, TvType.Anime) {
                this.posterUrl = poster
                addEpisodes(
                    if (isDubEp) DubStatus.Dubbed else DubStatus.Subbed,
                    listOf(ep)
                )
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

    private data class PlayerCandidate(
        val tabId: String,
        val label: String,
        val quality: Int,
        val routeUrl: String
    )

    private fun inferQualityFromText(text: String, fallback: Int = Qualities.Unknown.value): Int = when {
        text.contains("fullhd", ignoreCase = true) ||
            text.contains("1080", ignoreCase = true) ||
            text.contains("/zful/", ignoreCase = true) -> Qualities.P1080.value
        text.contains("hd", ignoreCase = true) ||
            text.contains("720", ignoreCase = true) ||
            text.contains("/z333/", ignoreCase = true) -> Qualities.P720.value
        text.contains("sd", ignoreCase = true) ||
            text.contains("480", ignoreCase = true) ||
            text.contains("iphonec", ignoreCase = true) ||
            text.contains("/ziphonec/", ignoreCase = true) -> Qualities.P480.value
        else -> fallback
    }

    private suspend fun emitStreamLink(
        callback: (ExtractorLink) -> Unit,
        displayName: String,
        streamUrl: String,
        refererUrl: String,
        qualityVal: Int
    ) {
        val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
        val link = newExtractorLink(
            source = name,
            name = displayName,
            url = streamUrl,
            type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        ) {
            this.referer = refererUrl
            this.quality = qualityVal
            this.headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to refererUrl
            )
        }
        callback.invoke(link)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(logTag, "loadLinks iniciado para: $data")
        val epHtml = app.get(data, headers = defaultHeaders).text
        val epDoc = Jsoup.parse(epHtml, data)
        var foundAny = false
        val emittedUrls = mutableSetOf<String>()

        // 1. Mapeia abas SD / HD / FULLHD (ex: aba-tg="p1" -> "Player SD")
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

        // 2. Coleta candidatos das abas/containers (#p1, #p2, #p3...) e de qualquer filez4.php solto
        val candidates = mutableListOf<PlayerCandidate>()
        val seenRouteUrls = mutableSetOf<String>()

        epDoc.select(".video_container[id], [id^=p].video_container").forEachIndexed { idx, container ->
            val tabId = container.id().trim().ifBlank { "p${idx + 1}" }
            val tabLabel = tabLabels[tabId]?.takeIf { it.isNotBlank() } ?: "Player ${idx + 1}"
            val quality = inferQualityFromText(tabLabel)

            container.select("a[href], iframe[src], video source[src], video[src]").forEach { el ->
                val rawAttr = when (el.tagName()) {
                    "a" -> el.attr("href")
                    "iframe" -> el.attr("src")
                    else -> el.attr("src")
                }.trim().replace("&amp;", "&")
                val fixed = fixUrlNull(rawAttr) ?: return@forEach
                if (isBlockedOrAdUrl(fixed)) return@forEach
                if (seenRouteUrls.add(fixed)) {
                    candidates.add(PlayerCandidate(tabId, tabLabel, quality, fixed))
                }
            }
        }

        Regex("""https?://[^"' <>&\\]*fatshark[^"' <>&\\]*/filez4\.php\?t=[^"' <>&\\]+""")
            .findAll(epHtml)
            .map { it.value.replace("&amp;", "&") }
            .distinct()
            .forEachIndexed { idx, fzUrl ->
                if (seenRouteUrls.add(fzUrl)) {
                    val tabId = "p${idx + 1}"
                    val tabLabel = tabLabels[tabId]?.takeIf { it.isNotBlank() } ?: "Opção ${idx + 1}"
                    candidates.add(
                        PlayerCandidate(
                            tabId = tabId,
                            label = tabLabel,
                            quality = inferQualityFromText(tabLabel),
                            routeUrl = fzUrl
                        )
                    )
                }
            }

        Log.d(logTag, "Candidatos encontrados (${candidates.size}): ${candidates.map { "${it.label}=${it.routeUrl}" }}")

        val tfaJs = runCatching {
            app.get(
                url = "https://cdn.taboola.com/libtrc/unpkg/tfa.js",
                headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
            ).text
        }.onFailure { err ->
            Log.e(logTag, "Falha ao baixar tfa.js: ${err.message}")
        }.getOrDefault("")

        // 3. Resolve cada candidato (cadeia filez4 -> data15 -> coempregos -> playerricas -> adblock2 R2, ou link direto)
        candidates.forEachIndexed { idx, cand ->
            try {
                Log.d(logTag, "[$idx] Resolvendo (${cand.label}): ${cand.routeUrl}")

                var currentUrl = cand.routeUrl
                var currentReferer = data

                if (currentUrl.contains("filez4.php", ignoreCase = true)) {
                    val fzHtml = app.get(
                        currentUrl,
                        headers = mapOf("User-Agent" to userAgent, "Referer" to currentReferer)
                    ).text
                    val d15Url = extractMetaRefreshUrl(fzHtml, currentUrl)
                        ?: Regex("""https?://[^"' <>&\\]+/data15\.php\?[^"' <>&\\]+""")
                            .find(fzHtml)?.value?.replace("&amp;", "&")
                    Log.d(logTag, "[$idx] d15Url: $d15Url")
                    if (d15Url == null) return@forEachIndexed

                    val d15Resp = app.get(
                        d15Url,
                        headers = mapOf("User-Agent" to userAgent, "Referer" to currentUrl)
                    )
                    val d15Html = d15Resp.text
                    val sortedRef = d15Resp.headers["referer"]
                        ?.trim()
                        ?.takeIf { it.startsWith("http", ignoreCase = true) }
                        ?.let { if (it.endsWith("/")) it else "$it/" }
                        ?: pickSpoofedReferer()

                    val coempUrl = extractMetaRefreshUrl(d15Html, d15Url)
                        ?: Regex("""https?://[^"' <>&\\]*coempregos[^"' <>&\\]*""")
                            .find(d15Html)?.value?.replace("&amp;", "&")
                    Log.d(logTag, "[$idx] coempUrl: $coempUrl | ref: $sortedRef")
                    if (coempUrl == null) return@forEachIndexed

                    val coempHtml = app.get(
                        coempUrl,
                        headers = mapOf("User-Agent" to userAgent, "Referer" to sortedRef),
                        allowRedirects = false
                    ).text

                    val coempDoc = Jsoup.parse(coempHtml, coempUrl)
                    val iframePlayerSrc = coempDoc.selectFirst("iframe[src*=playerricas.php]")
                        ?.attr("src")
                        ?.trim()
                        ?.replace("&amp;", "&")
                        ?.let { fixUrlNull(it) ?: if (it.startsWith("http")) it else null }

                    val flatCoempHtml = coempHtml.replace(Regex("""[\r\n]+"""), " ")

                    // Tenta achar playerricas.php via iframe ou regex, ou algum stream direto no coempregos
                    val playerUrl = iframePlayerSrc
                        ?: Regex("""https?://[^"' <>&\\]+/playerricas\.php\?[^"' <>&\\]+""")
                            .find(flatCoempHtml)?.value?.replace("&amp;", "&")
                    Log.d(logTag, "[$idx] playerUrl: $playerUrl")

                    if (playerUrl != null) {
                        currentUrl = playerUrl
                        currentReferer = coempUrl
                    } else {
                        val directCoempStream = Regex("""https?://[^"' <>&\\"]+(?:\.m3u8|\.mp4|videohls\.php[^"' <>&\\"]*|googlevideo\.com[^"' <>&\\"]*|blogger\.com[^"' <>&\\"]*)""")
                            .findAll(flatCoempHtml)
                            .map { it.value.replace("\\/", "/").replace("&amp;", "&") }
                            .firstOrNull { !isBlockedOrAdUrl(it) }

                        if (directCoempStream != null && emittedUrls.add(directCoempStream)) {
                            val q = inferQualityFromText("${cand.label} $directCoempStream", cand.quality)
                            emitStreamLink(callback, "$name (${cand.label})", directCoempStream, coempUrl, q)
                            foundAny = true
                        }
                        return@forEachIndexed
                    }
                }

                if (currentUrl.contains("playerricas.php", ignoreCase = true)) {
                    val playerHtml = app.get(
                        currentUrl,
                        headers = mapOf("User-Agent" to userAgent, "Referer" to currentReferer)
                    ).text

                    val queryUrl = Regex("""[?&]url=([^&"'\s<>]+)""")
                        .find(currentUrl)?.groupValues?.get(1)
                        ?.let { URLDecoder.decode(it, "UTF-8") }

                    val jsVid = Regex("""var\s+vid\s*=\s*["']([^"']+)["']""")
                        .find(playerHtml)?.groupValues?.get(1)
                        ?.takeIf { it.isNotBlank() }

                    val vidUrl = jsVid ?: queryUrl
                    Log.d(logTag, "[$idx] vidUrl: $vidUrl")
                    if (vidUrl.isNullOrBlank() || isBlockedOrAdUrl(vidUrl)) return@forEachIndexed

                    val isR2Url = vidUrl.contains(".r2.cloudflarestorage.com", ignoreCase = true)

                    val playableUrl: String? = if (tfaJs.isNotBlank() && !vidUrl.contains(".m3u8", ignoreCase = true)) {
                        val step1Text = app.post(
                            url = "https://ads.animeyabu.net/adblock2.php",
                            headers = mapOf(
                                "User-Agent" to userAgent,
                                "Origin" to mainUrl,
                                "Referer" to currentUrl
                            ),
                            data = mapOf(
                                "category" to "client",
                                "type" to "premium",
                                "ad" to tfaJs,
                                "url" to vidUrl
                            )
                        ).text

                        val token1 = Regex(""""publicidade"\s*:\s*"([^"]+)"""")
                            .find(step1Text)?.groupValues?.get(1)
                        Log.d(logTag, "[$idx] token1 obtido: ${!token1.isNullOrBlank()}")

                        if (!token1.isNullOrBlank()) {
                            val step2Text = app.get(
                                url = "https://ads.animeyabu.net/adblock2.php",
                                params = mapOf(
                                    "token" to token1,
                                    "url" to vidUrl
                                ),
                                headers = mapOf(
                                    "User-Agent" to userAgent,
                                    "Origin" to mainUrl,
                                    "Referer" to currentUrl
                                )
                            ).text

                            val sigSuffix = Regex(""""publicidade"\s*:\s*"([^"]+)"""")
                                .find(step2Text)?.groupValues?.get(1).orEmpty().trim()

                            val hasValidSig = sigSuffix.isNotBlank() &&
                                (sigSuffix.startsWith("?") || sigSuffix.startsWith("&")) &&
                                !sigSuffix.contains("undefined", ignoreCase = true) &&
                                (
                                    sigSuffix.contains("X-Amz-Signature", ignoreCase = true) ||
                                        sigSuffix.contains("wmsAuthSign", ignoreCase = true)
                                    )

                            Log.d(logTag, "[$idx] hasValidSig: $hasValidSig")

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

                    if (!playableUrl.isNullOrBlank() && emittedUrls.add(playableUrl)) {
                        val q = inferQualityFromText("${cand.label} $vidUrl", cand.quality)
                        Log.d(logTag, "[$idx] Emitindo (${cand.label}): $playableUrl")
                        emitStreamLink(
                            callback = callback,
                            displayName = "$name (${cand.label})",
                            streamUrl = playableUrl,
                            refererUrl = currentUrl,
                            qualityVal = q
                        )
                        foundAny = true
                    }
                } else {
                    // Link direto de vídeo ou iframe embutido na aba
                    if (currentUrl.contains(".m3u8", ignoreCase = true) ||
                        currentUrl.contains(".mp4", ignoreCase = true) ||
                        currentUrl.contains("googlevideo.com", ignoreCase = true) ||
                        currentUrl.contains("blogger.com", ignoreCase = true)
                    ) {
                        if (emittedUrls.add(currentUrl)) {
                            val q = inferQualityFromText("${cand.label} $currentUrl", cand.quality)
                            emitStreamLink(callback, "$name (${cand.label})", currentUrl, data, q)
                            foundAny = true
                        }
                    } else if (loadExtractor(currentUrl, data, subtitleCallback, callback)) {
                        foundAny = true
                    }
                }
            } catch (e: Exception) {
                Log.e(logTag, "[$idx] Erro ao resolver ${cand.label}: ${e.stackTraceToString()}")
            }
        }

        // 4. Varredura extra na página do episódio por fontes diretas (Blogger, Google/videoplayback, MP4/M3U8, iframes)
        val extraStreams = buildList {
            epDoc.select("video source[src], video[src], source[src]").forEach { el ->
                fixUrlNull(el.attr("src").trim())?.let { add(it) }
            }
            epDoc.select("meta[itemprop='contentURL'][content]").forEach { el ->
                fixUrlNull(el.attr("content").trim())?.let { add(it) }
            }
            Regex("""https?://[^"' <>&\\"]+(?:\.m3u8|\.mp4|googlevideo\.com/videoplayback[^"' <>&\\"]*|blogger\.com/video\.g[^"' <>&\\"]*)""")
                .findAll(epHtml)
                .forEach { m ->
                    val cleaned = m.value.replace("\\/", "/").replace("&amp;", "&")
                    fixUrlNull(cleaned)?.let { add(it) }
                }
        }.filterNot { isBlockedOrAdUrl(it) || it.contains(".r2.cloudflarestorage.com", ignoreCase = true) }
            .distinct()

        extraStreams.forEachIndexed { idx, streamUrl ->
            if (emittedUrls.add(streamUrl)) {
                val q = inferQualityFromText(streamUrl)
                Log.d(logTag, "[Extra #$idx] Emitindo fonte direta: $streamUrl")
                emitStreamLink(
                    callback = callback,
                    displayName = "$name (Fonte ${idx + 1})",
                    streamUrl = streamUrl,
                    refererUrl = data,
                    qualityVal = q
                )
                foundAny = true
            }
        }

        epDoc.select("iframe[src]")
            .mapNotNull { fixUrlNull(it.attr("src").trim()) }
            .filterNot { isBlockedOrAdUrl(it) }
            .distinct()
            .forEach { iframeUrl ->
                Log.d(logTag, "[Iframe] Tentando loadExtractor: $iframeUrl")
                if (loadExtractor(iframeUrl, data, subtitleCallback, callback)) {
                    foundAny = true
                }
            }

        Log.d(logTag, "loadLinks finalizado para $data | foundAny=$foundAny")
        return foundAny
    }
}
