package com.AnimesDigital

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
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

    private val browserUa = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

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

    private fun Element.toAnimeCard(): SearchResponse? {
        val anchor = if (this.tagName() == "a") this else this.selectFirst("a[href]") ?: return null
        val href = normalizeUrl(anchor.attr("href")) ?: return null
        if (!href.contains("/anime/") && !href.contains("/video/")) return null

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
        "/animes-dublado001" to "Animes Dublados",
        "/animes-legendados-online001" to "Animes Legendados",
        "/filmes001" to "Filmes"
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

        val doc = app.get(url, headers = mapOf("User-Agent" to browserUa)).document
        val items = doc.select(".itemA, .ani_loop_item, .mItems .mItem, article, a[href*=/anime/], a[href*=/video/]")
            .mapNotNull { it.toAnimeCard() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = mapOf("User-Agent" to browserUa)).document

        return doc.select(".itemA, .ani_loop_item, .mItems .mItem, article, a[href*=/anime/], a[href*=/video/]")
            .mapNotNull { it.toAnimeCard() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = normalizeUrl(url) ?: return null
        val doc = app.get(cleanUrl, headers = mapOf("User-Agent" to browserUa)).document

        val rawTitle = doc.selectFirst("h1.entry-title, .dados h1, h1, .mHeader h1")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("div.fav")?.attr("data-title")?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: "Sem Título"

        val title = cleanTitle(rawTitle)
        val fallbackImg = doc.selectFirst(".poster img, .boxAnimeCapa img, meta[property=og:image]")
        val fallbackSrc = fallbackImg?.attr("content")?.ifBlank { fallbackImg.attr("src") }
        val poster: String? = normalizeUrl(
            doc.selectFirst("div.fav")?.attr("data-thumb")?.takeIf { it.isNotBlank() } ?: fallbackSrc
        )
        val plot: String? = doc.selectFirst("#sinopse2, .sinopse, .dados p, .entry-content p")?.text()?.trim()

        val episodes = mutableListOf<Episode>()
        val seenUrls = mutableSetOf<String>()

        val epAnchors = doc.select(".lista_episodes .item_ep a[href], .itens_ep .item_ep a[href], .pag_episodes a[href], #episodios a[href], a[title*=Episódio], a[title*=Episodio]")
        for (a in epAnchors) {
            val epHref = normalizeUrl(a.attr("href")) ?: continue
            if (epHref == cleanUrl || epHref.contains("#") || !seenUrls.add(epHref)) continue

            val imgAlt = a.selectFirst("img")?.attr("title").orEmpty().ifBlank { a.selectFirst("img")?.attr("alt").orEmpty() }
            val epText = a.attr("title").ifBlank { imgAlt }.ifBlank { a.text() }.trim()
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
        val doc = app.get(pageUrl, headers = mapOf("User-Agent" to browserUa)).document

        var found = false
        val seenStreams = mutableSetOf<String>()

            suspend fun emitStream(rawUrl: String, referer: String, label: String) {
            val clean = rawUrl.replace("\\/", "/").trim()
            if (clean.isBlank() || !seenStreams.add(clean)) return
            val isM3u8 = clean.contains(".m3u8", ignoreCase = true)
            val isMyWallpaper = clean.contains("mywallpaper-4k-image.net", ignoreCase = true)
            found = true

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name $label",
                    url = clean,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = if (isMyWallpaper) "" else referer
                    this.quality = Qualities.Unknown.value
                    this.headers = if (isMyWallpaper) emptyMap() else mapOf(
                        "User-Agent" to browserUa,
                        "Referer" to referer
                    )
                }
            )
        }


        val mediaRegex = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

        val iframes = doc.select("#player1 iframe[src], #player2 iframe[src], #player iframe[src], #blog2 iframe[src], #blog1 iframe[src], iframe.metaframe[src]")
        for (iframe in iframes) {
            val iframeUrl = normalizeUrl(iframe.attr("src")) ?: continue
            val isFhd = iframe.parents().any { it.id() == "player1" || it.id() == "blog2" } || iframeUrl.contains("anivideo.net")
            val label = if (isFhd) "Player FHD" else "Player 2"

            val iframeHeaders = mapOf(
                "User-Agent" to browserUa,
                "Referer" to "$mainUrl/",
                "Sec-Fetch-Dest" to "iframe",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to if (iframeUrl.contains("animesdigital.")) "same-origin" else "cross-site"
          )
            
            val iframeHtml = try {
            app.get(iframeUrl, headers = iframeHeaders).text.replace("\\/", "/")
          } catch (_: Exception) {
            ""
            }
            
            if (iframeHtml.isNotBlank()) {
            for (m in mediaRegex.findAll(iframeHtml)) {
            emitStream(m.value, "$mainUrl/", label)
            }
            }
            
            if (!found) {
            loadExtractor(iframeUrl, pageUrl, subtitleCallback, callback)
            }
            }
        
            return found
            }
            }
