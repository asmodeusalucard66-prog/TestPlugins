package com.AnRoll

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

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
        "Referer" to mainUrl + "/"
    )

    override val mainPage = mainPageOf(
        mainUrl + "/streamers/page/" to "Animes & Streamers",
        mainUrl + "/episodios/page/" to "Últimos Episódios",
        mainUrl + "/filmes/page/" to "Filmes"
    )

    private fun Element.safeText(cssQuery: String): String {
        val found: Element? = this.selectFirst(cssQuery)
        if (found == null) return ""
        return found.text().trim()
    }

    private fun Element.safeAttr(cssQuery: String, attrName: String): String {
        val found: Element? = this.selectFirst(cssQuery)
        if (found == null) return ""
        return found.attr(attrName).trim()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data + page + "/"
        val doc = app.get(url, headers = defaultHeaders).document
        val items = doc.select("article.item").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = query.trim().replace(" ", "+")
        val url = mainUrl + "/?s=" + encodedQuery
        val doc = app.get(url, headers = defaultHeaders).document
        return doc.select("div.result-item article, article.item").mapNotNull { it.toSearchResult() }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleEl: Element = selectFirst("div.data h3 a, div.title a, h3 a, a[title]") ?: return null
        val primaryTitle: String = titleEl.text().trim()
        val fallbackTitle: String = titleEl.attr("title").trim()
        val title: String = if (primaryTitle.isNotBlank()) primaryTitle else fallbackTitle
        if (title.isBlank()) return null

        val rawHref: String = titleEl.attr("href").trim()
        val href: String = fixUrlNull(rawHref) ?: return null

        val posterEl: Element? = selectFirst("div.poster img, div.thumbnail img, img")
        val poster: String? = if (posterEl != null) {
            val dataSrc: String = posterEl.attr("data-src").trim()
            val src: String = posterEl.attr("src").trim()
            val chosen: String = if (dataSrc.isNotBlank()) dataSrc else src
            if (chosen.isNotBlank()) fixUrlNull(chosen) else null
        } else {
            null
        }
        val isDub: Boolean = title.contains("Dublado", ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
            addDubStatus(isDub, !isDub)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = defaultHeaders).document

        val parentAnimeUrl: String = doc.safeAttr(
            "div.pag_episodes a[href*='/streamers/'], div.pag_episodes a[href*='/animes/'], a.btn-todos",
            "href"
        )
        val targetDoc = if (url.contains("/episodios/") && parentAnimeUrl.isNotBlank()) {
            app.get(fixUrl(parentAnimeUrl), headers = defaultHeaders).document
        } else {
            doc
        }

        val title: String = targetDoc.safeText("div.sheader div.data h1, h1")
        if (title.isBlank()) return null

        val posterEl: Element? = targetDoc.selectFirst("div.sheader div.poster img, meta[property=og:image]")
        val poster: String? = if (posterEl != null) {
            val contentAttr: String = posterEl.attr("content").trim()
            val dataSrcAttr: String = posterEl.attr("data-src").trim()
            val srcAttr: String = posterEl.attr("src").trim()
            val chosen: String = when {
                contentAttr.isNotBlank() -> contentAttr
                dataSrcAttr.isNotBlank() -> dataSrcAttr
                else -> srcAttr
            }
            if (chosen.isNotBlank()) fixUrlNull(chosen) else null
        } else {
            null
        }

        val plotText: String = targetDoc.safeText("div.wp-content p, div#info p")
        val plot: String? = if (plotText.isNotBlank()) plotText else null
        val tags: List<String> = targetDoc.select("div.sgeneros a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }

        val episodes = mutableListOf<Episode>()
        val seenUrls = mutableSetOf<String>()

        targetDoc.select("div#seasons div.se-c, div.se-c").forEach { seasonBlock ->
            val seasonNum: Int = seasonBlock.safeText("span.se-t").toIntOrNull() ?: 1
            seasonBlock.select("ul.episodios li, li").forEach { epEl ->
                val epLink: Element = epEl.selectFirst("a[href*='/episodios/'], div.episodiotitle a, h3 a") ?: return@forEach
                val epHref: String = fixUrlNull(epLink.attr("href").trim()) ?: return@forEach
                if (!seenUrls.add(epHref)) return@forEach

                val epHeading: String = epEl.safeText("h3, div.episodiotitle")
                val epLinkText: String = epLink.text().trim()
                val epName: String = when {
                    epHeading.isNotBlank() -> epHeading
                    epLinkText.isNotBlank() -> epLinkText
                    else -> "Episódio"
                }

                val numerandoText: String = epEl.safeText("div.numerando").substringAfter("-").trim()
                val matchNum: MatchResult? = Regex("""(\d+)""").find(epName)
                val capturedNum: String = matchNum?.groupValues?.getOrNull(1).orEmpty()
                val epNum: Int? = if (numerandoText.isNotBlank()) {
                    numerandoText.toIntOrNull()
                } else {
                    capturedNum.toIntOrNull()
                }

                val epImg: Element? = epEl.selectFirst("img")
                val epThumb: String? = if (epImg != null) {
                    val dSrc: String = epImg.attr("data-src").trim()
                    val sAttr: String = epImg.attr("src").trim()
                    val chosen: String = if (dSrc.isNotBlank()) dSrc else sAttr
                    if (chosen.isNotBlank()) fixUrlNull(chosen) else null
                } else {
                    null
                }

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
                val epHref: String = fixUrlNull(epLink.attr("href").trim()) ?: return@forEach
                if (!seenUrls.add(epHref)) return@forEach
                val rawEpName: String = epLink.text().trim()
                val epName: String = if (rawEpName.isNotBlank()) rawEpName else "Episódio"
                val epNum: Int? = Regex("""(\d+)""").find(epName)?.groupValues?.getOrNull(1)?.toIntOrNull()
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

    private suspend fun extractDirectBlogger(
        realToken: String,
        referer: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val bloggerBase = "https://www.blogger.com"
        val bloggerUrl = bloggerBase + "/video.g?token=" + realToken
        val res = app.get(
            bloggerUrl,
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to referer
            )
        )
        val html = res.text
        val cookieHeader = res.cookies.entries.joinToString("; ") { it.key + "=" + it.value }

        val streamRegex = Regex(""""play_url"\s*:\s*"([^"]+)"[^}]*?"format_id"\s*:\s*(\d+)""")
        val matches = streamRegex.findAll(html).toList()
        if (matches.isEmpty()) return false

        var found = false
        matches.forEach { match ->
            val rawUrl = match.groupValues[1]
                .replace("\\u003d", "=")
                .replace("\\u0026", "&")
                .replace("\\/", "/")
            val fmt = match.groupValues[2].toIntOrNull() ?: 18
            val quality = when (fmt) {
                22 -> Qualities.P720.value
                37 -> Qualities.P1080.value
                18 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            val qLabel = when (fmt) {
                22 -> "720p"
                37 -> "1080p"
                18 -> "360p"
                else -> "SD"
            }

            if (rawUrl.startsWith("http")) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = name + " - " + serverLabel + " (" + qLabel + ")",
                        url = rawUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = bloggerBase + "/"
                        this.quality = quality
                        this.headers = buildMap {
                            put("User-Agent", userAgent)
                            put("Referer", bloggerBase + "/")
                            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
                        }
                    }
                )
                found = true
            }
        }
        return found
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

        val emitted = AtomicBoolean(false)
        playerOptions.amap { option ->
            val post = option.attr("data-post").trim()
            val nume = option.attr("data-nume").trim()
            val type = option.attr("data-type").trim().ifBlank { "tv" }
            val rawServerLabel = option.safeText("span.title")
            val serverLabel = if (rawServerLabel.isNotBlank()) rawServerLabel else ("Fonte " + nume)

            if (post.isBlank() || nume.isBlank() || nume.equals("trailer", ignoreCase = true)) return@amap

            val apiUrl = mainUrl + "/wp-json/dooplayer/v2/" + post + "/" + type + "/" + nume
            val rawApiText = app.get(
                apiUrl,
                headers = epHeaders + ("X-Requested-With" to "XMLHttpRequest")
            ).text

            val jsonRes = parseCleanJson(rawApiText, DooPlayerResponse::class.java)
            val embedUrl = fixUrlNull(jsonRes?.embedUrl?.trim()) ?: return@amap

            if (embedUrl.contains("anroll.cc/player")) {
                val sourceToken = Regex("""[?&]source=([^&]+)""")
                    .find(embedUrl)?.groupValues?.getOrNull(1)
                    ?.let { URLDecoder.decode(it, "UTF-8") }

                if (!sourceToken.isNullOrBlank()) {
                    val playerPage = app.get(embedUrl, headers = epHeaders)
                    val sessionCookies = playerPage.cookies

                    val ajaxHeaders = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to embedUrl,
                        "Origin" to mainUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    )

                    val rawAjaxText = app.post(
                        mainUrl + "/wp-admin/admin-ajax.php",
                        headers = ajaxHeaders,
                        cookies = sessionCookies,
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
                                    name = name + " - " + serverLabel + " (" + q + "p)",
                                    url = video.src!!,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = mainUrl + "/"
                                    this.quality = q
                                    this.headers = mapOf(
                                        "User-Agent" to userAgent,
                                        "Referer" to mainUrl + "/"
                                    )
                                }
                            )
                            emitted.set(true)
                        }
                        return@amap
                    }

                    val decodedSuccess = runCatching {
                        val b64 = sourceToken.replace(" ", "+")
                        val decoded = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                        val realToken = decoded.reversed()
                        extractDirectBlogger(realToken, embedUrl, serverLabel, callback)
                    }.getOrDefault(false)

                    if (decodedSuccess) {
                        emitted.set(true)
                    }
                }
            } else {
                if (loadExtractor(embedUrl, data, subtitleCallback, callback)) {
                    emitted.set(true)
                }
            }
        }

        return emitted.get()
    }
}
