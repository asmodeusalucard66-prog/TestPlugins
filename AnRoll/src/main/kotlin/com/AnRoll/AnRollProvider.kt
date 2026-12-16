package com.AnRoll

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLDecoder

class AnRollProvider : MainAPI() {
    override var mainUrl = "https://anroll.cc"
    override var name = "AnRoll"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to userAgent,
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/streamers/page/" to "Animes & Streamers",
        "$mainUrl/episodios/page/" to "Últimos Episódios",
        "$mainUrl/filmes/page/" to "Filmes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data + page + "/"
        val doc = app.get(url, headers = defaultHeaders).document
        val items = doc.select("article.item").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = query.trim().replace(" ", "+")
        val url = "$mainUrl/?s=$encodedQuery"
        val doc = app.get(url, headers = defaultHeaders).document
        return doc.select("div.result-item article, article.item").mapNotNull { it.toSearchResult() }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleEl = selectFirst("div.data h3 a, div.title a, h3 a, a[title]") ?: return null
        val title = titleEl.text().trim().ifBlank { titleEl.attr("title").trim() }
        val href = fixUrlNull(titleEl.attr("href")) ?: return null
        val posterEl = selectFirst("div.poster img, div.thumbnail img, img")
        val rawPoster: String? = posterEl?.let { el ->
            el.attr("data-src")
                .ifBlank { el.attr("src") }
                .ifBlank { null }
        }
        val poster = rawPoster?.let { fixUrlNull(it) }
        val isDub = title.contains("Dublado", ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
            addDubStatus(isDub, !isDub)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = defaultHeaders).document

        val parentAnimeUrl = doc.selectFirst(
            "div.pag_episodes a[href*='/streamers/'], div.pag_episodes a[href*='/animes/'], a.btn-todos"
        )?.attr("href")
        val targetDoc = if (url.contains("/episodios/") && !parentAnimeUrl.isNullOrBlank()) {
            app.get(fixUrl(parentAnimeUrl), headers = defaultHeaders).document
        } else {
            doc
        }

        val title = targetDoc.selectFirst("div.sheader div.data h1, h1")?.text()?.trim() ?: return null
        val posterEl = targetDoc.selectFirst("div.sheader div.poster img, meta[property=og:image]")
        val rawPoster: String? = posterEl?.let { el ->
            el.attr("content")
                .ifBlank { el.attr("data-src") }
                .ifBlank { el.attr("src") }
                .ifBlank { null }
        }
        val poster = rawPoster?.let { fixUrlNull(it) }
        val plot = targetDoc.selectFirst("div.wp-content p, div#info p")?.text()?.trim()
        val tags = targetDoc.select("div.sgeneros a").map { it.text().trim() }

        val episodes = mutableListOf<Episode>()
        val seenUrls = mutableSetOf<String>()

