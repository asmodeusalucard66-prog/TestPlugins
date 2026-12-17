package com.Gashita

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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

        val items = doc.select("a[href*='/anime/']")
            .filterNot { it.attr("href").contains("/letra/") }
            .distinctBy { it.attr("abs:href") }
            .mapNotNull { it.toAnimeSearchResult() }

        return newHomePageResponse(request.name, items)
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

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get(
            url = "$mainUrl/busca",
            params = mapOf("s" to query),
            headers = defaultHeaders
        ).document

        val searchItems = doc.select(".epi_loop_item").mapNotNull { card ->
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

        if (searchItems.isNotEmpty()) return searchItems

        return doc.select("a[href*='/anime/']")
            .filterNot { it.attr("href").contains("/letra/") }
            .distinctBy { it.attr("abs:href") }
            .mapNotNull { it.toAnimeSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = defaultHeaders).document

        // Se a URL já for uma página de episódio (/video/...), resolve direto como item único
        if (url.contains("/video/")) {
            val rawEpTitle: String? = doc.selectFirst("h1, meta[property=og:title]")
                ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            val epTitle: String = rawEpTitle
                ?.removeSuffix(" - Gashita")
                ?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Episódio"

            val poster: String? = fixUrlNull(doc.selectFirst("meta[property=og:image]")?.attr("content"))
            val ep = newEpisode(url) {
                this.name = epTitle
                this.episode = Regex("""(\d+)""").find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            }

            return newAnimeLoadResponse(epTitle, url, TvType.Anime) {
                this.posterUrl = poster
                addEpisodes(DubStatus.Subbed, listOf(ep))
            }
        }

        val title: String = doc.selectFirst(".anime_container_titulo")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.removeSuffix(" - Gashita")?.trim()
            ?: return null

        val poster: String? = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".anime_container_titulo")?.parent()?.selectFirst("img")?.attr("src")
        )

        val description: String? = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?.replace(Regex("""<[^>]+>"""), "")
            ?.trim()

        val seasonText: String? = doc.selectFirst("a[href*='/temporada/']")?.text()?.trim()
        val isDubbed: Boolean = title.contains("dublado", ignoreCase = true) ||
            url.contains("dublado", ignoreCase = true)

        val episodeElements = doc.select(".animepag_episodios_container .animepag_episodios_item a[href*='/video/']")
            .ifEmpty { doc.select("a[href*='/video/']") }
            .distinctBy { it.attr("abs:href") }

        val episodes = episodeElements.mapIndexedNotNull { index, el ->
            val epUrl: String = fixUrlNull(el.attr("href")) ?: return@mapIndexedNotNull null
            val rawText: String = el.attr("title").ifBlank { el.text() }.trim()
            val epNum: Int = Regex("""(?:ep(?:is[oó]dio)?\s*)?(\d+)""", RegexOption.IGNORE_CASE)
                .find(rawText)?.groupValues?.get(1)?.toIntOrNull()
                ?: (index + 1)

            val epName: String = if (seasonText != null && !rawText.contains(seasonText, ignoreCase = true)) {
                rawText.ifBlank { "Episódio $epNum ($seasonText)" }
            } else {
                rawText.ifBlank { "Episódio $epNum" }
            }

            newEpisode(epUrl) {
                this.name = epName
                this.episode = epNum
            }
        }.sortedBy { it.episode }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = description
            if (!seasonText.isNullOrBlank()) {
                this.tags = listOf(seasonText)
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

        // Mapeia rótulo das abas (ex: "Player SD", "Player HD", "Player FULLHD") se existirem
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

        var foundAny = false

        filez4Links.forEachIndexed { idx, fzUrl ->
            try {
                // 1) filez4.php -> rs12fbv.lol/data15.php?token=...
                val fzHtml = app.get(
                    fzUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to data)
                ).text
                val d15Url = Regex("""https?://rs12fbv\.lol/data15\.php\?token=[^"' <>]+""")
                    .find(fzHtml)?.value ?: return@forEachIndexed

                // 2) data15.php -> coempregos.com.br/?token=...
                val d15Html = app.get(
                    d15Url,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to fzUrl)
                ).text
                val coempUrl = Regex("""https?://www\.coempregos\.com\.br/[^"' <>]+""")
                    .find(d15Html)?.value ?: return@forEachIndexed

                // 3) coempregos.com.br -> playerricas.php
                val coempHtml = app.get(
                    coempUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to d15Url)
                ).text
                val playerUrl = Regex("""https?://www\.gashita\.info/playerricas\.php\?[^"' <>]+""")
                    .find(coempHtml.replace("\n", " "))?.value ?: return@forEachIndexed

                // 4) Extrai var vid (e prévia var img) dentro do playerricas.php
                val playerHtml = app.get(
                    playerUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to coempUrl)
                ).text
                val vidUrl = Regex("""var\s+vid\s*=\s*["']([^"']+)["']""")
                    .find(playerHtml)?.groupValues?.get(1) ?: return@forEachIndexed

                // 5) Handshake Etapa 1: POST no adblock2.php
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

                // 6) Handshake Etapa 2: GET no adblock2.php com token + url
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
                // Ignora espelho quebrado/inexistente e segue para os demais
            }
        }

        return foundAny
    }
}
