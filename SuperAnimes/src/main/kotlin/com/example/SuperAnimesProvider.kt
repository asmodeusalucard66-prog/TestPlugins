package com.example

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newExtractorLink
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import java.net.URLDecoder
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

class GashitaProvider : MainAPI() {
    override var mainUrl = "https://www.gashita.info"
    override var name = "Gashita"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    private val defaultHeaders = mapOf(
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/anime" to "Animes",
        "$mainUrl/animes-dublado" to "Animes Dublados",
        "$mainUrl/donghua" to "DongHuas",
        "$mainUrl/tokusatsu" to "Tokusatsus"
    )

    private fun cleanText(raw: String): String {
        val unescaped = Parser.unescapeEntities(raw, false).trim()
        if (unescaped.isEmpty()) return ""
        val fixedUtf8 = if (
            unescaped.contains("Ã") ||
            unescaped.contains("Â") ||
            unescaped.contains("â")
        ) {
            runCatching {
                String(unescaped.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
            }.getOrDefault(unescaped)
        } else {
            unescaped
        }
        return Parser.unescapeEntities(fixedUtf8, false).trim()
    }

    private fun cleanTitle(rawTitle: String): String {
        val cleaned = cleanText(rawTitle)
        return cleaned
            .replace(Regex("""\s*-\s*Dublado\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { cleaned }
    }

    private fun isDubbed(url: String, title: String): Boolean {
        return url.contains("/animes-dublado/", ignoreCase = true) ||
            url.contains("/anime-dublado/", ignoreCase = true) ||
            title.contains("- Dublado", ignoreCase = true)
    }

    private fun parseAnimeCard(item: Element): SearchResponse? {
        val nameLink = item.selectFirst(".ani_loop_item_infos a.ani_loop_item_infos_nome")
            ?: item.selectFirst(".ani_loop_item_img a[href]")
            ?: return null

        val href = fixUrlNull(nameLink.attr("href")) ?: return null
        val rawTitle = nameLink.text().trim().ifEmpty {
            item.selectFirst(".ani_loop_item_img img")?.attr("title")?.trim().orEmpty()
        }
        if (rawTitle.isEmpty()) return null

        val posterUrl = fixUrlNull(
            item.selectFirst(".ani_loop_item_img img")?.attr("src")
        )
        val dub = isDubbed(href, rawTitle)
        val title = cleanTitle(rawTitle)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(dubbed = dub, subbed = !dub)
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ) = run {
        val targetUrl = if (page <= 1) {
            request.data
        } else {
            "${request.data.trimEnd('/')}/page/$page"
        }

        val doc = app.get(targetUrl, headers = defaultHeaders).document
        val items = doc.select(".lista_de_animes .ani_loop_item").mapNotNull { parseAnimeCard(it) }
        val hasNext = doc.selectFirst(".mContainer_pagination a.next, .mContainer_pagination a[href*='/page/${page + 1}']") != null

        newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = query.trim().replace(" ", "+")
        val url = "$mainUrl/busca?s=$encodedQuery&submit=Buscar"
        val doc = app.get(url, headers = defaultHeaders).document

        return doc.select(".lista_de_animes .ani_loop_item").mapNotNull { parseAnimeCard(it) }
    }

    private fun extractEpisodeNumber(title: String, viewsText: String, href: String): Int? {
        Regex("""\bep(?:is[oó]dio)?\s*0*(\d+)""", RegexOption.IGNORE_CASE)
            .find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }

        Regex("""\bEP\s*0*(\d+)""", RegexOption.IGNORE_CASE)
            .find(viewsText)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }

        return Regex("""/video/(\d+)""").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private suspend fun parseEpisodesFromDoc(
        docUrl: String,
        visited: MutableSet<String>,
        out: MutableList<Episode>
    ) {
        if (!visited.add(docUrl)) return

        val doc = app.get(docUrl, headers = defaultHeaders).document
        val items = doc.select(".animepag_episodios_container .animepag_episodios_item")

        for (item in items) {
            val linkEl = item.selectFirst("a[href*='/video/']") ?: continue
            val epUrl = fixUrlNull(linkEl.attr("href")) ?: continue
            val epTitleRaw = linkEl.attr("title").trim().ifEmpty {
                item.selectFirst(".animepag_episodios_item_nome")?.text()?.trim().orEmpty()
            }
            val viewsText = item.selectFirst(".animepag_episodios_item_views")?.text()?.trim().orEmpty()
            val thumb = fixUrlNull(item.selectFirst("img")?.attr("src"))
                ?: fixUrl(
                    Regex("""/video/(\d+)""").find(epUrl)?.groupValues?.getOrNull(1)
                        ?.let { "/media/videos/tmb/$it/1.jpg" }
                        ?: "/img/thumb-off.jpg"
                )

            val epNum = extractEpisodeNumber(epTitleRaw, viewsText, epUrl)
            val epName = cleanText(epTitleRaw).ifEmpty {
                if (epNum != null) "Episódio $epNum" else "Episódio"
            }

            out.add(
                newEpisode(epUrl) {
                    this.name = epName
                    this.episode = epNum
                    this.posterUrl = thumb
                }
            )
        }

        val nextPages = doc.select(".mContainer_pagination a[href]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filter { it.contains("/page/") && it !in visited }

        for (nextUrl in nextPages) {
            parseEpisodesFromDoc(nextUrl, visited, out)
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = fixUrl(url)
        val doc = app.get(cleanUrl, headers = defaultHeaders).document

        val rawTitle = doc.selectFirst(".anime_container_titulo")?.text()?.trim()
            ?: doc.selectFirst("h1, h2")?.text()?.trim()
            ?: name

        val posterUrl = fixUrlNull(
            doc.selectFirst(".anime_img img")?.attr("src")
        )

        val plot = doc.selectFirst(".sinopse_container_content")?.html()?.let { cleanText(it) }
            ?.ifEmpty { null }

        val infoText = cleanText(doc.select(".anime_info").text())
        val genres = doc.select(".anime_info a[href*='/genero']")
            .map { cleanText(it.text()) }
            .filter { it.isNotEmpty() }
            .distinct()

        val episodes = mutableListOf<Episode>()
        parseEpisodesFromDoc(cleanUrl, mutableSetOf(), episodes)

        val distinctEpisodes = episodes.distinctBy { it.data }

        val dub = isDubbed(cleanUrl, rawTitle)
        val title = cleanTitle(rawTitle)

        return newAnimeLoadResponse(title, cleanUrl, TvType.Anime) {
            this.posterUrl = posterUrl
            this.plot = plot
            this.tags = genres
            showStatus = if (infoText.contains("Completo", ignoreCase = true) ||
                infoText.contains("Finalizado", ignoreCase = true)
            ) {
                ShowStatus.Completed
            } else {
                ShowStatus.Ongoing
            }
            addEpisodes(
                if (dub) DubStatus.Dubbed else DubStatus.Subbed,
                distinctEpisodes
            )
        }
    }

    private fun extractUrlQueryParam(fullUrl: String, paramName: String): String? {
        val queryPart = fullUrl.substringAfter("?", "").substringBefore("#")
        if (queryPart.isEmpty()) return null
        for (pair in queryPart.split("&")) {
            val idx = pair.indexOf("=")
            if (idx <= 0) continue
            val key = pair.substring(0, idx)
            if (key.equals(paramName, ignoreCase = true)) {
                val rawVal = pair.substring(idx + 1)
                val decoded = runCatching {
                    URLDecoder.decode(rawVal, Charsets.UTF_8.name())
                }.getOrDefault(rawVal)
                return fixUrlNull(decoded.trim())
            }
        }
        return null
    }

    private fun extractVideosFromPlayerHtml(html: String): List<String> {
        val found = linkedSetOf<String>()

        Regex("""\bvar\s+vid\s*=\s*["']([^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { fixUrlNull(it.groupValues[1].replace("\\/", "/")) }
            .forEach { found.add(it) }

        Regex("""\bfile\s*:\s*["']([^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { fixUrlNull(it.groupValues[1].replace("\\/", "/")) }
            .forEach { found.add(it) }

        Regex("""https?://[^\s"'<>\\()]+(?:\.m3u8|\.mp4)[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { fixUrlNull(it.value.replace("\\/", "/")) }
            .forEach { found.add(it) }

        return found.toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epUrl = fixUrl(data)
        val epResponse = app.get(epUrl, headers = defaultHeaders)
        val epDoc = epResponse.document
        val epHtml = epResponse.text.replace("\\/", "/").replace("&amp;", "&")

        val playerUrls = linkedSetOf<String>()
        epDoc.select("iframe[src], iframe[data-src], a[href*='playerricas.php']").forEach { el ->
            val src = el.attr("src").ifEmpty { el.attr("data-src") }.ifEmpty { el.attr("href") }
            fixUrlNull(src)?.let { resolved ->
                if (resolved.contains("playerricas.php", ignoreCase = true) || el.tagName() == "iframe") {
                    playerUrls.add(resolved)
                }
            }
        }

        Regex("""https?://[^\s"'<>\\()]*playerricas\.php[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(epHtml)
            .mapNotNull { fixUrlNull(it.value) }
            .forEach { playerUrls.add(it) }

        // Mapa de streamUrl -> Pair(playerReferer, qualityHintSource)
        val resolvedStreams = linkedMapOf<String, Pair<String, String>>()

        for (playerUrl in playerUrls) {
            val fromParam = extractUrlQueryParam(playerUrl, "url")
            if (!fromParam.isNullOrBlank()) {
                resolvedStreams.putIfAbsent(fromParam, playerUrl to playerUrl)
                continue
            }

            val playerResp = runCatching {
                app.get(playerUrl, headers = mapOf("Referer" to epUrl))
            }.getOrNull() ?: continue

            extractVideosFromPlayerHtml(playerResp.text).forEach { mediaUrl ->
                resolvedStreams.putIfAbsent(mediaUrl, playerUrl to playerUrl)
            }
        }

        if (resolvedStreams.isEmpty()) {
            extractVideosFromPlayerHtml(epHtml).forEach { mediaUrl ->
                resolvedStreams.putIfAbsent(mediaUrl, epUrl to mediaUrl)
            }
        }

        var emitted = false
        for ((mediaUrl, meta) in resolvedStreams) {
            if (mediaUrl.contains("gashita.info/media/videos/tmb/", ignoreCase = true)) continue
            if (mediaUrl.contains("gashita.info/img/", ignoreCase = true)) continue

            val (refererHeader, hint) = meta
            val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
            val (qualityValue, qualityLabel) = when {
                hint.contains("apphd", ignoreCase = true) -> Qualities.P1080.value to "FULLHD"
                hint.contains("aphd", ignoreCase = true) -> Qualities.P720.value to "HD"
                hint.contains("appsd", ignoreCase = true) -> Qualities.P480.value to "SD"
                else -> Qualities.Unknown.value to if (isHls) "HLS" else "MP4"
            }

            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} $qualityLabel",
                    url = mediaUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = refererHeader
                    this.quality = qualityValue
                    this.headers = mapOf(
                        "Referer" to refererHeader,
                        "Origin" to mainUrl
                    )
                }
            )
            emitted = true
        }

        return emitted
    }
}
