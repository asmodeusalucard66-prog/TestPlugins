package com.anroll // ajuste para o pacote do seu subprojeto AnRoll

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder

class AnRollProvider : MainAPI() {
    override var mainUrl = "https://anroll.cc"
    override var name = "AnRoll"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Mobile Safari/537.36"

    private fun headers(referer: String = mainUrl): Map<String, String> = mapOf(
        "User-Agent" to defaultUserAgent,
        "Referer" to referer
    )

    override val mainPage = mainPageOf(
        "$mainUrl/animes/" to "Animes",
        "$mainUrl/episodios/" to "Últimos Episódios"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (page <= 1) {
            request.data
        } else {
            val base = request.data.trimEnd('/')
            "$base/page/$page/"
        }

        val doc = app.get(targetUrl, headers = headers()).document
        val items = doc.select("article.item").mapNotNull { el ->
            val linkEl = el.selectFirst("div.image a[href], a[href]") ?: return@mapNotNull null
            val href = fixUrl(linkEl.attr("href"))
            val title: String = el.selectFirst("h3.title, h3, .data h3")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: linkEl.attr("title").trim()
            if (title.isBlank()) return@mapNotNull null

            val imgEl = el.selectFirst("div.image img, img")
            val rawThumb: String? = imgEl?.attr("data-src")?.trim()?.takeIf { it.isNotEmpty() }
                ?: imgEl?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
            val poster: String? = rawThumb?.let { fixUrlNull(it) }

            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
            }
        }.distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = headers()).document

        return doc.select("article.item, .result-item, article").mapNotNull { el ->
            val a = el.selectFirst("a[href*='/animes/'], a[href*='/episodios/'], a[href*='/filmes/']")
                ?: return@mapNotNull null
            val href = fixUrl(a.attr("href"))
            val title: String = el.selectFirst("h3.title, h3, .title a, a")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            val img = el.selectFirst("img")
            val rawThumb: String? = img?.attr("data-src")?.trim()?.takeIf { it.isNotEmpty() }
                ?: img?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
            val poster: String? = rawThumb?.let { fixUrlNull(it) }

            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
            }
        }.distinctBy { it.url }
    }

    private fun detectDubStatus(text: String, url: String): DubStatus {
        val combined = "$text $url".lowercase()
        return if (combined.contains("dublado") || combined.contains("dub")) {
            DubStatus.Dubbed
        } else {
            DubStatus.Subbed
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers()).document

        if (url.contains("/episodios/")) {
            val epTitle: String = doc.selectFirst("h1.entry-title, h1, meta[property=og:title]")
                ?.let { if (it.hasAttr("content")) it.attr("content") else it.text() }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "Episódio"

            val rawPoster: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?: doc.selectFirst("img")?.attr("src")?.trim()
            val poster: String? = rawPoster?.let { fixUrlNull(it) }

            val ep = newEpisode(url) {
                name = epTitle
                posterUrl = poster
            }
            val status = detectDubStatus(epTitle, url)

            return newAnimeLoadResponse(epTitle, url, TvType.Anime) {
                this.posterUrl = poster
                episodes = mutableMapOf(status to listOf(ep))
            }
        }

        val title: String = doc.selectFirst(".sheader .data h1, h1")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore("Todos os Episodios")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Anime"

        val rawPoster: String? = doc.selectFirst(".sheader .poster img[itemprop=image], .sheader .poster img")?.attr("src")?.trim()
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
        val poster: String? = rawPoster?.let { fixUrlNull(it) }

        val plot: String? = doc.select("#info .wp-content p, .wp-content p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { null }

        val tags: List<String> = doc.select(".sgeneros a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }

        val audioLabel = doc.select(".sheader .meta-row").text()
        val status = detectDubStatus("$title $audioLabel", url)

        val episodeList: List<Episode> = doc.select("#seasons .se-c").flatMapIndexed { seasonIdx, seasonEl ->
            val seasonNumber = seasonEl.selectFirst(".se-q .se-t")?.text()?.trim()?.toIntOrNull()
                ?: (seasonIdx + 1)

            seasonEl.select(".se-a .episodios article.item.se.episodes").mapIndexed { epIdx, epArticle ->
                val epLink = epArticle.selectFirst("a[href]")
                val epUrl = fixUrl(epLink?.attr("href").orEmpty())
                val epName: String = epArticle.selectFirst(".info h3, h3")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "Episódio ${epIdx + 1}"
                val rawThumb: String? = epArticle.selectFirst(".contentImg")?.attr("data-thumb")?.trim()
                val epThumb: String? = rawThumb?.let { fixUrlNull(it) }
                val epNum = Regex("""(\d+)""").find(epName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (epIdx + 1)

                newEpisode(epUrl) {
                    name = epName
                    season = seasonNumber
                    episode = epNum
                    posterUrl = epThumb ?: poster
                }
            }
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.episodes = mutableMapOf(status to episodeList)
        }
    }

    private fun decodeBloggerToken(encodedSource: String): String? {
        return try {
            val unquoted = java.net.URLDecoder.decode(encodedSource, "UTF-8")
            val cleaned = unquoted.trim()
                .replace('-', '+')
                .replace('_', '/')
            val padLen = (4 - cleaned.length % 4) % 4
            val padded = cleaned + "=".repeat(padLen)
            val decodedBytes = Base64.decode(padded, Base64.DEFAULT)
            val reversed = String(decodedBytes, Charsets.UTF_8).reversed()
            URLEncoder.encode(reversed, "UTF-8")
        } catch (_: Exception) {
            null
        }
    }

    private fun unescapeHtmlAndJson(raw: String): String {
        return raw
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epDoc = app.get(data, headers = headers()).document

        val options = epDoc.select("li.dooplay_player_option")
        val postId = options.firstNotNullOfOrNull { it.attr("data-post").trim().takeIf { p -> p.isNotEmpty() } }
            ?: Regex("""data-post=['"](\d+)['"]""").find(epDoc.html())?.groupValues?.getOrNull(1)
            ?: return false

        val dataTypes = options.map { it.attr("data-type").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf("tv", "movie") }

        val numes = options.map { it.attr("data-nume").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf("1") }

        val streamHeaders = mapOf(
            "User-Agent" to defaultUserAgent,
            "Referer" to "https://youtube.googleapis.com/",
            "Origin" to "https://youtube.googleapis.com"
        )

        var foundAny = false

        for (type in dataTypes) {
            for (nume in numes) {
                val apiUrl = "$mainUrl/wp-json/dooplayer/v2/$postId/$type/$nume"
                val apiBody = app.get(apiUrl, headers = headers(referer = data)).text

                val embedUrl = Regex("""["']embed_url["']\s*:\s*["']([^"']+)["']""")
                    .find(apiBody)?.groupValues?.getOrNull(1)
                    ?.replace("\\/", "/")
                    ?: continue

                val sourceParam = Regex("""[?&]source=([^&"']+)""")
                    .find(embedUrl)?.groupValues?.getOrNull(1)
                    ?: continue

                val realToken = decodeBloggerToken(sourceParam) ?: continue
                val bloggerVideoUrl = "https://www.blogger.com/video.g?token=$realToken"

                val vgHtml = app.get(bloggerVideoUrl, headers = headers(referer = "$mainUrl/")).text
                val cleanHtml = unescapeHtmlAndJson(vgHtml)

                val playbackUrls = Regex("""https?://[a-zA-Z0-9._-]+googlevideo\.com/videoplayback\?[^"'\s<>\\]+""")
                    .findAll(cleanHtml)
                    .map { it.value }
                    .distinct()
                    .toList()

                for (vpUrl in playbackUrls) {
                    val itag = Regex("""[?&]itag=(\d+)""").find(vpUrl)?.groupValues?.getOrNull(1)
                    if (itag != null && itag != "18" && itag != "22") continue

                    val quality = when (itag) {
                        "22" -> Qualities.P720.value
                        "18" -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }

                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "${this.name} ${if (itag == "22") "720p" else if (itag == "18") "360p" else ""}".trim(),
                            url = vpUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = quality
                            this.referer = "https://youtube.googleapis.com/"
                            this.headers = streamHeaders
                        }
                    )
                    foundAny = true
                }
            }
        }

        return foundAny
    }
}
