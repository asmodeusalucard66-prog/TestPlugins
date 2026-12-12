package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class GashitaProvider(
    private val extractor: Extractor = Extractor(
        defaultBaseUrl = "https://www.gashita.info",
        defaultSourceName = "Gashita"
    )
) : MainAPI() {

    override var mainUrl: String = "https://www.gashita.info"
    override var name: String = "Gashita"
    override val supportedTypes: Set<TvType> = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.TvSeries,
        TvType.Movie
    )
    override var lang: String = "pt"
    override val hasMainPage: Boolean = false
    override val hasQuickSearch: Boolean = false

    data class EpisodeEntry(
        val title: String,
        val url: String,
        val season: Int = 1,
        val episode: Int? = null,
        val dubType: String? = null,
        val posterUrl: String? = null
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

        private val SEARCH_ITEM_REGEX = Regex(
            """<div[^>]+class=["'][^"']*ani_loop_item[^"']*["'][^>]*>(.*?)</div>\s*</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val EP_ITEM_REGEX = Regex(
            """<div[^>]+class=["'][^"']*animepag_episodios_item[^"']*["'][^>]*>(.*?)</div>\s*</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val EP_NOME_REGEX = Regex(
            """<div[^>]+class=["'][^"']*animepag_episodios_item_nome[^"']*["'][^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val EP_LABEL_REGEX = Regex(
            """<div[^>]+class=["'][^"']*animepag_episodios_item_views[^"']*["'][^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val PAGINATION_PAGE_REGEX = Regex(
            """href=["']([^"']*/page/(\d+))["']""",
            RegexOption.IGNORE_CASE
        )
        private val TITLE_REGEX = Regex(
            """<title[^>]*>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val OG_TITLE_REGEX = Regex(
            """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        private val META_DESC_REGEX = Regex(
            """<meta[^>]+name=["']description["'][^>]+content=["']([^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        private val SINOPSE_DIV_REGEX = Regex(
            """<div[^>]+class=["'][^"']*sinopse_container_content[^"']*["'][^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val LINK_REGEX = Regex(
            """<a[^>]+href=["']([^"']+)["'][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val IMG_SRC_REGEX = Regex(
            """<img[^>]+src=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val SOURCE_SRC_REGEX = Regex(
            """<(?:source|video)[^>]+src=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val CONTENT_URL_REGEX = Regex(
            """<meta[^>]+itemprop=["']contentURL["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val TAG_STRIP_REGEX = Regex("""<[^>]+>""")
        private val EP_NUM_REGEX = Regex("""\b(?:ep\.?|epis[oó]dio|episode)\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)

        private val HTML_ENTITIES = mapOf(
            "&amp;" to "&",
            "&lt;" to "<",
            "&gt;" to ">",
            "&quot;" to "\"",
            "&#39;" to "'",
            "&apos;" to "'",
            "&nbsp;" to " ",
            "&aacute;" to "á", "&agrave;" to "à", "&acirc;" to "â", "&atilde;" to "ã", "&auml;" to "ä",
            "&eacute;" to "é", "&egrave;" to "è", "&ecirc;" to "ê", "&euml;" to "ë",
            "&iacute;" to "í", "&igrave;" to "ì", "&icirc;" to "î", "&iuml;" to "ï",
            "&oacute;" to "ó", "&ograve;" to "ò", "&ocirc;" to "ô", "&otilde;" to "õ", "&ouml;" to "ö",
            "&uacute;" to "ú", "&ugrave;" to "ù", "&ucirc;" to "û", "&uuml;" to "ü",
            "&ccedil;" to "ç",
            "&Aacute;" to "Á", "&Agrave;" to "À", "&Acirc;" to "Â", "&Atilde;" to "Ã", "&Auml;" to "Ä",
            "&Eacute;" to "É", "&Egrave;" to "È", "&Ecirc;" to "Ê", "&Euml;" to "Ë",
            "&Iacute;" to "Í", "&Igrave;" to "Ì", "&Icirc;" to "Î", "&Iuml;" to "Ï",
            "&Oacute;" to "Ó", "&Ograve;" to "Ò", "&Ocirc;" to "Ô", "&Otilde;" to "Õ", "&Ouml;" to "Ö",
            "&Uacute;" to "Ú", "&Ugrave;" to "Ù", "&Ucirc;" to "Û", "&Uuml;" to "Ü",
            "&Ccedil;" to "Ç"
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        val encoded = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
        val searchUrl = "$mainUrl/busca?s=$encoded&submit=Buscar"
        val html = fetchHtml(searchUrl, "$mainUrl/")
        val terms = cleanQuery.lowercase().split(Regex("""\s+""")).filter { it.isNotBlank() }

        val cardResults = SEARCH_ITEM_REGEX.findAll(html)
            .mapNotNull { match ->
                val block = match.groupValues.getOrNull(1).orEmpty()
                val href = LINK_REGEX.findAll(block)
                    .mapNotNull { linkMatch ->
                        val candidate = toAbsoluteUrl(
                            extractor.cleanEscapedText(linkMatch.groupValues.getOrNull(1).orEmpty())
                        )
                        if (candidate != null && !candidate.contains("/download/", ignoreCase = true)) {
                            candidate
                        } else {
                            null
                        }
                    }
                    .firstOrNull() ?: return@mapNotNull null

                if (!href.contains("gashita.info", ignoreCase = true) || extractor.isBlocked(href)) {
                    return@mapNotNull null
                }

                val text = LINK_REGEX.findAll(block)
                    .mapNotNull { linkMatch ->
                        val candidateUrl = toAbsoluteUrl(
                            extractor.cleanEscapedText(linkMatch.groupValues.getOrNull(1).orEmpty())
                        )
                        if (candidateUrl != null && !candidateUrl.contains("/download/", ignoreCase = true)) {
                            cleanText(linkMatch.groupValues.getOrNull(2).orEmpty())
                        } else {
                            null
                        }
                    }
                    .firstOrNull { it.length >= 2 }
                    ?: return@mapNotNull null

                val haystack = "$text $href".lowercase()
                if (!terms.all { haystack.contains(it) }) return@mapNotNull null

                val poster = IMG_SRC_REGEX.find(block)?.groupValues?.getOrNull(1)
                    ?.let { extractor.cleanEscapedText(it) }
                    ?.let { toAbsoluteUrl(it) }

                val dub = detectDubType(text, href)
                val displayTitle = if (dub != null) "$text [$dub]" else text

                newAnimeSearchResponse(displayTitle, href, TvType.Anime) {
                    this.posterUrl = poster
                }
            }
            .distinctBy { it.url }
            .toList()

        if (cardResults.isNotEmpty()) return cardResults

        return LINK_REGEX.findAll(html)
            .mapNotNull { match ->
                val rawHref = extractor.cleanEscapedText(match.groupValues.getOrNull(1).orEmpty())
                val href = toAbsoluteUrl(rawHref) ?: return@mapNotNull null
                if (!href.contains("gashita.info", ignoreCase = true) || extractor.isBlocked(href)) {
                    return@mapNotNull null
                }

                val text = cleanText(match.groupValues.getOrNull(2).orEmpty())
                if (text.length < 2) return@mapNotNull null

                val haystack = "$text $href".lowercase()
                if (!terms.all { haystack.contains(it) }) return@mapNotNull null

                val dub = detectDubType(text, href)
                val displayTitle = if (dub != null) "$text [$dub]" else text

                newAnimeSearchResponse(displayTitle, href, TvType.Anime)
            }
            .distinctBy { it.url }
            .toList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val targetUrl = toAbsoluteUrl(url) ?: url
        val html = fetchHtml(targetUrl, "$mainUrl/")
        if (html.isBlank()) return null

        val rawOgTitle = OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
        val rawPageTitle = TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
        val title = (rawOgTitle ?: rawPageTitle)
            ?.let { cleanText(it) }
            ?.removeSuffix(" - Gashita")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Sem título"

        val sinopseFromDiv = SINOPSE_DIV_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let { cleanText(it) }
            ?.takeIf { it.isNotEmpty() }
        val sinopseFromMeta = META_DESC_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let { cleanText(it) }
            ?.takeIf { it.isNotEmpty() }
        val description = sinopseFromDiv ?: sinopseFromMeta

        val posterUrl = extractor.extractPosterFromHtmlOrUrl(targetUrl, html)
        val entries = extractAllEpisodes(html, targetUrl, posterUrl)
        val dubType = detectDubType(
            title,
            description.orEmpty(),
            entries.joinToString(" ") { "${it.title} ${it.dubType.orEmpty()}" }
        )

        val csEpisodes = entries.map { entry ->
            val epLabel = entry.dubType?.let { "${entry.title} [$it]" } ?: entry.title
            val finalPoster = entry.posterUrl ?: posterUrl
            newEpisode(entry.url) {
                this.name = epLabel
                this.season = entry.season
                this.episode = entry.episode
                this.posterUrl = finalPoster
            }
        }

        return newAnimeLoadResponse(title, targetUrl, TvType.Anime) {
            this.posterUrl = posterUrl
            plot = description ?: "Fonte: $targetUrl"
            if (dubType != null) {
                tags = listOf(dubType)
            }
            addEpisodes(DubStatus.None, csEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val targetUrl = toAbsoluteUrl(data) ?: data
        val html = fetchHtml(targetUrl, "$mainUrl/")
        val dubTag = detectDubType(targetUrl, html)?.let { " [$it]" }.orEmpty()
        val emitted = linkedSetOf<String>()

        val extracted = extractor.extractFromGashita(
            sourceUrl = targetUrl,
            cachedHtml = html,
            sourceName = name,
            labelPrefix = "$name$dubTag",
            emitted = emitted,
            callback = callback
        )
        if (extracted || emitted.isNotEmpty()) return true

        val directUrls = linkedSetOf<String>()
        SOURCE_SRC_REGEX.findAll(html).mapNotNull { it.groupValues.getOrNull(1) }.forEach {
            toAbsoluteUrl(extractor.cleanEscapedText(it))?.let(directUrls::add)
        }
        CONTENT_URL_REGEX.findAll(html).mapNotNull { it.groupValues.getOrNull(1) }.forEach {
            toAbsoluteUrl(extractor.cleanEscapedText(it))?.let(directUrls::add)
        }

        var added = false
        for (mediaUrl in directUrls) {
            if (!emitted.add(mediaUrl)) continue
            val isM3u8 = mediaUrl.contains(".m3u8", ignoreCase = true)
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name$dubTag",
                    url = mediaUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    referer = targetUrl
                    quality = Qualities.Unknown.value
                }
            )
            added = true
        }
        return added
    }

    private fun extractAllEpisodes(
        firstPageHtml: String,
        pageUrl: String,
        fallbackPoster: String?
    ): List<EpisodeEntry> {
        val baseCleanUrl = pageUrl.substringBefore("/page/").trimEnd('/')
        val collected = linkedMapOf<String, EpisodeEntry>()

        extractEpisodesFromHtml(firstPageHtml, fallbackPoster).forEach { ep ->
            collected.putIfAbsent(ep.url, ep)
        }

        val pageNumbers = PAGINATION_PAGE_REGEX.findAll(firstPageHtml)
            .mapNotNull { it.groupValues.getOrNull(2)?.toIntOrNull() }
            .filter { it >= 2 }
            .distinct()
            .sorted()
            .toList()

        for (pageNum in pageNumbers) {
            val pageUrlNext = "$baseCleanUrl/page/$pageNum"
            val nextHtml = runCatching { fetchHtml(pageUrlNext, pageUrl) }.getOrDefault("")
            if (nextHtml.isBlank()) continue
            extractEpisodesFromHtml(nextHtml, fallbackPoster).forEach { ep ->
                collected.putIfAbsent(ep.url, ep)
            }
        }

        return if (collected.isNotEmpty()) {
            collected.values.toList()
        } else {
            listOf(
                EpisodeEntry(
                    title = "Episódio 1",
                    url = pageUrl,
                    season = 1,
                    episode = 1,
                    dubType = detectDubType(pageUrl, firstPageHtml),
                    posterUrl = fallbackPoster
                )
            )
        }
    }

    private fun extractEpisodesFromHtml(
        html: String,
        fallbackPoster: String?
    ): List<EpisodeEntry> {
        val cardEpisodes = EP_ITEM_REGEX.findAll(html)
            .mapNotNull { match ->
                val block = match.groupValues.getOrNull(1).orEmpty()
                val linkMatch = LINK_REGEX.find(block) ?: return@mapNotNull null
                val rawHref = extractor.cleanEscapedText(linkMatch.groupValues.getOrNull(1).orEmpty())
                val href = toAbsoluteUrl(rawHref) ?: return@mapNotNull null
                if (extractor.isBlocked(href)) return@mapNotNull null

                val nomeText = EP_NOME_REGEX.find(block)?.groupValues?.getOrNull(1)
                    ?.let { cleanText(it) }
                    .orEmpty()
                val epBadge = EP_LABEL_REGEX.find(block)?.groupValues?.getOrNull(1)
                    ?.let { cleanText(it) }
                    .orEmpty()
                val linkText = cleanText(linkMatch.groupValues.getOrNull(2).orEmpty())

                val label = nomeText.ifEmpty { linkText }
                val epNum = EP_NUM_REGEX.find("$label $epBadge")?.groupValues?.getOrNull(1)?.toIntOrNull()
                val thumb = IMG_SRC_REGEX.find(block)?.groupValues?.getOrNull(1)
                    ?.let { extractor.cleanEscapedText(it) }
                    ?.let { toAbsoluteUrl(it) }
                    ?: fallbackPoster

                EpisodeEntry(
                    title = label.ifEmpty { "Episódio ${epNum ?: 1}" },
                    url = href,
                    season = 1,
                    episode = epNum,
                    dubType = detectDubType(label, href),
                    posterUrl = thumb
                )
            }
            .distinctBy { it.url }
            .toList()

        if (cardEpisodes.isNotEmpty()) return cardEpisodes

        return LINK_REGEX.findAll(html)
            .mapNotNull { match ->
                val rawHref = extractor.cleanEscapedText(match.groupValues.getOrNull(1).orEmpty())
                val href = toAbsoluteUrl(rawHref) ?: return@mapNotNull null
                if (extractor.isBlocked(href)) return@mapNotNull null
                if (!href.contains("/video/", ignoreCase = true)) return@mapNotNull null

                val label = cleanText(match.groupValues.getOrNull(2).orEmpty())
                val epNum = EP_NUM_REGEX.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()

                EpisodeEntry(
                    title = label.ifEmpty { "Episódio ${epNum ?: 1}" },
                    url = href,
                    season = 1,
                    episode = epNum,
                    dubType = detectDubType(label, href),
                    posterUrl = fallbackPoster
                )
            }
            .distinctBy { it.url }
            .toList()
    }

    private fun decodeHtmlEntities(input: String): String {
        var out = input
        for ((entity, replacement) in HTML_ENTITIES) {
            out = out.replace(entity, replacement)
        }
        out = Regex("""&#(\d+);""").replace(out) { match ->
            match.groupValues.getOrNull(1)?.toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        out = Regex("""&#x([0-9a-fA-F]+);""").replace(out) { match ->
            match.groupValues.getOrNull(1)?.toIntOrNull(16)?.toChar()?.toString() ?: match.value
        }
        return out
    }

    private fun detectDubType(vararg texts: String): String? {
        val joined = texts.joinToString(" ").lowercase()
        val hasDub = Regex("""\b(dub|dublado|dublagem)\b""").containsMatchIn(joined)
        val hasSub = Regex("""\b(sub|legendado|leg|legendada)\b""").containsMatchIn(joined)

        return when {
            hasDub && !hasSub -> "Dublado"
            hasSub && !hasDub -> "Legendado"
            hasDub && hasSub -> "Dub / Leg"
            else -> null
        }
    }

    private fun toAbsoluteUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("javascript:", true) || trimmed.startsWith("#")) {
            return null
        }
        return when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$mainUrl$trimmed"
            else -> "$mainUrl/$trimmed"
        }
    }

    private fun cleanText(raw: String): String =
        decodeHtmlEntities(TAG_STRIP_REGEX.replace(extractor.cleanEscapedText(raw), " "))
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun fetchHtml(urlStr: String, referer: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Referer", referer)
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream ?: return ""
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
}
