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
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import java.net.URLDecoder
import org.jsoup.Jsoup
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

    private val cfInterceptor by lazy { CloudflareKiller() }

    private val defaultUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to defaultUserAgent,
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
            unescaped.contains("Ã") || unescaped.contains("Â") || unescaped.contains("â")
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

    private fun extractVideoIdFromElement(el: Element?, href: String = ""): String? {
        val rawHtml = el?.outerHtml().orEmpty()
        Regex("""/media/videos/tmb/(\d+)""", RegexOption.IGNORE_CASE)
            .find(rawHtml)?.groupValues?.getOrNull(1)?.let { return it }
        Regex("""/video/(\d+)""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    private fun resolveThumbUrl(imgEl: Element?, fallbackVideoId: String? = null): String? {
        val candidate = listOfNotNull(
            imgEl?.attr("data-original"),
            imgEl?.attr("data-src"),
            imgEl?.attr("data-lazy-src"),
            imgEl?.attr("srcset")?.substringBefore(",")?.trim()?.substringBefore(" "),
            imgEl?.attr("src")
        ).firstOrNull { raw ->
            val clean = raw.trim()
            clean.isNotEmpty() &&
                !clean.startsWith("data:", ignoreCase = true) &&
                !clean.contains("thumb-off", ignoreCase = true) &&
                !clean.contains("loading", ignoreCase = true) &&
                !clean.contains("blank", ignoreCase = true) &&
                !clean.contains("gashita.info/media/videos/tmb/", ignoreCase = true)
        }

        val resolved = fixUrlNull(candidate)?.replace("http://", "https://")
        if (!resolved.isNullOrBlank()) return resolved

        return fallbackVideoId?.let { "https://cdn.rangocc.xyz/media/videos/tmb/$it/default.jpg" }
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
        val imgEl = item.selectFirst(".ani_loop_item_img img")
        val vidId = extractVideoIdFromElement(item, href)
        val posterUrl = resolveThumbUrl(imgEl, vidId)
        val dub = isDubbed(href, rawTitle)
        val title = cleanTitle(rawTitle)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(dubExist = dub, subExist = !dub)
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
        val doc = app.get(targetUrl, headers = defaultHeaders, interceptor = cfInterceptor).document
        val items = doc.select(".lista_de_animes .ani_loop_item").mapNotNull { parseAnimeCard(it) }
        val hasNext = doc.selectFirst(
            ".mContainer_pagination a.next, .mContainer_pagination a[href*='/page/${page + 1}']"
        ) != null
        newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = query.trim().replace(" ", "+")
        val url = "$mainUrl/busca?s=$encodedQuery&submit=Buscar"
        val doc = app.get(url, headers = defaultHeaders, interceptor = cfInterceptor).document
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
        val doc = app.get(docUrl, headers = defaultHeaders, interceptor = cfInterceptor).document
        val items = doc.select(".animepag_episodios_container .animepag_episodios_item")
        for (item in items) {
            val linkEl = item.selectFirst("a[href*='/video/']") ?: continue
            val epUrl = fixUrlNull(linkEl.attr("href")) ?: continue
            val epTitleRaw = linkEl.attr("title").trim().ifEmpty {
                item.selectFirst(".animepag_episodios_item_nome")?.text()?.trim().orEmpty()
            }
            val viewsText = item.selectFirst(".animepag_episodios_item_views")?.text()?.trim().orEmpty()
            val videoId = extractVideoIdFromElement(item, epUrl)
            val thumb = resolveThumbUrl(item.selectFirst("img"), videoId)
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
        val doc = app.get(cleanUrl, headers = defaultHeaders, interceptor = cfInterceptor).document
        val rawTitle = doc.selectFirst(".anime_container_titulo")?.text()?.trim()
            ?: doc.selectFirst("h1, h2")?.text()?.trim()
            ?: name
        val posterUrl = resolveThumbUrl(doc.selectFirst(".anime_img img"))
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
            showStatus = if (
                infoText.contains("Completo", ignoreCase = true) ||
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

    private fun isLikelyImageOrNoise(url: String): Boolean {
        val cleanPath = url.substringBefore("?").substringBefore("#")
        return url.contains("errorfile.mp4", ignoreCase = true) ||
            url.contains("publicidade", ignoreCase = true) ||
            url.contains("popads", ignoreCase = true) ||
            url.contains("ads.", ignoreCase = true) ||
            url.contains("/tmb/", ignoreCase = true) ||
            url.contains("/img/", ignoreCase = true) ||
            cleanPath.endsWith(".jpg", ignoreCase = true) ||
            cleanPath.endsWith(".jpeg", ignoreCase = true) ||
            cleanPath.endsWith(".png", ignoreCase = true) ||
            cleanPath.endsWith(".webp", ignoreCase = true) ||
            cleanPath.endsWith(".gif", ignoreCase = true)
    }

    private fun extractVideosFromPlayerHtml(html: String): List<String> {
        val normalized = html.replace("\\/", "/").replace("&amp;", "&")
        val found = linkedSetOf<String>()

        Regex("""\bvar\s+(?:vid|url|hls|stream|file)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { match ->
                val rawUrl = match.groupValues[1].trim()
                if (rawUrl.contains("videohls.php", ignoreCase = true) && rawUrl.contains("d=", ignoreCase = true)) {
                    extractUrlQueryParam(rawUrl, "d")?.let { found.add(it) }
                } else if (
                    rawUrl.contains(".mp4", ignoreCase = true) ||
                    rawUrl.contains(".m3u8", ignoreCase = true)
                ) {
                    fixUrlNull(rawUrl)?.let { found.add(it) }
                }
            }

        Regex("""https?://[^\s"'<>\\()]*r2\.cloudflarestorage\.com[^\s"'<>\\()]*\.mp4[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .mapNotNull { fixUrlNull(it.value) }
            .forEach { found.add(it) }

        Regex("""https?://[^\s"'<>\\()]*merceriadajoanasd21\.online[^\s"'<>\\()]*\.mp4[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .mapNotNull { fixUrlNull(it.value) }
            .forEach { found.add(it) }

        Regex("""videohls\.php\?[^"'\s<>\\]*\bd=([^&"'\s<>\\]+)""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { match ->
                val rawD = match.groupValues[1]
                val decoded = runCatching { URLDecoder.decode(rawD, "UTF-8") }.getOrDefault(rawD)
                fixUrlNull(decoded)?.let { found.add(it) }
            }

        Regex("""https?://[^\s"'<>\\()]*mywallpaper-4k-image\.net[^\s"'<>\\()]*\.m3u8[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .mapNotNull { fixUrlNull(it.value) }
            .forEach { found.add(it) }

        if (found.isEmpty()) {
            Regex("""https?://[^\s"'<>\\()]+(?:\.m3u8|\.mp4)[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
                .findAll(normalized)
                .mapNotNull { fixUrlNull(it.value) }
                .forEach { found.add(it) }
        }

        return found
            .map { it.trim().trimEnd(',', ';', ')', ']', '"', '\'') }
            .filterNot { it.isBlank() || isLikelyImageOrNoise(it) }
            .distinct()
    }

    private fun collectPlayerUrlsFromHtml(html: String): List<String> {
        val normalized = html.replace("\\/", "/").replace("&amp;", "&")
        val urls = linkedSetOf<String>()

        Regex("""https?://[^\s"'<>\\()]*playerricas\.php[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .mapNotNull { fixUrlNull(it.value) }
            .forEach { urls.add(it) }

        Jsoup.parse(normalized).select("iframe[src]").forEach { iframe ->
            val src = fixUrlNull(iframe.attr("src"))
            if (!src.isNullOrBlank() &&
                !src.contains("google", true) &&
                !src.contains("doubleclick", true) &&
                !src.contains("adtraffic", true) &&
                !src.contains("taboola", true) &&
                !src.contains("popads", true) &&
                !src.contains("recaptcha", true)
            ) {
                urls.add(src)
            }
        }

        return urls.toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epUrl = fixUrl(data)
        val epResponse = app.get(epUrl, headers = defaultHeaders, interceptor = cfInterceptor)
        val epHtml = epResponse.text.replace("\\/", "/").replace("&amp;", "&")

        val initialCandidates = collectPlayerUrlsFromHtml(epHtml)
        val playerricasUrls = linkedSetOf<String>()
        var wrapperReferer = ""

        for (candidate in initialCandidates) {
            if (candidate.contains("playerricas.php", ignoreCase = true)) {
                playerricasUrls.add(candidate)
            } else {
                val wrapperResp = runCatching {
                    app.get(candidate, headers = defaultHeaders + mapOf("Referer" to epUrl))
                }.getOrNull() ?: continue

                wrapperReferer = candidate
                collectPlayerUrlsFromHtml(wrapperResp.text)
                    .filter { it.contains("playerricas.php", ignoreCase = true) }
                    .forEach { playerricasUrls.add(it) }
            }
        }

        val resolvedStreams = linkedMapOf<String, String>()

        // 1. Prioriza o que vier dentro dos players/wrappers (ex.: iframe content1 -> playerricas.php)
        for (pUrl in playerricasUrls) {
            val fromParam = extractUrlQueryParam(pUrl, "url")
            if (!fromParam.isNullOrBlank() && !isLikelyImageOrNoise(fromParam)) {
                resolvedStreams.putIfAbsent(fromParam, pUrl)
            }

            val refForPlayer = wrapperReferer.ifBlank { epUrl }
            val playerResp = runCatching {
                app.get(
                    pUrl,
                    headers = defaultHeaders + mapOf("Referer" to refForPlayer),
                    interceptor = cfInterceptor
                )
            }.getOrNull() ?: continue

            extractVideosFromPlayerHtml(playerResp.text).forEach { mediaUrl ->
                resolvedStreams.putIfAbsent(mediaUrl, pUrl)
            }
        }

        // 2. Complementa sempre com o que já veio direto no epHtml (ex.: var url -> videohls.php?d=...)
        val epFallbackHint = wrapperReferer.ifBlank { epUrl }
        extractVideosFromPlayerHtml(epHtml).forEach { mediaUrl ->
            resolvedStreams.putIfAbsent(mediaUrl, epFallbackHint)
        }

        var emitted = false
        for ((mediaUrl, hint) in resolvedStreams) {
            if (isLikelyImageOrNoise(mediaUrl)) continue

            val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
            val (qualityValue, qualityLabel) = when {
                hint.contains("apphd", ignoreCase = true) || mediaUrl.contains("/iphonec/", true) ->
                    Qualities.P1080.value to "FULLHD"
                hint.contains("aphd", ignoreCase = true) || mediaUrl.contains("/iphoneb/", true) ->
                    Qualities.P720.value to "HD"
                hint.contains("appsd", ignoreCase = true) || mediaUrl.contains("/iphonea/", true) ->
                    Qualities.P480.value to "SD"
                else ->
                    Qualities.Unknown.value to if (isHls) "HLS" else "MP4"
            }

            val streamReferer = if (mediaUrl.contains("cloudflarestorage.com", ignoreCase = true)) {
                ""
            } else {
                hint.takeIf { it.startsWith("http", ignoreCase = true) } ?: "$mainUrl/"
            }

            val headers = buildMap {
                put("User-Agent", defaultUserAgent)
                if (streamReferer.isNotBlank()) {
                    put("Referer", streamReferer)
                }
            }

            callback.invoke(
                ExtractorLink(
                    source = this.name,
                    name = "${this.name} $qualityLabel",
                    url = mediaUrl,
                    referer = streamReferer,
                    quality = qualityValue,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                    headers = headers
                )
            )
            emitted = true
        }

        return emitted
    }
}
