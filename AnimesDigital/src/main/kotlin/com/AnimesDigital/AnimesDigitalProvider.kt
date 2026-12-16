package com.AnimesDigital

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class AnimesDigital : MainAPI() {
    override var mainUrl = "https://animesdigital.org"
    override var name = "AnimesDigital"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie
    )

    private val browserUa =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to browserUa,
        "Referer" to referer,
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private fun originOf(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.getOrNull(1) ?: mainUrl

    private fun normalizeUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val t = raw.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") -> "$mainUrl$t"
            else -> "$mainUrl/$t"
        }
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""\s*[–-]\s*Todos os Epis[oó]dios.*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Todos os Epis[oó]dios.*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^Assistir\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun decodeBase64Flexible(raw: String): String? {
        return try {
            val normalized = raw.trim().replace('-', '+').replace('_', '/')
            if (normalized.isBlank()) return null
            val padLen = (4 - (normalized.length % 4)) % 4
            val padded = normalized + "=".repeat(padLen)
            val decoded = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
            if (decoded.startsWith("http")) decoded else null
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeAnimesDigitalUrl(src: String): String? {
        val afterHost = src.substringAfter("animesdigital.org/", "")
        val b64Part = afterHost.substringBefore("/", "")
        return decodeBase64Flexible(b64Part)
    }

    private fun extractParamDUrl(src: String): String? {
        return try {
            val query = src.substringAfter("?", "")
            if (query.isBlank()) return null
            val dParam = query.split("&").firstOrNull { it.startsWith("d=", ignoreCase = true) } ?: return null
            val encoded = dParam.substringAfter("=", "").trim()
            if (encoded.isBlank()) return null
            val decoded = URLDecoder.decode(encoded, "UTF-8").trim()
            if (decoded.startsWith("http")) decoded else null
        } catch (_: Exception) {
            null
        }
    }

    private fun Element.toAnimeCard(): SearchResponse? {
        val anchor = if (this.tagName() == "a") this else this.selectFirst("a[href]") ?: return null
        val href = normalizeUrl(anchor.attr("href")) ?: return null
        if (!href.contains("/video/") && !href.contains("/anime/")) return null

        val img = this.selectFirst("img") ?: anchor.selectFirst("img")
        val rawTitle = anchor.attr("title").ifBlank {
            this.selectFirst(".title_anime, .title, h2, h3, span")?.text().orEmpty().ifBlank {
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
        "/index" to "Últimos Lançamentos",
        "/animes-dublado" to "Animes Dublados",
        "/animes-legendado" to "Animes Legendados",
        "/desenhos" to "Desenhos"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page > 1) {
            val base = request.data.trimEnd('/')
            if (base == "/index" || base.isEmpty()) "$mainUrl/page/$page/" else "$mainUrl$base/page/$page/"
        } else {
            "$mainUrl${request.data}"
        }

        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select(".itemA, .ani_loop_item, .mItems .mItem, article, a[href*=/video/], a[href*=/anime/]")
            .mapNotNull { it.toAnimeCard() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = baseHeaders()).document

        return doc.select(".itemA, .ani_loop_item, .mItems .mItem, article, a[href*=/video/], a[href*=/anime/]")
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

        val epAnchors = doc.select(".pag_episodes a[href], #episodios a[href], .lista_episodios a[href], a[title*=Episódio], a[title*=Episodio]")
        for (a in epAnchors) {
            val epHref = normalizeUrl(a.attr("href")) ?: continue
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
        val isDub = title.contains("Dublado", ignoreCase = true)
        val isMovie = title.contains("Filme", ignoreCase = true) || sortedEpisodes.size <= 1

        if (sortedEpisodes.isEmpty()) {
            return newAnimeLoadResponse(title, cleanUrl, TvType.AnimeMovie) {
                this.posterUrl = poster
                this.plot = plot
                addEpisodes(if (isDub) DubStatus.Dubbed else DubStatus.Subbed, listOf(newEpisode(cleanUrl) {
                    this.name = "Filme Completo"
                    this.episode = 1
                }))
            }
        }

        return newAnimeLoadResponse(title, cleanUrl, if (isMovie && sortedEpisodes.size == 1) TvType.AnimeMovie else TvType.Anime) {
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
        val doc = try {
            app.get(pageUrl, headers = baseHeaders("$mainUrl/")).document
        } catch (_: Exception) {
            return false
        }

        var found = false
        val seenStreams = mutableSetOf<String>()

        suspend fun emitStream(rawUrl: String, referer: String, label: String, isFhd: Boolean) {
            val clean = normalizeUrl(rawUrl.replace("\\/", "/").replace("&amp;", "&")) ?: return
            if (!seenStreams.add(clean)) return

            val isM3u8 = clean.contains(".m3u8", ignoreCase = true) || clean.contains("m3u8", ignoreCase = true)
            val origin = originOf(referer)
            found = true

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name $label",
                    url = clean,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    this.quality = if (isFhd) Qualities.P1080.value else Qualities.Unknown.value
                    this.headers = mapOf(
                        "User-Agent" to browserUa,
                        "Referer" to referer,
                        "Origin" to origin
                    )
                }
            )
        }

        val mediaRegex = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

        val iframes = doc.select(
            "#blog2 iframe, #blog1 iframe, .pagEpiAbasContainer iframe, " +
            ".player iframe, .tab-video iframe, .post-body iframe, iframe.metaframe"
        )

        for (iframe in iframes) {
            val rawSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }
            var currentUrl = normalizeUrl(rawSrc) ?: continue

            decodeAnimesDigitalUrl(currentUrl)?.let { decoded ->
                currentUrl = decoded
            }

            val isFhd = iframe.parents().any { it.id() == "blog2" } ||
                currentUrl.contains("anivideo.net", ignoreCase = true) ||
                currentUrl.contains("fhd", ignoreCase = true)
            val label = if (isFhd) "Player FHD" else "Player 1"

            extractParamDUrl(currentUrl)?.let { dUrl ->
                val dIsFhd = isFhd || dUrl.contains("1080", ignoreCase = true) || dUrl.contains("fhd", ignoreCase = true)
                emitStream(dUrl, currentUrl, if (dIsFhd) "Player FHD" else label, dIsFhd)
            }

            if (currentUrl.contains(".m3u8", ignoreCase = true) || currentUrl.contains(".mp4", ignoreCase = true)) {
                emitStream(currentUrl, pageUrl, label, isFhd)
            }

            val iframeHeaders = baseHeaders(pageUrl) + mapOf(
                "Origin" to originOf(pageUrl),
                "Sec-Fetch-Dest" to "iframe",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to if (currentUrl.contains("animesdigital", ignoreCase = true)) "same-origin" else "cross-site"
            )

            val iframeHtml = try {
                app.get(currentUrl, headers = iframeHeaders).text.replace("\\/", "/")
            } catch (_: Exception) {
                ""
            }

            if (iframeHtml.isNotBlank()) {
                extractParamDUrl(iframeHtml)?.let { htmlDUrl ->
                    val htmlDIsFhd = isFhd || htmlDUrl.contains("1080", ignoreCase = true) || htmlDUrl.contains("fhd", ignoreCase = true)
                    emitStream(htmlDUrl, currentUrl, if (htmlDIsFhd) "Player FHD" else label, htmlDIsFhd)
                }

                for (m in mediaRegex.findAll(iframeHtml)) {
                    val mediaUrl = m.value
                    val mediaIsFhd = isFhd || mediaUrl.contains("1080", ignoreCase = true) || mediaUrl.contains("fhd", ignoreCase = true)
                    emitStream(mediaUrl, currentUrl, if (mediaIsFhd) "Player FHD" else label, mediaIsFhd)
                }
            }

            val extracted = try {
                loadExtractor(currentUrl, pageUrl, subtitleCallback) { link ->
                    found = true
                    callback.invoke(link)
                }
            } catch (_: Exception) {
                false
            }
            if (extracted) {
                found = true
            }
        }

        return found
    }
}
