package com.AnimesDigital

import android.util.Base64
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
        val bloggerRegex = Regex("""https?://[^"'\s<>\\]*blogger\.com/video\.g\?[^"'\s<>\\]+""")

        val iframes = doc.select("iframe[src]")
        for (iframe in iframes) {
            val iframeUrl = normalizeUrl(iframe.attr("src")) ?: continue
            if (iframeUrl.contains("/bg.mp4")) {
                val beforeBg = iframeUrl.substringBefore("/bg.mp4")
                val epIdx = beforeBg.substringAfterLast("/").toIntOrNull() ?: 0
                val withoutIdx = beforeBg.substringBeforeLast("/")
                val b64 = withoutIdx.substringAfter("://").substringAfter("/")

                val blogUrl = try {
                    String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8).trim()
                } catch (_: Exception) {
                    try {
                        String(Base64.decode(b64, Base64.URL_SAFE), Charsets.UTF_8).trim()
                    } catch (_: Exception) {
                        ""
                    }
                }

                if (blogUrl.startsWith("http")) {
                    val blogHtml = try {
                        app.get(blogUrl, headers = mapOf("User-Agent" to browserUa)).text
                    } catch (_: Exception) {
                        ""
                    }

                    val bloggerUrls = bloggerRegex.findAll(blogHtml)
                        .map {
                            it.value
                                .replace("&amp;", "&")
                                .replace("\\/", "/")
                                .replace("draft." + "blogger.com", "www." + "blogger.com")
                        }
                        .toList()

                    val targetBlogger = bloggerUrls.getOrNull(epIdx) ?: bloggerUrls.firstOrNull()
                    if (!targetBlogger.isNullOrBlank()) {
                        if (loadExtractor(targetBlogger, blogUrl, subtitleCallback, callback)) {
                            found = true
                        }
                    }
                }
            } else if (!iframeUrl.contains("anivideo.net")) {
                if (loadExtractor(iframeUrl, pageUrl, subtitleCallback, callback)) {
                    found = true
                }
            }
        }

        return found
    }
}