        targetDoc.select("div#seasons div.se-c, div.se-c").forEach { seasonBlock ->
            val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li, li").forEach { epEl ->
                val epLink = epEl.selectFirst("a[href*='/episodios/'], div.episodiotitle a, h3 a") ?: return@forEach
                val epHref = fixUrlNull(epLink.attr("href")) ?: return@forEach
                if (!seenUrls.add(epHref)) return@forEach

                val epName = epEl.selectFirst("h3, div.episodiotitle")?.text()?.trim()
                    ?.ifBlank { epLink.text().trim() } ?: epLink.text().trim()
                val epNumText = epEl.selectFirst("div.numerando")?.text()?.substringAfter("-")?.trim()
                    ?: Regex("""(\d+)""").find(epName)?.groupValues?.get(1)
                val epNum = epNumText?.toIntOrNull()
                val epThumb = fixUrlNull(
                    epEl.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                )

                episodes.add(
                    newEpisode(epHref) {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epNum
                        this.posterUrl = epThumb
                    }
                )
            }
        }

        if (episodes.isEmpty()) {
            targetDoc.select("a[href*='/episodios/']").forEach { epLink ->
                val epHref = fixUrlNull(epLink.attr("href")) ?: return@forEach
                if (!seenUrls.add(epHref)) return@forEach
                val epName = epLink.text().trim().ifBlank { "Episódio" }
                val epNum = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()
                episodes.add(
                    newEpisode(epHref) {
                        this.name = epName
                        this.season = 1
                        this.episode = epNum
                    }
                )
            }
        }

        if (episodes.isEmpty() && url.contains("/episodios/")) {
            episodes.add(
                newEpisode(url) {
                    this.name = title
                    this.episode = 1
                }
            )
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    data class DooPlayerResponse(
        @JsonProperty("embed_url") val embedUrl: String? = null,
        @JsonProperty("type") val type: Any? = null
    )

    data class BloggerAjaxResponse(
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("play") val play: List<BloggerVideoSource>? = null
    )

    data class BloggerVideoSource(
        @JsonProperty("src") val src: String? = null,
        @JsonProperty("size") val size: Int? = null
    )

    private fun <T> parseCleanJson(raw: String, clazz: Class<T>): T? {
        val idx = raw.indexOf('{')
        if (idx == -1) return null
        val clean = raw.substring(idx)
        return runCatching { mapper.readValue(clean, clazz) }.getOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epHeaders = defaultHeaders + ("Referer" to data)
        val doc = app.get(data, headers = epHeaders).document

        val playerOptions = doc.select("li.dooplay_player_option")
        if (playerOptions.isEmpty()) return false

        var emitted = false
        playerOptions.amap { option ->
            val post = option.attr("data-post")
            val nume = option.attr("data-nume")
            val type = option.attr("data-type").ifBlank { "tv" }
            val serverLabel = option.selectFirst("span.title")?.text()?.trim() ?: ("Fonte " + nume)

            if (post.isBlank() || nume.isBlank() || nume.equals("trailer", ignoreCase = true)) return@amap

            val apiUrl = "$mainUrl/wp-json/dooplayer/v2/$post/$type/$nume"
            val rawApiText = app.get(
                apiUrl,
                headers = epHeaders + ("X-Requested-With" to "XMLHttpRequest")
            ).text

            val jsonRes = parseCleanJson(rawApiText, DooPlayerResponse::class.java)
            val embedUrl = fixUrlNull(jsonRes?.embedUrl?.trim()) ?: return@amap

            if (embedUrl.contains("anroll.cc/player")) {
                val sourceToken = Regex("""[?&]source=([^&]+)""")
                    .find(embedUrl)?.groupValues?.get(1)
                    ?.let { URLDecoder.decode(it, "UTF-8") }

                if (!sourceToken.isNullOrBlank()) {
                    val ajaxHeaders = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to embedUrl,
                        "Origin" to mainUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    )

                    val rawAjaxText = app.post(
                        "$mainUrl/wp-admin/admin-ajax.php",
                        headers = ajaxHeaders,
                        data = mapOf(
                            "action" to "decode_blogger_video",
                            "token" to sourceToken
                        )
                    ).text

                    val bloggerRes = parseCleanJson(rawAjaxText, BloggerAjaxResponse::class.java)
                    val sources = bloggerRes?.play.orEmpty().filter { !it.src.isNullOrBlank() }

                    if (sources.isNotEmpty()) {
                        sources.forEach { video ->
                            val q = video.size ?: Qualities.Unknown.value
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = "$name - $serverLabel (${q}p)",
                                    url = video.src!!,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.quality = q
                                    this.headers = mapOf(
                                        "User-Agent" to userAgent,
                                        "Referer" to "$mainUrl/"
                                    )
                                }
                            )
                            emitted = true
                        }
                        return@amap
                    }

                    runCatching {
                        val b64 = sourceToken.replace(" ", "+")
                        val decoded = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                        val realToken = decoded.reversed()
                        val bloggerHost = "https://blogger.com"
                        val bloggerIframe = "$bloggerHost/video.g?token=$realToken"
                        if (loadExtractor(bloggerIframe, embedUrl, subtitleCallback, callback)) {
                            emitted = true
                        }
                    }
                }
            } else {
                if (loadExtractor(embedUrl, data, subtitleCallback, callback)) {
                    emitted = true
                }
            }
        }

        return emitted
    }
}
