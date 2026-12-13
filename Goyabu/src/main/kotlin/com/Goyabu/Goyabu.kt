package com.Goyabu

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Goyabu(override var mainUrl: String = "https://goyabu.io") : MainAPI() {
    override var name = "Goyabu"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val cfKiller = CloudflareKiller()

    private fun headersFor(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "Referer" to referer
    )

    override val mainPage = mainPageOf(
        "$mainUrl/genero/dublado/page/" to "Animes Dublados",
        "$mainUrl/genero/legendado/page/" to "Animes Legendados",
        "$mainUrl/lancamentos/page/" to "Lançamentos"
    )

    private fun isValidAnimeUrl(href: String): Boolean {
        val clean = href.substringBefore("?").substringBefore("#").trimEnd(&#x27;/&#x27;)
        return clean.contains("/anime/") && !clean.endsWith("/anime")
    }

    private fun extractPoster(root: Element): String? {
        root.selectFirst(".coverImg")?.attr("style")?.let { style ->
            Regex("""url\([&#x27;"]?([^&#x27;"()]+)[&#x27;"]?\)""")
                .find(style)?.groupValues?.getOrNull(1)
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?.let { return fixUrl(it) }
        }
        root.selectFirst("[data-thumb]")?.attr("data-thumb")
            ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?.let { return fixUrl(it) }

        val imgEl = root.selectFirst("img.cover, .streamer-poster img, img")
        val chosen = listOf(
            imgEl?.attr("data-src").orEmpty(),
            imgEl?.attr("data-lazy-src").orEmpty(),
            imgEl?.attr("src").orEmpty()
        ).firstOrNull { it.isNotBlank() && !it.startsWith("data:") }.orEmpty()

        return if (chosen.isNotBlank()) fixUrl(chosen) else null
    }

    private fun parseSearchCard(el: Element): SearchResponse? {
        val linkEl = if (el.tagName() == "a" && isValidAnimeUrl(el.attr("href"))) {
            el
        } else {
            el.select("a[href*=&#x27;/anime/&#x27;]").firstOrNull { isValidAnimeUrl(it.attr("href")) }
                ?: el.selectFirst("a[href]") ?: return null
        }

        val rawHref = linkEl.attr("href")
        if (rawHref.isBlank()) return null
        val href = fixUrl(rawHref)
        if (!isValidAnimeUrl(href)) return null

        val container = if (el.tagName() == "a") el.parent() ?: el else el
        val rawTitle = container.selectFirst("h2, h3, h4, .title, .hidden-text, .headTitle, .entry-title")?.text()
            ?.ifBlank { null }
            ?: linkEl.attr("title").ifBlank { null }
            ?: linkEl.selectFirst("img")?.attr("alt")?.ifBlank { null }
            ?: linkEl.text()

        val title = rawTitle.trim()
        if (title.isBlank()) return null

        val poster = extractPoster(container) ?: extractPoster(linkEl)
        val isDub = container.selectFirst(".audio-box.dublado, .dublado") != null ||
            container.text().contains("Dublado", ignoreCase = true) ||
            title.contains("Dublado", ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            if (poster != null) this.posterUrl = poster
            addDubStatus(dubExist = isDub, subExist = !isDub)
        }
    }

    private fun collectCards(doc: Document): List<SearchResponse> {
        val primary = doc.select("article, .boxAN, .anime-card, .item, .post, .box_anime, .anime-item")
            .mapNotNull { el -> parseSearchCard(el) }
            .distinctBy { it.url }
        if (primary.isNotEmpty()) return primary

        return doc.select("a[href*=&#x27;/anime/&#x27;]")
            .filter { isValidAnimeUrl(it.attr("href")) }
            .mapNotNull { a -> parseSearchCard(a) }
            .distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val doc = app.get(
            url = url,
            headers = headersFor("$mainUrl/"),
            interceptor = cfKiller
        ).document
        return newHomePageResponse(request.name, collectCards(doc))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get(
            url = "$mainUrl/?s=$encoded",
            headers = headersFor("$mainUrl/"),
            interceptor = cfKiller
        ).document
        return collectCards(doc)
    }

    private fun extractArrayContent(scriptContent: String, arrayName: String): String {
        val match = Regex("""\b$arrayName\s*=\s*\[""").find(scriptContent) ?: return ""
        val contentStart = match.range.last + 1
        var depth = 1
        var inString = false
        var escapeNext = false
        var i = contentStart
        while (i < scriptContent.length) {
            val c = scriptContent[i]
            when {
                escapeNext -> escapeNext = false
                c == &#x27;\\&#x27; -> escapeNext = true
                c == &#x27;"&#x27; -> inString = !inString
                !inString && c == &#x27;[&#x27; -> depth++
                !inString && c == &#x27;]&#x27; -> {
                    depth--
                    if (depth == 0) return scriptContent.substring(contentStart, i)
                }
            }
            i++
        }
        return ""
    }

    private fun extractJsonObjects(jsonArray: String): List<String> {
        val objects = mutableListOf<String>()
        var depth = 0
        var current = StringBuilder()
        var inString = false
        var escapeNext = false
        for (c in jsonArray) {
            when {
                escapeNext -> {
                    current.append(c)
                    escapeNext = false
                }
                c == &#x27;\\&#x27; -> {
                    current.append(c)
                    escapeNext = true
                }
                c == &#x27;"&#x27; -> {
                    current.append(c)
                    inString = !inString
                }
                !inString && c == &#x27;{&#x27; -> {
                    if (depth == 0) current = StringBuilder("{") else current.append(c)
                    depth++
                }
                !inString && c == &#x27;}&#x27; -> {
                    depth--
                    current.append(c)
                    if (depth == 0) objects.add(current.toString())
                }
                else -> if (depth > 0) current.append(c)
            }
        }
        return objects
    }

    private fun extractJsonValue(json: String, vararg keys: String): String? {
        for (key in keys) {
            Regex(""""$key"\s*:\s*"([^"]*)"""")
                .find(json)?.groupValues?.getOrNull(1)?.let { return it }
            Regex(""""$key"\s*:\s*(\d+)""")
                .find(json)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    private fun extractEpisodesFromAllEpisodes(doc: Document): List<Episode> {
        val episodes = mutableListOf<Episode>()
        for (script in doc.select("script")) {
            val content = script.html()
            if (!content.contains("allEpisodes")) continue
            val arrayContent = extractArrayContent(content, "allEpisodes")
            if (arrayContent.isBlank()) continue
            extractJsonObjects(arrayContent).forEachIndexed { idx, obj ->
                val epNum = extractJsonValue(obj, "episodio", "episode", "number")
                    ?.toIntOrNull() ?: (idx + 1)
                val rawId = extractJsonValue(obj, "id", "url", "link").orEmpty()
                val epUrl = when {
                    rawId.matches(Regex("""^\d+$""")) -> "$mainUrl/$rawId"
                    rawId.startsWith("http") -> rawId
                    rawId.startsWith("/") -> "$mainUrl$rawId"
                    rawId.isNotBlank() -> fixUrl(rawId)
                    else -> return@forEachIndexed
                }
                val epTitle = extractJsonValue(obj, "episode_name", "title", "name")
                    ?.takeIf { it.isNotBlank() } ?: "Episódio $epNum"
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epTitle
                        this.episode = epNum
                        this.season = 1
                    }
                )
            }
            if (episodes.isNotEmpty()) return episodes
        }
        return episodes
    }

    private fun extractEpisodesFromDom(root: Element, pageUrl: String): List<Episode> {
        val scoped = root.select(".boxEP a[href], #episodios-player a[href], .episodes-list a[href], .episodios a[href]")
        val anchors = if (scoped.isNotEmpty()) scoped else root.select("a[href]")
        return anchors.mapIndexedNotNull { index, a ->
            val rawEpUrl = a.attr("href")
            if (rawEpUrl.isBlank()) return@mapIndexedNotNull null
            val epUrl = fixUrl(rawEpUrl)
            if (epUrl.isBlank() || epUrl == pageUrl || epUrl.contains("/anime/")) {
                return@mapIndexedNotNull null
            }
            val isEpLink = Regex("""/\d+/?$""").containsMatchIn(epUrl) || epUrl.contains("/episodio", ignoreCase = true)
            if (!isEpLink) return@mapIndexedNotNull null
            val epNum = a.selectFirst(".ep-num")?.text()?.trim()?.toIntOrNull()
                ?: Regex("""Epis[oó]dio\s*(\d+)""", RegexOption.IGNORE_CASE)
                    .find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""(\d+)""").find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: (index + 1)
            newEpisode(epUrl) {
                this.name = "Episódio $epNum"
                this.episode = epNum
                this.season = 1
            }
        }
    }

    private fun extractAnimeId(doc: Document): String? {
        val htmlText = doc.html()
        return Regex("""animePostId\s*=\s*(\d+)""").find(htmlText)?.groupValues?.getOrNull(1)
            ?: Regex("""anime_id["&#x27;]?\s*[:=]\s*["&#x27;]?(\d+)""").find(htmlText)?.groupValues?.getOrNull(1)
            ?: Regex("""[?&]p=(\d+)""").find(
                doc.selectFirst("link[rel=&#x27;shortlink&#x27;]")?.attr("href").orEmpty()
            )?.groupValues?.getOrNull(1)
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(
            url = fixedUrl,
            headers = headersFor("$mainUrl/"),
            interceptor = cfKiller
        ).document

        val rawTitle = doc.selectFirst("h1.text-hidden, h1, .headTitle, .title-post")?.text().orEmpty()
        val title = rawTitle.trim().ifBlank { "Anime" }
        val ogImg = doc.selectFirst("meta[property=&#x27;og:image&#x27;]")?.attr("content").orEmpty()
        val poster = ogImg.takeIf { it.isNotBlank() }?.let { fixUrl(it) } ?: extractPoster(doc)

        val rawPlot = doc.selectFirst(".streamer-sinopse .sinopse-full, .streamer-sinopse .sinopse-short")
            ?.text()?.ifBlank { null }
            ?: doc.selectFirst("meta[name=&#x27;description&#x27;]")?.attr("content")
            ?: doc.selectFirst(".streamer-sinopse, .sinopse, .wp-content p")?.text()
        val plot = rawPlot?.trim()

        val tags = doc.select(".streamer-categories a, a[href*=&#x27;/generos/&#x27;], a[href*=&#x27;/genero/&#x27;]")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val episodes = mutableListOf<Episode>()
        episodes.addAll(extractEpisodesFromAllEpisodes(doc))

        if (episodes.isEmpty()) {
            val animeId = extractAnimeId(doc)
            if (!animeId.isNullOrBlank()) {
                val ajaxDoc = try {
                    app.get(
                        url = "$mainUrl/wp-admin/admin-ajax.php?action=get_anime_episodes&anime_id=$animeId",
                        headers = headersFor(fixedUrl),
                        interceptor = cfKiller
                    ).document
                } catch (_: Exception) {
                    null
                }
                if (ajaxDoc != null) {
                    episodes.addAll(extractEpisodesFromDom(ajaxDoc, fixedUrl))
                }
            }
        }

        if (episodes.isEmpty()) {
            episodes.addAll(extractEpisodesFromDom(doc, fixedUrl))
        }

        val finalEpisodes = episodes
            .distinctBy { it.data }
            .sortedBy { it.episode }

        val badgeText = doc.select(".audio-box, .dub, .audio, .tag, .badge, .info, h1").text()
        val dubStatus = if (
            title.contains("Dublado", ignoreCase = true) ||
            badgeText.contains("Dublado", ignoreCase = true)
        ) {
            DubStatus.Dubbed
        } else {
            DubStatus.Subbed
        }

        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
            if (poster != null) this.posterUrl = poster
            this.plot = plot
            if (tags.isNotEmpty()) this.tags = tags
            addEpisodes(dubStatus, finalEpisodes)
        }
    }

    private fun decryptBloggerUrl(encrypted: String): String? {
        val clean = encrypted.trim()
        if (clean.isBlank()) return null
        return try {
            val decoded = String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
            decoded.reversed().takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolvePlayerUrl(episodeUrl: String): String? {
        val response = try {
            app.get(
                url = episodeUrl,
                headers = headersFor("$mainUrl/"),
                interceptor = cfKiller
            )
        } catch (_: Exception) {
            return null
        }

        val pageHtml = response.text
        val doc = response.document
        val bloggerHost = "https://www.blogger.com"
        val bloggerPath = "/video.g?token="

        Regex("""https?://(?:www\.)?blogger\.com/video\.g\?token=[A-Za-z0-9_\-\.]+""")
            .find(pageHtml)?.value?.let { return it.replace("&amp;", "&") }

        val tokenMatch = Regex("""blogger_token["&#x27;]?\s*[:=]\s*["&#x27;]([A-Za-z0-9_\-\.]+)["&#x27;]""")
            .find(pageHtml)?.groupValues?.getOrNull(1)
        if (!tokenMatch.isNullOrBlank()) {
            return "$bloggerHost$bloggerPath$tokenMatch"
        }

        val encrypted = doc.selectFirst("[data-blogger-url-encrypted]")
            ?.attr("data-blogger-url-encrypted")
            .orEmpty()
        decryptBloggerUrl(encrypted)?.let { return it }

        return doc.select("iframe[src]")
            .map { it.attr("abs:src").ifBlank { it.attr("src") } }
            .firstOrNull {
                it.isNotBlank() &&
                    !it.contains("google") &&
                    !it.contains("facebook") &&
                    !it.contains("crwdcntrl")
            }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = fixUrl(data)
        val playerPayload = resolvePlayerUrl(episodeUrl) ?: return false
        return GoyabuExtractor.extractFromPlayer(
            playerUrlOrJson = playerPayload,
            episodeUrl = episodeUrl,
            sourceName = name,
            labelPrefix = name,
            callback = callback
        )
    }
}
