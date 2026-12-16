package com.AniTube

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class AniTube : MainAPI() {
    override var mainUrl = "https://www.anitube.zip"
    override var name = "AniTube"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie
    )

    private val browserUa =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private fun baseHeaders(
        referer: String = "$mainUrl/",
        cookie: String? = null
    ): MutableMap<String, String> = mutableMapOf(
        "User-Agent" to browserUa,
        "Referer" to referer,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7"
    ).apply {
        if (!cookie.isNullOrBlank()) put("Cookie", cookie)
    }

    private fun originOf(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.getOrNull(1) ?: mainUrl

    private fun unescapeWebText(raw: String): String {
        return raw
            .replace("\\/", "/")
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
            .replace("\\u002f", "/")
            .replace("\\\"", "\"")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
    }

    private fun normalizeUrl(raw: String?, base: String = mainUrl): String? {
        if (raw.isNullOrBlank()) return null
        val t = unescapeWebText(raw)
            .substringBefore("&quot;")
            .trim()
            .trim('"', '\'', '(', ')', '\\')

        if (t.isBlank() || t.startsWith("javascript:", true) || t.startsWith("data:", true) || t.startsWith("blob:", true)) {
            return null
        }

        val hostBase = Regex("""^(https?://[^/]+)""").find(base)?.groupValues?.getOrNull(1) ?: mainUrl
        return when {
            t.startsWith("http://", true) || t.startsWith("https://", true) -> t
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") -> "$hostBase$t"
            else -> "$hostBase/$t"
        }
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""\s*[–—-]\s*Todos os Epis[oó]dios.*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Todos os Epis[oó]dios.*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^Assistir\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun decodeBase64Flexible(raw: String): String? {
        return try {
            val cleaned = raw.trim().substringBefore("?").substringBefore("&")
            if (cleaned.isBlank()) return null
            val normalized = cleaned.replace('-', '+').replace('_', '/')
            val padLen = (4 - (normalized.length % 4)) % 4
            val padded = normalized + "=".repeat(padLen)
            val decoded = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
            if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) decoded else null
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeEncodedPathUrl(src: String): String? {
        val afterSlash = src.substringAfter("/", "")
        for (part in afterSlash.split("/")) {
            if (part.startsWith("aHR0") && part.length >= 16) {
                decodeBase64Flexible(part)?.let { return it }
            }
        }
        return null
    }

    private fun extractParamDUrl(src: String): String? {
        return try {
            val query = src.substringAfter("?", "")
            if (query.isBlank()) return null
            val dParam = query.split("&").firstOrNull { it.startsWith("d=", ignoreCase = true) } ?: return null
            val encoded = dParam.substringAfter("=", "").trim()
            if (encoded.isBlank()) return null
            val decoded = URLDecoder.decode(encoded, "UTF-8").trim()
            decodeBase64Flexible(decoded) ?: decoded.takeIf { it.startsWith("http", ignoreCase = true) }
        } catch (_: Exception) {
            null
        }
    }

    private fun unpackJs(code: String): String {
        val regex = Regex(
            """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,.*?\)\s*\{\s*.*?\}\s*\(\s*'(.*?)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'(.*?)'\.split\s*\(\s*'\|'\s*\)""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        var current = code
        repeat(2) {
            val match = regex.find(current) ?: return@repeat
            var payload = match.groupValues[1]
            val radix = match.groupValues[2].toIntOrNull() ?: return@repeat
            val count = match.groupValues[3].toIntOrNull() ?: return@repeat
            val symtab = match.groupValues[4].split("|")

            fun toBase(num: Int, base: Int): String {
                if (base <= 1) return num.toString()
                val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                var n = num
                val sb = StringBuilder()
                do {
                    sb.append(chars[n % base])
                    n /= base
                } while (n > 0)
                return sb.reverse().toString()
            }

            for (i in count - 1 downTo 0) {
                val word = symtab.getOrNull(i)
                if (!word.isNullOrEmpty()) {
                    val token = toBase(i, radix)
                    payload = payload.replace(Regex("""\b${Regex.escape(token)}\b"""), Regex.escapeReplacement(word))
                }
            }
            current = current.replace(match.value, payload)
        }
        return current
    }

    private fun isValidMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains("example.com") || lower.contains("localhost") || lower.contains("127.0.0.1")) return false
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".gif")) {
            return false
        }
        return lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains("/videoplayback") || lower.contains("googlevideo.com")
    }

    private fun Element.toAnimeCard(): SearchResponse? {
        val anchor = if (this.tagName() == "a") this else this.selectFirst("a[href]") ?: return null
        val href = normalizeUrl(anchor.attr("href")) ?: return null
        if (!href.contains("/video/") && !href.contains("/anime/")) return null

        val img = this.selectFirst("img") ?: anchor.selectFirst("img")
        val rawTitle = anchor.attr("title").ifBlank {
            this.selectFirst(".epi_loop_nome, .title_anime, .title, h2, h3, span")?.text().orEmpty().ifBlank {
                img?.attr("title").orEmpty().ifBlank {
                    img?.attr("alt").orEmpty().ifBlank { anchor.text() }
                }
            }
        }.trim()

        if (rawTitle.isBlank()) return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = normalizeUrl(
            img?.attr("data-src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        )

        val isDub = title.contains("Dublado", ignoreCase = true)
        val isMovie = title.contains("Filme", ignoreCase = true) || title.contains("Movie", ignoreCase = true)

        return newAnimeSearchResponse(title, href, if (isMovie) TvType.AnimeMovie else TvType.Anime) {
            this.posterUrl = poster
            this.dubStatus = if (isDub) mutableSetOf(DubStatus.Dubbed) else mutableSetOf(DubStatus.Subbed)
        }
    }

    override val mainPage = mainPageOf(
        "/" to "Últimos Lançamentos",
        "/anime" to "Animes",
        "/animes-dublado" to "Animes Dublados"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page > 1) {
            val base = request.data.trimEnd('/')
            if (base.isEmpty()) "$mainUrl/page/$page/" else "$mainUrl$base/page/$page/"
        } else {
            val path = if (request.data == "/") "" else request.data
            "$mainUrl$path"
        }

        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select(".epi_loop_item, .itemA, .ani_loop_item, .mItems .mItem, article, a[href*=/video/], a[href*=/anime/]")
            .mapNotNull { it.toAnimeCard() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = baseHeaders()).document

        return doc.select(".epi_loop_item, .itemA, .ani_loop_item, .mItems .mItem, article, a[href*=/video/], a[href*=/anime/]")
            .mapNotNull { it.toAnimeCard() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = normalizeUrl(url) ?: return null
        val doc = app.get(cleanUrl, headers = baseHeaders()).document

        val rawTitle = doc.selectFirst("h1.entry-title, .dados h1, h1, .mHeader h1")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("div.fav")?.attr("data-title")?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: "Sem Título"

        val title = cleanTitle(rawTitle)
        val fallbackImg = doc.selectFirst(".boxAnimeCapa img, .poster img, meta[property=og:image]")
        val fallbackSrc = fallbackImg?.attr("content")?.ifBlank { fallbackImg.attr("src") }
        val poster: String? = normalizeUrl(
            doc.selectFirst("div.fav")?.attr("data-thumb")?.takeIf { it.isNotBlank() } ?: fallbackSrc
        )
        val plot: String? = doc.selectFirst("#sinopse2, .sinopse, .dados p, .entry-content p")?.text()?.trim()

        val episodes = mutableListOf<Episode>()
        val seenUrls = mutableSetOf<String>()

        val epAnchors = doc.select(
            ".pag_episodes a[href], #episodios a[href], .lista_episodios a[href], " +
            "a[href*=/video/], a[title*=Episódio], a[title*=Episodio]"
        )
        for (a in epAnchors) {
            val epHref = normalizeUrl(a.attr("href"), cleanUrl) ?: continue
            if (epHref == cleanUrl || epHref.contains("#") || !seenUrls.add(epHref)) continue

            val epText = a.attr("title").ifBlank { a.text() }.trim()
            val epNum = Regex("""Epis[oó]dio\s*0*(\d+)""", RegexOption.IGNORE_CASE)
                .find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""0*(\d+)""").find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: (episodes.size + 1)

            episodes.add(
                newEpisode(epHref) {
                    this.name = "Episódio ${epNum.toString().padStart(2, '0')}"
                    this.season = 1
                    this.episode = epNum
                    this.posterUrl = poster
                }
            )
        }

        val sortedEpisodes = episodes.sortedBy { it.episode }
        if (sortedEpisodes.isEmpty()) return null

        val isDub = title.contains("Dublado", ignoreCase = true)
        val isMovie = title.contains("Filme", ignoreCase = true) || title.contains("Movie", ignoreCase = true)

        return newAnimeLoadResponse(
            title,
            cleanUrl,
            if (isMovie && sortedEpisodes.size == 1) TvType.AnimeMovie else TvType.Anime
        ) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(if (isDub) DubStatus.Dubbed else DubStatus.Subbed, sortedEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = normalizeUrl(data) ?: return false
        val pageResp = try {
            app.get(pageUrl, headers = baseHeaders("${originOf(pageUrl)}/"))
        } catch (_: Exception) {
            return false
        }

        val pageCookie = pageResp.headers["Set-Cookie"]
            ?.split(";")?.firstOrNull()?.takeIf { it.isNotBlank() }
        val doc = pageResp.document

        val fhdLinks = mutableListOf<ExtractorLink>()
        val otherLinks = mutableListOf<ExtractorLink>()
        val seenStreams = mutableSetOf<String>()
        val visitedPages = mutableSetOf<String>()

        suspend fun emitStream(
            rawUrl: String,
            referer: String,
            label: String,
            isFhd: Boolean,
            cookie: String? = pageCookie
        ) {
            val clean = normalizeUrl(rawUrl, referer) ?: return
            if (!isValidMediaUrl(clean)) return
            if (!seenStreams.add(clean)) return

            val isGoogleVideo = clean.contains("googlevideo.com", ignoreCase = true) ||
                clean.contains("/videoplayback", ignoreCase = true)
            val isM3u8 = !isGoogleVideo &&
                (clean.contains(".m3u8", ignoreCase = true) || clean.contains("m3u8", ignoreCase = true))

            val effectiveReferer = if (isGoogleVideo) "https://www.blogger.com/" else referer
            val origin = originOf(effectiveReferer)

            val quality = when {
                clean.contains("itag=22") || isFhd -> Qualities.P1080.value
                clean.contains("itag=18") -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }

            val streamHeaders = mutableMapOf(
                "User-Agent" to browserUa,
                "Referer" to effectiveReferer,
                "Origin" to origin
            ).apply {
                if (!cookie.isNullOrBlank() && !isGoogleVideo) put("Cookie", cookie)
            }

            val link = newExtractorLink(
                source = name,
                name = "$name $label",
                url = clean,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = effectiveReferer
                this.quality = quality
                this.headers = streamHeaders
            }

            if (isFhd || clean.contains("itag=22")) fhdLinks.add(link) else otherLinks.add(link)
        }

        val mediaRegex = Regex(
            """https?://[^\s"'<>\\]+?(?:\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?|/videoplayback\?[^\s"'<>\\]+)""",
            RegexOption.IGNORE_CASE
        )
        val fileFieldRegex = Regex(
            """(?:file|src|source|url)\s*[:=]\s*["'](https?://[^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        val iframeSrcRegex = Regex(
            """<iframe[^>]+(?:src|data-src)\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )

        suspend fun processPlayerUrl(rawPlayerUrl: String, referer: String, baseFhd: Boolean, depth: Int) {
            if (depth > 3) return
            var currentUrl = normalizeUrl(rawPlayerUrl, referer) ?: return
            if (originOf(currentUrl) == originOf(pageUrl)) {
                decodeEncodedPathUrl(currentUrl)?.let { currentUrl = it }
            }
            if (!visitedPages.add("$depth|$currentUrl")) return

            val isFhd = baseFhd ||
                currentUrl.contains("anivideo.net", ignoreCase = true) ||
                currentUrl.contains("fhd", ignoreCase = true) ||
                currentUrl.contains("1080", ignoreCase = true)
            val label = if (isFhd) "Player FHD" else "Player 1"

            extractParamDUrl(currentUrl)?.let { dUrl ->
                val dFhd = isFhd || dUrl.contains("1080", ignoreCase = true) || dUrl.contains("fhd", ignoreCase = true)
                emitStream(dUrl, currentUrl, if (dFhd) "Player FHD" else label, dFhd)
            }

            val isProxyWrapper = currentUrl.contains("/aHR0", ignoreCase = true) ||
                currentUrl.contains("/bg.mp4", ignoreCase = true) ||
                currentUrl.contains("api.anivideo.net/cdn/", ignoreCase = true) ||
                currentUrl.contains("api.anivideo.net/file/", ignoreCase = true) ||
                currentUrl.contains("blogger.com/video.g", ignoreCase = true)

            if (!isProxyWrapper && isValidMediaUrl(currentUrl)) {
                emitStream(currentUrl, referer, label, isFhd)
                return
            }

            val resp = try {
                app.get(
                    currentUrl,
                    headers = baseHeaders(referer, pageCookie) + mapOf(
                        "Origin" to originOf(referer),
                        "Sec-Fetch-Dest" to "iframe",
                        "Sec-Fetch-Mode" to "navigate",
                        "Sec-Fetch-Site" to if (originOf(currentUrl).equals(originOf(referer), ignoreCase = true)) {
                            "same-origin"
                        } else {
                            "cross-site"
                        }
                    )
                )
            } catch (_: Exception) {
                return
            }

            val finalUrl = resp.url.ifBlank { currentUrl }
            val respCookie = resp.headers["Set-Cookie"]?.split(";")?.firstOrNull() ?: pageCookie
            val rawHtml = resp.text
            val unpacked = unpackJs(rawHtml)
            val combinedText = unescapeWebText("$rawHtml\n$unpacked")

            extractParamDUrl(combinedText)?.let { htmlDUrl ->
                val htmlFhd = isFhd || htmlDUrl.contains("1080", ignoreCase = true) || htmlDUrl.contains("fhd", ignoreCase = true)
                emitStream(htmlDUrl, finalUrl, if (htmlFhd) "Player FHD" else label, htmlFhd, respCookie)
            }

            for (m in fileFieldRegex.findAll(combinedText)) {
                val candidate = m.groupValues[1]
                val cFhd = isFhd || candidate.contains("1080", ignoreCase = true) || candidate.contains("fhd", ignoreCase = true)
                emitStream(candidate, finalUrl, if (cFhd) "Player FHD" else label, cFhd, respCookie)
            }

            for (m in mediaRegex.findAll(combinedText)) {
                val mediaUrl = m.value
                val mediaFhd = isFhd || mediaUrl.contains("1080", ignoreCase = true) || mediaUrl.contains("fhd", ignoreCase = true)
                emitStream(mediaUrl, finalUrl, if (mediaFhd) "Player FHD" else label, mediaFhd, respCookie)
            }

            val nestedDoc = Jsoup.parse(combinedText, finalUrl)
            val nestedFromDom = nestedDoc.select("iframe[src], iframe[data-src]")
                .mapNotNull { it.attr("src").ifBlank { it.attr("data-src") } }
            val nestedFromRegex = iframeSrcRegex.findAll(combinedText).map { it.groupValues[1] }

            for (nextIframe in (nestedFromDom + nestedFromRegex).distinct()) {
                val resolvedNext = normalizeUrl(nextIframe, finalUrl) ?: continue
                processPlayerUrl(resolvedNext, finalUrl, isFhd, depth + 1)
                try {
                    loadExtractor(resolvedNext, finalUrl, subtitleCallback) { ex ->
                        val exFhd = isFhd || ex.quality >= Qualities.P1080.value ||
                            ex.name.contains("FHD", ignoreCase = true) || ex.name.contains("1080", ignoreCase = true)
                        if (exFhd) fhdLinks.add(ex) else otherLinks.add(ex)
                    }
                } catch (_: Exception) {
                }
            }

            try {
                loadExtractor(finalUrl, pageUrl, subtitleCallback) { ex ->
                    val exFhd = isFhd || ex.quality >= Qualities.P1080.value ||
                        ex.name.contains("FHD", ignoreCase = true) || ex.name.contains("1080", ignoreCase = true)
                    if (exFhd) fhdLinks.add(ex) else otherLinks.add(ex)
                }
            } catch (_: Exception) {
            }
        }

        val initialIframes = doc.select(
            "#blog2 iframe, #blog1 iframe, .pagEpiAbasContainer iframe, " +
            ".player iframe, .tab-video iframe, .post-body iframe, iframe.metaframe"
        )

        for (iframe in initialIframes) {
            val rawSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") } ?: continue
            val isFhd = iframe.parents().any { it.id() == "blog2" }
            processPlayerUrl(rawSrc, pageUrl, isFhd, depth = 0)
        }

        val ordered = fhdLinks + otherLinks
        if (ordered.isEmpty()) return false

        for (link in ordered) {
            callback.invoke(link)
        }
        return true
    }
}
