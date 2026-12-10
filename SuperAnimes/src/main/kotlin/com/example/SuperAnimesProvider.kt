package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer

class GashitaProvider : MainAPI() {
    override var mainUrl = "https://www.gashita.info"
    override var name = "Gashita"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    private val cloudflareKiller by lazy { CloudflareKiller() }

    private val defaultUserAgent =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to defaultUserAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/animes" to "Animes",
        "$mainUrl/animes-dublados" to "Animes Dublados",
        "$mainUrl/animes-legendados" to "Animes Legendados",
        "$mainUrl/filmes" to "Filmes",
        "$mainUrl/lancamentos" to "Lançamentos"
    )

    private data class PlayerCandidate(
        val url: String,
        val qualityHint: String,
        val referer: String
    )

    private data class StreamEntry(
        val mediaUrl: String,
        val referer: String,
        val qualityValue: Int,
        val qualityLabel: String,
        val isHls: Boolean
    )

    private fun cleanText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val unescaped = Parser.unescapeEntities(raw, false).trim()
        val mojibakeRegex = Regex("""(?:Ã[£©¡³§ª­º¢]|â€[œ"™¦“”])""")
        val fixedUtf8 = if (mojibakeRegex.containsMatchIn(unescaped)) {
            runCatching {
                String(unescaped.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
            }.getOrDefault(unescaped)
        } else {
            unescaped
        }
        return fixedUtf8.replace(Regex("""\s+"""), " ").trim()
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
            url.contains("dublado", ignoreCase = true) ||
            title.contains("Dublado", ignoreCase = true)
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
            ?: item.selectFirst("a[href]")
            ?: return null
        val href = fixUrlNull(nameLink.attr("href")) ?: return null
        val rawTitle = nameLink.text().trim().ifEmpty {
            item.selectFirst(".ani_loop_item_img img, img")?.attr("title")?.trim().orEmpty()
        }
        if (rawTitle.isEmpty()) return null
        val imgEl = item.selectFirst(".ani_loop_item_img img, img")
        val vidId = extractVideoIdFromElement(item, href)
        val posterUrl = resolveThumbUrl(imgEl, vidId)
        val dub = isDubbed(href, rawTitle)
        val title = cleanTitle(rawTitle)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(dubExist = dub, subExist = !dub)
        }
    }

    private fun toSearchSlug(query: String): String {
        val normalized = Normalizer.normalize(query.trim().lowercase(), Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
        return normalized
            .replace(Regex("""[^a-z0-9]+"""), "-")
            .trim('-')
    }

    private fun stripPlayerErrorTemplates(rawHtml: String): String {
        val unescaped = Parser.unescapeEntities(rawHtml, false).replace("\\/", "/")
        return unescaped
            .replace(
                Regex("""var\s+url\s*=\s*["'][^"']*atri-my-dear-moments[^"']*["']\s*;?""", RegexOption.IGNORE_CASE),
                ""
            )
            .replace(
                Regex("""["'][^"']*playerse_mp4_media[^"']*["']""", RegexOption.IGNORE_CASE),
                "\"\""
            )
    }

    private suspend fun getDocumentSafe(url: String, referer: String = "$mainUrl/"): Document? {
        val headers = defaultHeaders + mapOf("Referer" to referer)
        val firstTry = runCatching {
            app.get(url, headers = headers, allowRedirects = true)
        }.getOrNull()

        if (firstTry != null && firstTry.code in 200..299 && firstTry.text.isNotBlank()) {
            return Jsoup.parse(firstTry.text, url)
        }

        val cfTry = runCatching {
            app.get(url, headers = headers, interceptor = cloudflareKiller, allowRedirects = true)
        }.getOrNull()

        if (cfTry != null && cfTry.text.isNotBlank()) {
            return Jsoup.parse(cfTry.text, url)
        }
        return null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page <= 1) {
            request.data
        } else {
            val base = request.data.trimEnd('/')
            "$base/page/$page"
        }

        val doc = getDocumentSafe(pageUrl) ?: return newHomePageResponse(request.name, emptyList())
        val items = parseCatalogItems(doc)
        return newHomePageResponse(
            list = HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()

        val encodedQuery = trimmed.replace(" ", "+")
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val slug = toSearchSlug(trimmed)

        val searchUrls = buildList {
            add("$mainUrl/busca?s=$encodedQuery&submit=Buscar")
            add("$mainUrl/search?q=$encoded")
            add("$mainUrl/?s=$encoded")
            if (slug.isNotBlank()) {
                add("$mainUrl/busca/$slug")
                add("$mainUrl/pesquisa/$slug")
            }
        }

        val collected = linkedMapOf<String, SearchResponse>()
        for (url in searchUrls) {
            val doc = getDocumentSafe(url) ?: continue
            val results = doc.select(".lista_de_animes .ani_loop_item").mapNotNull { parseAnimeCard(it) }
                .ifEmpty { parseCatalogItems(doc) }
            if (results.isNotEmpty()) {
                results.forEach { collected.putIfAbsent(it.url, it) }
                if (collected.size >= 5) break
            }
        }
        return collected.values.toList()
    }

    private fun parseCatalogItems(doc: Document): List<SearchResponse> {
        val loopItems = doc.select(".lista_de_animes .ani_loop_item")
        if (loopItems.isNotEmpty()) {
            return loopItems.mapNotNull { parseAnimeCard(it) }.distinctBy { it.url }
        }

        val selectors = listOf(
            ".ani_loop_item",
            ".anime_item",
            ".ultimos_episodios_item",
            "article.item",
            ".ml-item",
            ".search_item",
            ".resultado_item"
        )
        val elements = selectors.firstNotNullOfOrNull { sel ->
            doc.select(sel).takeIf { it.isNotEmpty() }
        } ?: return emptyList()

        return elements.mapNotNull { el ->
            parseAnimeCard(el) ?: run {
                val linkEl = el.selectFirst("a[href]") ?: return@mapNotNull null
                val href = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
                val titleRaw = linkEl.attr("title").ifBlank {
                    el.selectFirst("h2, h3, h4, .title, .ani_titulo, .entry-title")?.text().orEmpty()
                }
                val title = cleanText(titleRaw)
                if (title.isBlank()) return@mapNotNull null

                val imgEl = el.selectFirst("img")
                val poster = resolveThumbUrl(imgEl, extractVideoIdFromElement(el, href))
                val isDub = isDubbed(href, title)

                newAnimeSearchResponse(title, href, TvType.Anime) {
                    this.posterUrl = poster
                    addDubStatus(dubExist = isDub, subExist = !isDub)
                }
            }
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDocumentSafe(url) ?: return null

        val title = cleanText(
            doc.selectFirst("h1, .anime_titulo, .entry-title")?.text()
                ?: doc.title().substringBefore(" - ")
        ).ifBlank { "Anime" }

        val posterEl = doc.selectFirst(".anime_capa img, .poster img, meta[property=og:image]")
        val rawPoster: String? = when {
            posterEl == null -> null
            posterEl.tagName().equals("meta", true) -> posterEl.attr("content")
            else -> posterEl.attr("data-src").ifBlank { posterEl.attr("src") }
        }
        val poster: String? = fixUrlNull(rawPoster)

        val synopsis = cleanText(
            doc.selectFirst(".anime_sinopse, .sinopse, .entry-content p")?.text()
        )

        val tags = doc.select(".anime_generos a, .generos a, a[href*='/genero/']")
            .map { cleanText(it.text()) }
            .filter { it.isNotBlank() }
            .distinct()

        val episodes = mutableListOf<Episode>()
        if (url.contains("/video/", ignoreCase = true)) {
            episodes.add(
                newEpisode(url) {
                    this.name = title
                    this.episode = extractEpisodeNumber(title)
                }
            )
        } else {
            episodes.addAll(extractEpisodesFromDoc(doc))

            val maxPage = doc.select(".mContainer_pagination a[href], .pagination a[href]")
                .mapNotNull { Regex("""/page/(\d+)""").find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
                .maxOrNull() ?: 1

            if (maxPage > 1) {
                val base = url.trimEnd('/')
                val extraUrls = (2..maxPage.coerceAtMost(40)).map { "$base/page/$it" }
                val extraEpisodes = extraUrls.amap { pUrl ->
                    val pDoc = getDocumentSafe(pUrl, referer = url)
                    if (pDoc != null) extractEpisodesFromDoc(pDoc) else emptyList()
                }.flatten()
                episodes.addAll(extraEpisodes)
            }
        }

        val sortedEpisodes = episodes
            .distinctBy { it.data }
            .sortedBy { it.episode ?: Int.MAX_VALUE }

        val isDub = title.contains("Dublado", ignoreCase = true) ||
            url.contains("dublado", ignoreCase = true)

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = synopsis
            this.tags = tags
            addEpisodes(if (isDub) DubStatus.Dubbed else DubStatus.Subbed, sortedEpisodes)
        }
    }

    private fun extractEpisodesFromDoc(doc: Document): List<Episode> {
        val epLinks = doc.select(
            ".animepag_episodios_container a[href*='/video/'], " +
                ".episodios_list a[href*='/video/'], " +
                "a.ep_item[href*='/video/'], " +
                "a[href*='/video/']"
        )

        return epLinks.mapNotNull { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            if (!href.contains("/video/", ignoreCase = true)) return@mapNotNull null
            val rawName = cleanText(a.attr("title").ifBlank { a.text() })
            if (rawName.equals("Próximo", true) || rawName.equals("Anterior", true)) {
                return@mapNotNull null
            }
            val epNum = extractEpisodeNumber(rawName)
            newEpisode(href) {
                this.name = rawName.ifBlank { if (epNum != null) "Episódio $epNum" else "Episódio" }
                this.episode = epNum
            }
        }
    }

    private fun extractEpisodeNumber(text: String): Int? {
        val patterns = listOf(
            Regex("""(?:epis[oó]dio|ep\.?)\s*0*(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""\b0*(\d+)\b""")
        )
        for (rx in patterns) {
            val found = rx.find(text)?.groupValues?.get(1)?.toIntOrNull()
            if (found != null) return found
        }
        return null
    }

    private fun isAdOrNoiseUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        if (lower.isBlank() || lower.startsWith("about:") || lower.startsWith("javascript:") || lower.startsWith("data:")) {
            return true
        }
        val blockedHostsOrTokens = listOf(
            "merceriadajoanasd21.online",
            "playerse_mp4_media",
            "atri-my-dear-moments",
            "anivideo_next_error_player",
            "errorfile.mp4",
            "googlesyndication.com",
            "doubleclick.net",
            "adtrafficquality.google",
            "google.com/recaptcha",
            "fundingchoicesmessages.google",
            "taboola.com",
            "popads.net",
            "adblock2.php",
            "ads.animeyabu.net",
            "jwpltx.com",
            "rangocc.xyz",
            "fundosbr.jpg",
            "default.webp",
            "default.jpg",
            "/download/"
        )
        return blockedHostsOrTokens.any { lower.contains(it) }
    }

    private fun extractUrlQueryParam(rawUrl: String, key: String): String? {
        val query = rawUrl.substringAfter("?", "")
        if (query.isBlank()) return null
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx)
            if (k.equals(key, ignoreCase = true)) {
                val v = pair.substring(idx + 1)
                return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v).trim()
            }
        }
        return null
    }

    private fun detectQualityInfo(hint: String, mediaUrl: String): Pair<Int, String> {
        val lowerUrl = mediaUrl.lowercase()
        val lowerHint = hint.lowercase()
        val combined = "$lowerHint $lowerUrl"

        return when {
            combined.contains("apphd") ||
                combined.contains("1080p") ||
                combined.contains("fullhd") ||
                combined.contains("full hd") ||
                combined.contains("/zful/") ->
                Qualities.P1080.value to "FULLHD 1080p"

            combined.contains("aphd") ||
                combined.contains("720p") ||
                Regex("""\bhd\b""").containsMatchIn(lowerHint) ->
                Qualities.P720.value to "HD 720p"

            combined.contains("appsd") ||
                combined.contains("480p") ||
                combined.contains("360p") ||
                Regex("""\bsd\b""").containsMatchIn(lowerHint) ->
                Qualities.P480.value to "SD 480p"

            else -> Qualities.Unknown.value to "MP4"
        }
    }

    private fun collectEpisodeTabCandidates(doc: Document, epUrl: String): List<PlayerCandidate> {
        val tabMap = mutableMapOf<String, String>()
        doc.select(".abas_players .abaitem[aba-tg], .abaitem[aba-tg]").forEach { tab ->
            val targetId = tab.attr("aba-tg").trim().removePrefix("#")
            val label = cleanText(tab.text())
            if (targetId.isNotBlank() && label.isNotBlank()) {
                tabMap[targetId] = label
            }
        }

        val candidates = mutableListOf<PlayerCandidate>()
        doc.select(".up_vc_video_container").forEach { container ->
            val containerId = container.id().trim()
            val qualityHint = tabMap[containerId].orEmpty()

            container.select("a[href], iframe[src], iframe[data-src], [data-url], [data-embed]").forEach { el ->
                val rawHref = when {
                    el.hasAttr("href") -> el.attr("href")
                    el.hasAttr("data-src") -> el.attr("data-src")
                    el.hasAttr("data-url") -> el.attr("data-url")
                    el.hasAttr("data-embed") -> el.attr("data-embed")
                    else -> el.attr("src")
                }
                val resolved = fixUrlNull(rawHref) ?: return@forEach
                if (!isAdOrNoiseUrl(resolved) && !resolved.equals(epUrl, ignoreCase = true)) {
                    val combinedHint = listOf(qualityHint, cleanText(el.text()), el.attr("title"))
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                    candidates.add(PlayerCandidate(resolved, combinedHint, epUrl))
                }
            }
        }
        return candidates
    }

    private fun collectGenericPlayerCandidates(htmlText: String, baseUrl: String): List<PlayerCandidate> {
        val cleaned = stripPlayerErrorTemplates(htmlText)
        val doc = Jsoup.parse(cleaned, baseUrl)
        doc.select("meta, link, style").remove()

        val found = mutableListOf<PlayerCandidate>()

        doc.select("iframe[src], iframe[data-src], [data-embed], [data-video]").forEach { el ->
            val raw = el.attr("data-src").ifBlank {
                el.attr("data-embed").ifBlank {
                    el.attr("data-video").ifBlank { el.attr("src") }
                }
            }
            val resolved = fixUrlNull(raw) ?: return@forEach
            if (!isAdOrNoiseUrl(resolved)) {
                val hint = listOf(el.id(), el.attr("name"), el.attr("title"), el.parent()?.text().orEmpty())
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                found.add(PlayerCandidate(resolved, hint, baseUrl))
            }
        }

        Regex("""https?://[^\s"'<>\\()]*(?:playerricas\.php|fatshark\.xyz/filez4\.php)[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(cleaned)
            .forEach { m ->
                val cleanMatch = Parser.unescapeEntities(m.value, false).trim()
                val resolved = fixUrlNull(cleanMatch) ?: return@forEach
                if (!isAdOrNoiseUrl(resolved)) {
                    found.add(PlayerCandidate(resolved, resolved, baseUrl))
                }
            }

        return found.distinctBy { it.url }
    }

    private fun extractDirectStreamsFromHtml(htmlText: String, hint: String, referer: String): List<StreamEntry> {
        val cleaned = stripPlayerErrorTemplates(htmlText)
        val rawUrls = linkedSetOf<String>()

        Regex("""https?://[^\s"'<>\\()]*r2\.cloudflarestorage\.com[^\s"'<>\\()]*\.mp4[^\s"'<>\\()]*""", RegexOption.IGNORE_CASE)
            .findAll(cleaned)
            .forEach { rawUrls.add(Parser.unescapeEntities(it.value, false).trim()) }

        Regex("""\bvar\s+(?:vid|url)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(cleaned)
            .forEach { m ->
                val v = Parser.unescapeEntities(m.groupValues[1], false).trim()
                if (v.startsWith("http", ignoreCase = true)) {
                    rawUrls.add(v)
                }
            }

        Regex("""file\s*:\s*["'](https?://[^"']+\.(?:mp4|m3u8)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(cleaned)
            .forEach { rawUrls.add(Parser.unescapeEntities(it.groupValues[1], false).trim()) }

        return rawUrls.mapNotNull { u ->
            if (isAdOrNoiseUrl(u)) return@mapNotNull null
            val isHls = u.contains(".m3u8", ignoreCase = true)
            val (qVal, qLabel) = detectQualityInfo(hint, u)
            val finalReferer = if (u.contains("cloudflarestorage.com", ignoreCase = true)) {
                ""
            } else {
                referer.ifBlank { "$mainUrl/" }
            }
            StreamEntry(
                mediaUrl = u,
                referer = finalReferer,
                qualityValue = qVal,
                qualityLabel = qLabel,
                isHls = isHls
            )
        }
    }

    private fun upsertStream(map: MutableMap<String, StreamEntry>, entry: StreamEntry) {
        val existing = map[entry.mediaUrl]
        if (existing == null || entry.qualityValue > existing.qualityValue) {
            map[entry.mediaUrl] = entry
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epResp = runCatching {
            app.get(
                data,
                headers = defaultHeaders + mapOf("Referer" to "$mainUrl/"),
                interceptor = cloudflareKiller,
                allowRedirects = true
            )
        }.getOrNull() ?: return false

        val epHtml = epResp.text
        val epDoc = Jsoup.parse(epHtml, data)

        val tabCandidates = collectEpisodeTabCandidates(epDoc, data)
        val genericCandidates = collectGenericPlayerCandidates(epHtml, data)
        val initialCandidates = (tabCandidates + genericCandidates).distinctBy { it.url }

        val resolvedMap = linkedMapOf<String, StreamEntry>()
        val playerQueue = linkedMapOf<String, PlayerCandidate>()
        val wrapperQueue = mutableListOf<PlayerCandidate>()

        for (cand in initialCandidates) {
            if (cand.url.contains("playerricas.php", ignoreCase = true)) {
                playerQueue[cand.url] = cand
            } else {
                wrapperQueue.add(cand)
            }
        }

        val resolvedFromWrappers = wrapperQueue.amap { wrapper ->
            val resp = runCatching {
                app.get(
                    wrapper.url,
                    headers = defaultHeaders + mapOf("Referer" to wrapper.referer),
                    allowRedirects = true
                )
            }.getOrNull() ?: return@amap Pair(emptyList<PlayerCandidate>(), emptyList<StreamEntry>())

            val finalUrl = resp.url.ifBlank { wrapper.url }
            if (finalUrl.contains(".mp4", true) || finalUrl.contains(".m3u8", true)) {
                if (!isAdOrNoiseUrl(finalUrl)) {
                    val (qVal, qLabel) = detectQualityInfo(wrapper.qualityHint, finalUrl)
                    val isHls = finalUrl.contains(".m3u8", true)
                    val ref = if (finalUrl.contains("cloudflarestorage.com", true)) "" else wrapper.referer
                    return@amap Pair(
                        emptyList(),
                        listOf(StreamEntry(finalUrl, ref, qVal, qLabel, isHls))
                    )
                }
            }

            val childCandidates = collectGenericPlayerCandidates(resp.text, finalUrl).map { child ->
                child.copy(
                    qualityHint = listOf(wrapper.qualityHint, child.qualityHint)
                        .filter { it.isNotBlank() }
                        .joinToString(" "),
                    referer = finalUrl
                )
            }

            val directStreams = if (childCandidates.isEmpty()) {
                extractDirectStreamsFromHtml(resp.text, wrapper.qualityHint, finalUrl)
            } else {
                emptyList()
            }

            Pair(childCandidates, directStreams)
        }

        for ((children, streams) in resolvedFromWrappers) {
            streams.forEach { upsertStream(resolvedMap, it) }
            for (child in children) {
                if (child.url.contains("playerricas.php", ignoreCase = true)) {
                    playerQueue.putIfAbsent(child.url, child)
                }
            }
        }

        val playerResults = playerQueue.values.toList().amap { player ->
            val combinedHint = listOf(player.qualityHint, player.url)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            val list = mutableListOf<StreamEntry>()

            val fromParam = extractUrlQueryParam(player.url, "url")
            if (!fromParam.isNullOrBlank() && !isAdOrNoiseUrl(fromParam)) {
                val (qVal, qLabel) = detectQualityInfo(combinedHint, fromParam)
                val isHls = fromParam.contains(".m3u8", true)
                val ref = if (fromParam.contains("cloudflarestorage.com", true)) "" else player.url
                list.add(StreamEntry(fromParam, ref, qVal, qLabel, isHls))
            }

            val pResp = runCatching {
                app.get(
                    player.url,
                    headers = defaultHeaders + mapOf("Referer" to player.referer),
                    interceptor = cloudflareKiller,
                    allowRedirects = true
                )
            }.getOrNull()

            if (pResp != null && pResp.text.isNotBlank()) {
                list.addAll(extractDirectStreamsFromHtml(pResp.text, combinedHint, player.url))
            }

            list
        }

        playerResults.flatten().forEach { upsertStream(resolvedMap, it) }

        if (resolvedMap.isEmpty()) {
            extractDirectStreamsFromHtml(epHtml, "", data).forEach { upsertStream(resolvedMap, it) }
        }

        val finalStreams = resolvedMap.values
            .filter { !isAdOrNoiseUrl(it.mediaUrl) }
            .sortedByDescending { it.qualityValue }

        for (stream in finalStreams) {
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} ${stream.qualityLabel}",
                    url = stream.mediaUrl,
                    type = if (stream.isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = stream.referer
                    this.quality = stream.qualityValue
                    this.headers = mapOf("User-Agent" to defaultUserAgent)
                }
            )
        }

        return finalStreams.isNotEmpty()
    }
}
