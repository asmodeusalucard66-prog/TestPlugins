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
import com.lagradost.cloudstream3.amap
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
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

class GashitaProvider : MainAPI() {
    override var mainUrl = "https://www.gashita.info"
    override var name = "Gashita"
    override var lang = "pt-br"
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
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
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

    private data class PlayerCandidate(
        val url: String,
        val referer: String,
        val qualityHint: String = ""
    )

    private data class StreamEntry(
        val url: String,
        val referer: String,
        val qualityHint: String,
        val qualityRank: Int,
        val metaLabel: String = ""
    )

    private fun stripPlayerErrorTemplates(rawHtml: String): String {
        val withoutAssignment = rawHtml.replace(
            Regex("""anivideo_next_error_player\s*=\s*["'][\s\S]*?["']\s*;?""", RegexOption.IGNORE_CASE),
            ""
        )
        return withoutAssignment.replace(
            Regex("""https?://[^\s"'<>]*atri-my-dear-moments[^\s"'<>]*""", RegexOption.IGNORE_CASE),
            ""
        )
    }

    private fun normalizeHtml(raw: String): String {
        val stripped = stripPlayerErrorTemplates(raw)
        return Parser.unescapeEntities(stripped, false).replace("\\/", "/")
    }

    private fun cleanText(raw: String): String {
        val unescaped = Parser.unescapeEntities(raw, false).trim()
        if (unescaped.isEmpty()) return ""
        val hasMojibake = Regex("""(?:Ã[£©¡³§ªº]|â€)""").containsMatchIn(unescaped)
        val fixedUtf8 = if (hasMojibake) {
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

    private fun cleanPais(rawPais: String?): String? {
        if (rawPais.isNullOrBlank()) return null
        val cleaned = rawPais.replace(Regex("""^(?:pais=)+""", RegexOption.IGNORE_CASE), "").trim()
        return cleaned.ifBlank { null }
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

    private fun parseEpisodeItemsFromDoc(docUrl: String, html: String): List<Episode> {
        val doc = Jsoup.parse(normalizeHtml(html), docUrl)
        val items = doc.select(".animepag_episodios_container .animepag_episodios_item")
        val result = mutableListOf<Episode>()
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
            result.add(
                newEpisode(epUrl) {
                    this.name = epName
                    this.episode = epNum
                    this.posterUrl = thumb
                }
            )
        }
        return result
    }

    private fun extractMaxPageNumber(baseUrl: String, docHtml: String): Int {
        val doc = Jsoup.parse(normalizeHtml(docHtml), baseUrl)
        val pageNums = doc.select(".mContainer_pagination a[href]").mapNotNull { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
            Regex("""/page/(\d+)""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
        return pageNums.maxOrNull() ?: 1
    }

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = fixUrl(url)
        val firstResp = app.get(cleanUrl, headers = defaultHeaders, interceptor = cfInterceptor)
        val firstHtml = firstResp.text
        val doc = Jsoup.parse(normalizeHtml(firstHtml), cleanUrl)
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
        episodes.addAll(parseEpisodeItemsFromDoc(cleanUrl, firstHtml))

        val maxPage = extractMaxPageNumber(cleanUrl, firstHtml)
        if (maxPage > 1) {
            val baseTrimmed = cleanUrl.trimEnd('/')
            val extraPageUrls = (2..maxPage).map { "$baseTrimmed/page/$it" }
            val extraPages = extraPageUrls.amap { pageUrl ->
                runCatching {
                    app.get(pageUrl, headers = defaultHeaders, interceptor = cfInterceptor).text
                }.getOrNull()?.let { pageHtml ->
                    parseEpisodeItemsFromDoc(pageUrl, pageHtml)
                }.orEmpty()
            }
            extraPages.forEach { episodes.addAll(it) }
        }

        val orderedEpisodes = episodes
            .distinctBy { it.data }
            .sortedBy { it.episode ?: Int.MAX_VALUE }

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
                orderedEpisodes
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

    private fun extractRawQueryParam(fullUrl: String, paramName: String): String? {
        val queryPart = fullUrl.substringAfter("?", "").substringBefore("#")
        if (queryPart.isEmpty()) return null
        for (pair in queryPart.split("&")) {
            val idx = pair.indexOf("=")
            if (idx <= 0) continue
            val key = pair.substring(0, idx)
            if (key.equals(paramName, ignoreCase = true)) {
                val rawVal = pair.substring(idx + 1)
                return runCatching {
                    URLDecoder.decode(rawVal, Charsets.UTF_8.name())
                }.getOrDefault(rawVal).trim().ifBlank { null }
            }
        }
        return null
    }

    private fun isLikelyImageOrNoise(url: String): Boolean {
        val cleanPath = url.substringBefore("?").substringBefore("#")
        return url.contains("errorfile.mp4", ignoreCase = true) ||
            url.contains("atri-my-dear-moments", ignoreCase = true) ||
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

    private fun isAdOrNoiseUrl(url: String): Boolean {
        return url.contains("google", ignoreCase = true) ||
            url.contains("doubleclick", ignoreCase = true) ||
            url.contains("adtraffic", ignoreCase = true) ||
            url.contains("taboola", ignoreCase = true) ||
            url.contains("popads", ignoreCase = true) ||
            url.contains("recaptcha", ignoreCase = true)
    }

    private fun detectQualityInfo(hint: String, mediaUrl: String): Pair<Int, String> {
        val combined = "$hint $mediaUrl"
        return when {
            combined.contains("apphd", ignoreCase = true) ||
                combined.contains("fullhd", ignoreCase = true) ||
                combined.contains("1080", ignoreCase = true) ||
                mediaUrl.contains("/iphonec/", ignoreCase = true) ->
                Qualities.P1080.value to "FULLHD"

            combined.contains("aphd", ignoreCase = true) ||
                Regex("""\bhd\b""", RegexOption.IGNORE_CASE).containsMatchIn(hint) ||
                combined.contains("720p", ignoreCase = true) ||
                mediaUrl.contains("/iphoneb/", ignoreCase = true) ->
                Qualities.P720.value to "HD"

            combined.contains("appsd", ignoreCase = true) ||
                Regex("""\bsd\b""", RegexOption.IGNORE_CASE).containsMatchIn(hint) ||
                combined.contains("480p", ignoreCase = true) ||
                mediaUrl.contains("/iphonea/", ignoreCase = true) ->
                Qualities.P480.value to "SD"

            else -> {
                val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
                Qualities.Unknown.value to if (isHls) "HLS" else "MP4"
            }
        }
    }

    private fun qualityRankOf(qualityValue: Int): Int {
        return when (qualityValue) {
            Qualities.P1080.value -> 3
            Qualities.P720.value -> 2
            Qualities.P480.value -> 1
            else -> 0
        }
    }

    private fun extractVideosFromPlayerHtml(html: String): List<String> {
        val normalized = normalizeHtml(html)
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
            .filterNot { it.isBlank() || isLikelyImageOrNoise(it) || isAdOrNoiseUrl(it) }
            .distinct()
    }

    private fun extractContextHint(el: Element): String {
        val attrs = listOf(
            el.attr("id"),
            el.attr("class"),
            el.attr("title"),
            el.attr("data-quality"),
            el.attr("data-label"),
            el.attr("data-name"),
            el.parent()?.attr("id").orEmpty(),
            el.parent()?.attr("class").orEmpty(),
            el.parent()?.text().orEmpty().take(40)
        )
        return attrs.filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun collectPlayerCandidatesFromHtml(html: String, pageReferer: String): List<PlayerCandidate> {
        val normalized = normalizeHtml(html)
        val candidates = linkedMapOf<String, PlayerCandidate>()

        fun addCandidate(rawUrl: String?, referer: String, hint: String) {
            val fixed = fixUrlNull(rawUrl?.trim()) ?: return
            if (fixed.isBlank() || isAdOrNoiseUrl(fixed) || isLikelyImageOrNoise(fixed)) return
            val existing = candidates[fixed]
            val mergedHint = listOfNotNull(existing?.qualityHint, hint)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" ")
            candidates[fixed] = PlayerCandidate(
                url = fixed,
                referer = existing?.referer?.ifBlank { referer } ?: referer,
                qualityHint = mergedHint
            )
        }

        Regex("""https?://[^\s"'<>\\()]*playerricas\.php[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { addCandidate(it.value, pageReferer, it.value) }

        val doc = Jsoup.parse(normalized, pageReferer)
        doc.select("iframe#content1, iframe[src], iframe[data-src], [data-embed], [data-video], source[src]").forEach { el ->
            val rawSrc = listOf(
                el.attr("src"),
                el.attr("data-src"),
                el.attr("data-embed"),
                el.attr("data-video")
            ).firstOrNull { it.isNotBlank() }
            addCandidate(rawSrc, pageReferer, extractContextHint(el))
        }

        return candidates.values.toList()
    }

    private fun buildPlayerricasMeta(playerUrl: String): String {
        val nameParam = extractRawQueryParam(playerUrl, "name")
        val paisParam = cleanPais(extractRawQueryParam(playerUrl, "pais"))
        return listOfNotNull(nameParam, paisParam).joinToString(" | ")
    }

    private fun upsertStream(
        map: LinkedHashMap<String, StreamEntry>,
        mediaUrl: String,
        referer: String,
        qualityHint: String,
        metaLabel: String = ""
    ) {
        val cleanUrl = mediaUrl.trim().trimEnd(',', ';', ')', ']', '"', '\'')
        if (cleanUrl.isBlank() || isLikelyImageOrNoise(cleanUrl) || isAdOrNoiseUrl(cleanUrl)) return

        val (qVal, _) = detectQualityInfo(qualityHint, cleanUrl)
        val newRank = qualityRankOf(qVal)
        val existing = map[cleanUrl]

        if (existing == null) {
            map[cleanUrl] = StreamEntry(
                url = cleanUrl,
                referer = referer,
                qualityHint = qualityHint,
                qualityRank = newRank,
                metaLabel = metaLabel
            )
        } else {
            val mergedHint = listOf(existing.qualityHint, qualityHint)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" ")
            val mergedMeta = existing.metaLabel.ifBlank { metaLabel }
            val shouldUpgrade = newRank > existing.qualityRank ||
                (existing.referer.isBlank() && referer.isNotBlank()) ||
                (existing.metaLabel.isBlank() && metaLabel.isNotBlank())
            if (shouldUpgrade) {
                map[cleanUrl] = StreamEntry(
                    url = cleanUrl,
                    referer = referer.ifBlank { existing.referer },
                    qualityHint = mergedHint,
                    qualityRank = maxOf(existing.qualityRank, newRank),
                    metaLabel = mergedMeta
                )
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epUrl = fixUrl(data)
        val epResponse = app.get(epUrl, headers = defaultHeaders, interceptor = cfInterceptor)
        val epHtml = normalizeHtml(epResponse.text)

        val initialCandidates = collectPlayerCandidatesFromHtml(epHtml, epUrl)
        val directPlayers = linkedMapOf<String, PlayerCandidate>()
        val wrapperCandidates = mutableListOf<PlayerCandidate>()

        for (candidate in initialCandidates) {
            if (candidate.url.contains("playerricas.php", ignoreCase = true)) {
                directPlayers[candidate.url] = candidate
            } else {
                wrapperCandidates.add(candidate)
            }
        }

        val resolvedStreams = linkedMapOf<String, StreamEntry>()

        val resolvedFromWrappers = wrapperCandidates.amap { wrapper ->
            val wrapperResp = runCatching {
                app.get(
                    wrapper.url,
                    headers = defaultHeaders + mapOf("Referer" to wrapper.referer),
                    interceptor = cfInterceptor
                )
            }.getOrNull() ?: return@amap emptyList<PlayerCandidate>()

            val children = collectPlayerCandidatesFromHtml(wrapperResp.text, wrapper.url)
            if (children.isEmpty()) {
                val directVideos = extractVideosFromPlayerHtml(wrapperResp.text)
                synchronized(resolvedStreams) {
                    directVideos.forEach { mediaUrl ->
                        upsertStream(resolvedStreams, mediaUrl, wrapper.url, wrapper.qualityHint)
                    }
                }
                emptyList()
            } else {
                children.map { child ->
                    val childHint = listOf(wrapper.qualityHint, child.qualityHint)
                        .filter { it.isNotBlank() }
                        .distinct()
                        .joinToString(" ")
                    child.copy(referer = wrapper.url, qualityHint = childHint)
                }
            }
        }.flatten()

        for (player in resolvedFromWrappers) {
            val prev = directPlayers[player.url]
            if (prev == null) {
                directPlayers[player.url] = player
            } else {
                val mergedHint = listOf(prev.qualityHint, player.qualityHint)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" ")
                directPlayers[player.url] = prev.copy(
                    referer = prev.referer.ifBlank { player.referer },
                    qualityHint = mergedHint
                )
            }
        }

        val playerList = directPlayers.values.toList()

        val playerHtmlList = playerList.amap { p ->
            val html = runCatching {
                app.get(
                    p.url,
                    headers = defaultHeaders + mapOf("Referer" to p.referer.ifBlank { epUrl }),
                    interceptor = cfInterceptor
                ).text
            }.getOrNull().orEmpty()
            p to html
        }

        for ((p, html) in playerHtmlList) {
            val combinedHint = listOf(p.qualityHint, p.url).filter { it.isNotBlank() }.joinToString(" ")
            val meta = buildPlayerricasMeta(p.url)
            val fromParam = extractUrlQueryParam(p.url, "url")
            if (!fromParam.isNullOrBlank() && !isLikelyImageOrNoise(fromParam)) {
                upsertStream(resolvedStreams, fromParam, p.url, combinedHint, meta)
            }
            if (html.isNotBlank()) {
                extractVideosFromPlayerHtml(html).forEach { mediaUrl ->
                    upsertStream(resolvedStreams, mediaUrl, p.url, combinedHint, meta)
                }
            }
        }

        extractVideosFromPlayerHtml(epHtml).forEach { mediaUrl ->
            upsertStream(resolvedStreams, mediaUrl, epUrl, "")
        }

        val sortedEntries = resolvedStreams.values.sortedByDescending { it.qualityRank }

        var emitted = false
        for (entry in sortedEntries) {
            val mediaUrl = entry.url
            if (isLikelyImageOrNoise(mediaUrl) || isAdOrNoiseUrl(mediaUrl)) continue

            val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
            val (qualityValue, qualityLabel) = detectQualityInfo(entry.qualityHint, mediaUrl)

            val streamReferer = if (mediaUrl.contains("cloudflarestorage.com", ignoreCase = true)) {
                ""
            } else {
                entry.referer.takeIf { it.startsWith("http", ignoreCase = true) } ?: "$mainUrl/"
            }

            val finalName = listOf("${this.name} $qualityLabel", entry.metaLabel)
                .filter { it.isNotBlank() }
                .joinToString(" | ")

            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = finalName,
                    url = mediaUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = streamReferer
                    this.headers = buildMap {
                        put("User-Agent", defaultUserAgent)
                        if (streamReferer.isNotBlank()) {
                            put("Referer", streamReferer)
                        }
                    }
                    this.quality = qualityValue
                }
            )
            emitted = true
        }

        return emitted
    }
}
