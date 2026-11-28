package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class SuperAnimesProvider : MainAPI() {
    override var mainUrl = "https://superanimes.in"
    override var name = "Super Animes"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Últimos Lançamentos",
        "$mainUrl/animes-dublado?page=" to "Animes Dublados",
        "$mainUrl/anime?page=" to "Animes Legendados",
        "$mainUrl/tokusatsu?page=" to "Tokusatsu"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (request.data == "$mainUrl/") request.data else "${request.data}$page"
        val document = app.get(targetUrl).document
        val home = document.select("div.box-anime").mapNotNull {
            it.toSearchResult()
        }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a.tt, a.thumb") ?: return null
        val title = link.attr("title").ifBlank { link.text() }.trim()
        if (title.isBlank()) return null
        val href = fixUrl(link.attr("href"))
        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/busca/?search_query=${query.replace(" ", "+")}"
        val document = app.get(url).document
        return document.select("div.box-anime").mapNotNull {
            it.toSearchResult()
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url).document
        val title = document.selectFirst("h1, h2.tt-padrao")?.text()?.replace("//", "")?.trim() ?: "Anime"
        val poster = fixUrlNull(document.selectFirst("div.img-anime img, meta[property=og:image]")?.let {
            it.attr("src").ifBlank { it.attr("content") }
        })
        val plot = document.selectFirst("div.sinopse, meta[name=description]")?.let {
            it.text().ifBlank { it.attr("content") }
        }

        // Se o link aberto já for um episódio (/videos/...), tenta buscar a página da temporada pelo botão "Ver todos Episódios"
        val seasonLink = document.selectFirst("a:contains(Ver todos Epis)")?.attr("href")
        val epDoc = if (!seasonLink.isNullOrBlank() && url.contains("/videos/")) {
            app.get(fixUrl(seasonLink)).document
        } else {
            document
        }

        val episodes = epDoc.select("a[href*=/videos/]").mapNotNull { a ->
            val epUrl = fixUrl(a.attr("href"))
            val epTitle = a.attr("title").ifBlank { a.text() }.trim()
            if (epTitle.isBlank() || epTitle.contains("Anterior", true) || epTitle.contains("Proximo", true)) {
                null
            } else {
                newEpisode(epUrl) {
                    this.name = epTitle
                }
            }
        }.distinctBy { it.data }.ifEmpty {
            // Fallback: se só tiver o próprio vídeo, entrega ele mesmo para dar play imediato
            listOf(newEpisode(url) { this.name = title })
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Dubbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        val sdUrl = document.selectFirst("link[itemprop=embedURL]")?.attr("href")
        if (!sdUrl.isNullOrBlank()) {
            val hdUrl = sdUrl.replace("/appsd2/", "/apphd2/")
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} HD",
                    url = hdUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = data
                }
            )
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} SD",
                    url = sdUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = data
                }
            )
            return true
        }
        return false
    }
}
