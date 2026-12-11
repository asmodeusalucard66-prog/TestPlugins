package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

        private val TITLE_REGEX = Regex(
            """<title[^>]*>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val META_DESC_REGEX = Regex(
            """<meta[^>]+name=["']description["'][^>]+content=["']([^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        private val LINK_REGEX = Regex(
            """<a[^>]+href=["']([^"']+)["'][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val TAG_STRIP_REGEX = Regex("""<[^>]+>""")
        private val SEASON_NUM_REGEX = Regex("""(?:temporada|season|temp\.?|s)\s*0*(\d+)""", RegexOption.IGNORE_CASE)
        private val EP_NUM_REGEX = Regex("""(?:epis[oó]dio|episode|ep\.?|e)\s*0*(\d+)""", RegexOption.IGNORE_CASE)
    }

    override suspend fun search(query: String): List<SearchResponse> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext emptyList()

        val encoded = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
        val searchUrl = "$mainUrl/?s=$encoded"
        val html = fetchHtml(searchUrl, "$mainUrl/")
        val terms = cleanQuery.lowercase().split(Regex("""\s+""")).filter { it.isNotBlank() }

        LINK_REGEX.findAll(html)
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

    override suspend fun load(url: String): LoadResponse? = withContext(Dispatchers.IO) {
        val targetUrl = toAbsoluteUrl(url) ?: url
        val html = fetchHtml(targetUrl, "$mainUrl/")
        if (html.isBlank()) return@withContext null

        val title = TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let { cleanText(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: "Sem título"

        val description = META_DESC_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let { cleanText(it) }
            ?.takeIf { it.isNotEmpty() }

        val posterUrl = extractor.extractPosterFromHtmlOrUrl(targetUrl, html)
        val entries = extractEpisodes(html, targetUrl, posterUrl)
        val dubType = detectDubType(
            title,
            description.orEmpty(),
            entries.joinToString(" ") { "${it.title} ${it.dubType.orEmpty()}" }
        )

        val csEpisodes = entries.map { entry ->
            val epLabel = entry.dubType?.let { "${entry.title} [$it]" } ?: entry.title
            newEpisode(entry.url) {
                name = epLabel
                season = entry.season
                episode = entry.episode
                posterUrl = entry.posterUrl ?: posterUrl
            }
        }

        newAnimeLoadResponse(title, targetUrl, TvType.Anime) {
            posterUrl = posterUrl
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
        val html = withContext(Dispatchers.IO) { fetchHtml(targetUrl, "$mainUrl/") }
        val dubTag = detectDubType(targetUrl, html)?.let { " [$it]" }.orEmpty()
        val emitted = linkedSetOf<String>()

        return extractor.extractFromGashita(
            sourceUrl = targetUrl,
            cachedHtml = html,
            sourceName = name,
            labelPrefix = "$name$dubTag",
            emitted = emitted,
            callback = callback
        )
    }

    private fun extractEpisodes(html: String, pageUrl: String, fallbackPoster: String?): List<EpisodeEntry> {
        val found = LINK_REGEX.findAll(html)
            .mapNotNull { match ->
                val rawHref = extractor.cleanEscapedText(match.groupValues.getOrNull(1).orEmpty())
                val href = toAbsoluteUrl(rawHref) ?: return@mapNotNull null
                if (extractor.isBlocked(href)) return@mapNotNull null

                val label = cleanText(match.groupValues.getOrNull(2).orEmpty())
                val combined = "$label $href"

                val hasEpHint = EP_NUM_REGEX.containsMatchIn(combined) ||
                    combined.contains("episod", ignoreCase = true) ||
                    combined.contains("/ep", ignoreCase = true)

                if (!hasEpHint) return@mapNotNull null

                val season = SEASON_NUM_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val epNum = EP_NUM_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()

                EpisodeEntry(
                    title = label.ifEmpty { "Episódio ${epNum ?: 1}" },
                    url = href,
                    season = season,
                    episode = epNum,
                    dubType = detectDubType(label, href),
                    posterUrl = fallbackPoster
                )
            }
            .distinctBy { it.url }
            .toList()

        return if (found.isNotEmpty()) {
            found
        } else {
            listOf(
                EpisodeEntry(
                    title = "Episódio 1",
                    url = pageUrl,
                    season = 1,
                    episode = 1,
                    dubType = detectDubType(pageUrl, html),
                    posterUrl = fallbackPoster
                )
            )
        }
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
        TAG_STRIP_REGEX.replace(extractor.cleanEscapedText(raw), " ")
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
