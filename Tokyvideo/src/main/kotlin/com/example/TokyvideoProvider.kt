package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class TokyvideoProvider : MainAPI() {
    override var mainUrl = "https://www.tokyvideo.com"
    override var name = "Tokyvideo"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Cartoon, TvType.Anime, TvType.Movie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "X-Requested-With" to "XMLHttpRequest",
        "Referer" to "$mainUrl/br/procurar"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/br/desenhos?page=" to "Desenhos",
        "$mainUrl/br/séries?page=" to "Séries",
        "$mainUrl/br/filmes-de-animacao?page=" to "Filmes de Animação",
        "$mainUrl/br/filmes?page=" to "Filmes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("?page=") else "${request.data}$page"
        val document = app.get(url, headers = defaultHeaders).document
        val home = document.select("div.thumb-video").mapNotNull {
            it.toSearchResult()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val seriesLink = this.selectFirst("a.info-uploader[href*=/séries/], a.info-uploader[href*=/series/]")
        val videoLink = this.selectFirst("div.thumb-video__meta h3 a, a.thumb-duracion") ?: return null

        val targetLink = seriesLink ?: videoLink
        val title = targetLink.text().ifBlank { videoLink.attr("title") }.trim()
        if (title.isBlank() || title.contains("Vídeos em tendência", ignoreCase = true)) return null

        val href = fixUrl(targetLink.attr("href"))
        val img = this.selectFirst("img")
        val rawPoster = img?.attr("data-src")?.ifBlank { img.attr("src") } ?: ""
        val posterUrl = if (rawPoster.startsWith("data:")) null else fixUrlNull(rawPoster)

        val type = if (href.contains("/séries/") || href.contains("/series/")) TvType.TvSeries else TvType.Movie
        return newAnimeSearchResponse(title, href, type) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        val keywords = cleanQuery.split(Regex("\\s+")).filter { it.length >= 2 }
        val results = mutableListOf<SearchResponse>()

        try {
            val postDoc = app.post(
                "$mainUrl/br/procurar",
                data = mapOf("q" to cleanQuery, "search" to cleanQuery),
                headers = defaultHeaders
            ).document

            postDoc.select("div.thumb-video").mapNotNull { it.toSearchResult() }
                .filter { res -> keywords.all { kw -> res.name.contains(kw, ignoreCase = true) } }
                .forEach { results.add(it) }
        } catch (_: Exception) {
        }

        if (results.isEmpty()) {
            val catalogUrls = listOf(
                "$mainUrl/br/séries",
                "$mainUrl/br/desenhos",
                "$mainUrl/br/filmes-de-animacao"
            )
            for (catUrl in catalogUrls) {
                try {
                    val doc = app.get(catUrl, headers = defaultHeaders).document
                    doc.select("div.thumb-video").mapNotNull { it.toSearchResult() }
                        .filter { res -> keywords.all { kw -> res.name.contains(kw, ignoreCase = true) } }
                        .forEach { results.add(it) }
                } catch (_: Exception) {
                }
            }
        }

        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = defaultHeaders).document

        val parentSeriesHref = if (url.contains("/video/")) {
            document.selectFirst("span.name-channel a[href*=/séries/], span.name-channel a[href*=/series/], a.info-uploader[href*=/séries/], a.info-uploader[href*=/series/]")?.attr("href")
        } else {
            null
        }

        val targetUrl = if (!parentSeriesHref.isNullOrBlank()) fixUrl(parentSeriesHref) else url
        val targetDoc = if (targetUrl != url) app.get(targetUrl, headers = defaultHeaders).document else document

        if (targetUrl.contains("/séries/") || targetUrl.contains("/series/")) {
            val title = targetDoc.selectFirst("h2.series-detail--content--title, h1")?.text()?.trim() ?: "Série"
            val posterImg = targetDoc.selectFirst("div.series-detail--img img")
            val rawPoster = posterImg?.attr("data-src")?.ifBlank { posterImg.attr("src") } ?: ""
            val poster = if (rawPoster.startsWith("data:")) null else fixUrlNull(rawPoster)
            val plot = targetDoc.selectFirst("p.series-detail--content--desc")?.text()?.trim()

            val episodes = mutableListOf<Episode>()
            var pageNum = 1
            var currentDoc = targetDoc

            while (pageNum <= 5) {
                currentDoc.select("div#videos-container div.thumb-video, div.thumb-video").forEach { item ->
                    val a = item.selectFirst("div.thumb-video__meta h3 a, a.thumb-duracion") ?: return@forEach
                    val epUrl = fixUrl(a.attr("href"))
                    if (!epUrl.contains("/video/")) return@forEach
                    val epName = a.text().ifBlank { a.attr("title") }.trim()
                    val thumbImg = item.selectFirst("a.thumb-duracion img, img")
                    val rawThumb = thumbImg?.attr("data-src")?.ifBlank { thumbImg.attr("src") } ?: ""
                    val thumb = if (rawThumb.startsWith("data:")) null else fixUrlNull(rawThumb)

                    if (epName.isNotBlank()) {
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epName
                                this.posterUrl = thumb
                            }
                        )
                    }
                }

                val nextHref = currentDoc.selectFirst("li.pagination_item--next a")?.attr("href")
                if (!nextHref.isNullOrBlank()) {
                    pageNum++
                    currentDoc = app.get(fixUrl(nextHref), headers = defaultHeaders).document
                } else {
                    break
                }
            }

            val sortedEpisodes = episodes.distinctBy { it.data }.reversed()
            return newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, sortedEpisodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        } else {
            val title = document.selectFirst("div.data-video__title h1, h1")?.text()?.trim() ?: "Vídeo"
            val poster = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
            val plot = document.selectFirst("p#resume")?.text()?.trim()
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, headers = defaultHeaders).document
        val videoSrc = document.selectFirst("video#tokyvideo_player source, video source")?.attr("src")
        if (!videoSrc.isNullOrBlank()) {
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} HD",
                    url = videoSrc,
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
