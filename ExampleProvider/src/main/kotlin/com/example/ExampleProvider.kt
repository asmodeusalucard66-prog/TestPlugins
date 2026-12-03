package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://redecanaisby.me"
    override var name = "RedeCanais"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon
    )

    override val mainPage = mainPageOf(
        "$mainUrl/browse-filmes-videos-1-date.html" to "Filmes",
        "$mainUrl/browse-series-videos-1-date.html" to "Séries",
        "$mainUrl/browse-animacao-videos-1-date.html" to "Animação",
        "$mainUrl/newvideos.html" to "Novos Vídeos",
        "$mainUrl/topvideos.html" to "Mais Acessados"
    )

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = this.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(anchor.attr("href")) ?: return null
        val title = this.selectFirst("h3 a, .pm-video-li-title a, span")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: anchor.text().trim()

        if (title.isBlank() || title.equals("Acessar", ignoreCase = true)) return null

        val img = this.selectFirst("img")
        val posterUrl = fixUrlNull(
            img?.attr("data-echo")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")
        )

        val isSeries = href.contains("lista-de-episodios", ignoreCase = true) ||
                title.contains("Temporada", ignoreCase = true) ||
                title.contains("Episódio", ignoreCase = true)

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
            }
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page > 1 && request.data.contains("-1-")) {
            request.data.replace("-1-", "-$page-")
        } else {
            request.data
        }

        val doc = app.get(url).document
        val items = doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li, ul.pm-ul-carousel-videos li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/search.php?keywords=$encoded"
        val doc = app.get(url).document

        val results = mutableListOf<SearchResponse>()

        // Nova estrutura da busca: <div class="listagem"><div><span>Título</span> - <a href="...">Acessar</a></div></div>
        doc.select("div.listagem div").forEach { row ->
            val title = row.selectFirst("span")?.text()?.trim()
                ?: row.ownText().removeSuffix("-").trim()
            val href = fixUrlNull(row.selectFirst("a[href]")?.attr("href")) ?: return@forEach

            if (title.isNotBlank()) {
                val isSeries = href.contains("lista-de-episodios", ignoreCase = true) ||
                        title.contains("Temporada", ignoreCase = true)
                if (isSeries) {
                    results.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries))
                } else {
                    results.add(newMovieSearchResponse(title, href, TvType.Movie))
                }
            }
        }

        // Fallback caso o site retorne cards padrão em alguma consulta
        if (results.isEmpty()) {
            doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li").mapNotNullTo(results) {
                it.toSearchResult()
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = fixUrl(url)
        val doc = app.get(cleanUrl).document

        val rawTitle = doc.selectFirst("h1[itemprop=name], .pm-video-heading h1, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - RedeCanais")?.trim()
            ?: "Sem Título"

        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".pm-video-poster img, #video-wrapper img")?.attr("src")
        )

        val plot = doc.selectFirst("div.pm-video-description, div[itemprop=description], meta[name=description]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            ?.trim()

        // Procura episódios na grade (página de lista de episódios ou episódios relacionados)
        val episodeElements = doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li")
            .filter { li ->
                val a = li.selectFirst("a[href]")
                val href = a?.attr("href").orEmpty()
                href.isNotBlank() && !href.contains("lista-de-episodios", ignoreCase = true)
            }

        if (episodeElements.isNotEmpty()) {
            val episodes = episodeElements.mapIndexedNotNull { index, li ->
                val anchor = li.selectFirst("a[href]") ?: return@mapIndexedNotNull null
                val epUrl = fixUrlNull(anchor.attr("href")) ?: return@mapIndexedNotNull null
                val epTitle = li.selectFirst("h3 a, .pm-video-li-title a")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: anchor.attr("title").trim().takeIf { it.isNotBlank() }
                    ?: "Episódio ${index + 1}"

                val epThumb = fixUrlNull(
                    li.selectFirst("img")?.attr("data-echo")?.takeIf { it.isNotBlank() }
                        ?: li.selectFirst("img")?.attr("src")
                )

                val seasonNum = Regex("""(\d+)[ªa°]?\s*Temporada""", RegexOption.IGNORE_CASE)
                    .find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val epNum = Regex("""Epis[óo]dio\s*(\d+)""", RegexOption.IGNORE_CASE)
                    .find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: (index + 1)

                newEpisode(epUrl) {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = epThumb
                }
            }.distinctBy { it.data }

            return newTvSeriesLoadResponse(rawTitle, cleanUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        // Caso seja página direta de filme ou episódio único com player embutido
        return newMovieLoadResponse(rawTitle, cleanUrl, TvType.Movie, cleanUrl) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = fixUrl(data)
        val doc = app.get(pageUrl).document

        val iframeSrc = doc.selectFirst("iframe[name=Player], iframe[src*=/player3/], iframe[src*=player]")
            ?.attr("src")
            ?.let { fixUrlNull(it) }
            ?: return false

        val playerHeaders = mapOf(
            "Referer" to pageUrl,
            "Origin" to mainUrl,
            "X-Requested-With" to "XMLHttpRequest"
        )

        val playerResponse = app.get(iframeSrc, headers = playerHeaders)
        val playerHtml = playerResponse.text

        // 1. Verifica se já existe link direto .mp4 ou .m3u8 no HTML/script do player
        val directMediaRegex = Regex("""https?://[^\s"'<>]+?\.(?:mp4|m3u8)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
        directMediaRegex.findAll(playerHtml).forEach { match ->
            val mediaUrl = match.value.replace("\\/", "/")
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name Direct",
                    url = mediaUrl
                ) {
                    this.referer = iframeSrc
                    this.quality = Qualities.Unknown.value
                }
            )
        }

        // 2. Extrai o parâmetro vid / id do iframe ou do HTML do player para consultar /player3/server.php
        val vid = Regex("""[?&](?:vid|id)=([^&"']+)""").find(iframeSrc)?.groupValues?.getOrNull(1)
            ?: Regex("""(?:vid|video_id|data-id)\s*[:=]\s*["']([^"']+)["']""").find(playerHtml)?.groupValues?.getOrNull(1)

        if (!vid.isNullOrBlank()) {
            val resolveUrl = "$mainUrl/player3/server.php?action=resolve&vid=$vid"
            val resolveText = app.get(resolveUrl, headers = playerHeaders + ("Referer" to iframeSrc)).text

            directMediaRegex.findAll(resolveText).forEach { match ->
                val resolvedMedia = match.value.replace("\\/", "/")
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name Server",
                        url = resolvedMedia
                    ) {
                        this.referer = iframeSrc
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        return true
    }
}
