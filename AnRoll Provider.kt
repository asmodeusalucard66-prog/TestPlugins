package com.lagradost.cloudstream3.animeproviders

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLDecoder
class AnRollProvider : MainAPI() {
override var mainUrl = "https://anroll.cc"
override var name = "AnRoll"
override val hasMainPage = true
override var lang = "pt-br"
override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
private val defaultHeaders = mapOf(
"User-Agent" to "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
"Referer" to "$mainUrl/"
)

override val mainPage = mainPageOf(
"$mainUrl/episodios/page/" to "Últimos Episódios",
"$mainUrl/animes/page/" to "Animes Recentes",
"$mainUrl/filmes/page/" to "Filmes"
)

override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
val url = "request.datapage/"
val doc = app.get(url, headers = defaultHeaders).document
val items = doc.select("article.item").mapNotNull { it.toSearchResult() }
return newHomePageResponse(request.name, items)
}
override suspend fun search(query: String): List<SearchResponse> {
val url = "mainUrl/?s={query.replace(" ", "+")}"
val doc = app.get(url, headers = defaultHeaders).document
return doc.select("div.result-item article, article.item").mapNotNull { it.toSearchResult() }
}
private fun Element.toSearchResult(): SearchResponse? {
val titleEl = selectFirst("div.data h3 a, div.title a, h3 a") ?: return null
val title = titleEl.text().trim()
val href = fixUrlNull(titleEl.attr("href")) ?: return null
val poster = fixUrlNull(
selectFirst("div.poster img, div.thumbnail img, img")?.let {
it.attr("data-src").ifBlank { it.attr("src") }
}
)

val isDub = title.contains("Dublado", ignoreCase = true)
return newAnimeSearchResponse(title, href, TvType.Anime) {
    this.posterUrl = poster
    addDubStatus(isDub, !isDub)
}
}

override suspend fun load(url: String): LoadResponse? {
val doc = app.get(url, headers = defaultHeaders).document
// Se o usuário abrir direto a URL de um episódio, sobe para a página principal do anime se existir
val parentAnimeUrl = doc.selectFirst("div.pag_episodes a[href*='/animes/'], a.btn-todos")?.attr("href")
val targetDoc = if (url.contains("/episodios/") && !parentAnimeUrl.isNullOrBlank()) {
    app.get(fixUrl(parentAnimeUrl), headers = defaultHeaders).document
} else {
    doc
}

val title = targetDoc.selectFirst("div.sheader div.data h1, h1")?.text()?.trim() ?: return null
val poster = fixUrlNull(
    targetDoc.selectFirst("div.sheader div.poster img, meta[property=og:image]")?.let {
        it.attr("content").ifBlank { it.attr("data-src").ifBlank { it.attr("src") } }
    }
)

val plot = targetDoc.selectFirst("div.wp-content p, div#info p")?.text()?.trim()
val tags = targetDoc.select("div.sgeneros a").map { it.text().trim() }

val episodes = mutableListOf<Episode>()
targetDoc.select("div#seasons div.se-c").forEach { seasonBlock ->
    val seasonNum = seasonBlock.selectFirst("span.se-t")?.text()?.trim()?.toIntOrNull() ?: 1
    seasonBlock.select("ul.episodios li").forEach { epEl ->
        val epLink = epEl.selectFirst("div.episodiotitle a") ?: return@forEach
        val epHref = fixUrlNull(epLink.attr("href")) ?: return@forEach
        val epName = epLink.text().trim()
        val epNumText = epEl.selectFirst("div.numerando")?.text()?.substringAfter("-")?.trim()
        val epNum = epNumText?.toIntOrNull()
        val epThumb = fixUrlNull(epEl.selectFirst("div.imagen img")?.attr("src"))

        episodes.add(
            newEpisode(epHref) {
                this.name = epName
                this.season = seasonNum
                this.episode = epNum
                this.posterUrl = epThumb
            }
        )
    }
}

// Caso seja um link direto de episódio sem lista de temporadas
if (episodes.isEmpty() && url.contains("/episodios/")) {
    episodes.add(
        newEpisode(url) {
            this.name = title
            this.episode = 1
        }
    )
}

return newAnimeLoadResponse(title, url, TvType.Anime) {
    this.posterUrl = poster
    this.plot = plot
    this.tags = tags
    addEpisodes(DubStatus.Subbed, episodes)
}
}

data class DooPlayerResponse(
@JsonProperty("embed_url") val embedUrl: String? = null,
@JsonProperty("type") val type: Any? = null
)
data class BloggerAjaxResponse(
@JsonProperty("status") val status: String? = null,
@JsonProperty("play") val play: List<BloggerVideoSource>? = null
)
data class BloggerVideoSource(
@JsonProperty("src") val src: String? = null,
@JsonProperty("size") val size: Int? = null
)
private inline fun <reified T> String.parseCleanJson(): T? {
val clean = this.substringAfter("{", "").let { if (it.isNotEmpty()) "{$it" else "" }
if (clean.isBlank()) return null
return AppUtils.tryParseJson<T>(clean)
}
override suspend fun loadLinks(
data: String,
isCasting: Boolean,
subtitleCallback: (SubtitleFile) -> Unit,
callback: (ExtractorLink) -> Unit
): Boolean {
val epHeaders = defaultHeaders + ("Referer" to data)
val doc = app.get(data, headers = defaultHeaders).document
val playerOptions = doc.select("li.dooplay_player_option")
if (playerOptions.isEmpty()) return false

playerOptions.amap { option ->
    val post = option.attr("data-post")
    val nume = option.attr("data-nume")
    val type = option.attr("data-type").ifBlank { "tv" }
    val serverLabel = option.selectFirst("span.title")?.text()?.trim() ?: "Fonte \$nume"

    if (post.isBlank() || nume.isBlank() || nume.equals("trailer", ignoreCase = true)) return@amap

    val apiUrl = "mainUrl/wp-json/dooplayer/v2/post/type/nume"
    val rawApiText = app.get(
        apiUrl,
        headers = epHeaders + ("X-Requested-With" to "XMLHttpRequest")
    ).text

    val jsonRes = rawApiText.parseCleanJson<DooPlayerResponse>()
    val embedUrl = fixUrlNull(jsonRes?.embedUrl?.trim()) ?: return@amap

    // Caso 1: Player interno Blogger do AnRoll (/player/?source=...&type=blogger)
    if (embedUrl.contains("anroll.cc/player")) {
        val sourceToken = Regex("""[?&]source=([^&]+)""")
            .find(embedUrl)?.groupValues?.get(1)
            ?.let { URLDecoder.decode(it, "UTF-8") }

        if (!sourceToken.isNullOrBlank()) {
            val ajaxHeaders = mapOf(
                "User-Agent" to defaultHeaders["User-Agent"]!!,
                "Referer" to embedUrl,
                "Origin" to mainUrl,
                "X-Requested-With" to "XMLHttpRequest"
            )

            val rawAjaxText = app.post(
                "\$mainUrl/wp-admin/admin-ajax.php",
                headers = ajaxHeaders,
                data = mapOf(
                    "action" to "decode_blogger_video",
                    "token" to sourceToken
                )
            ).text

            val bloggerRes = rawAjaxText.parseCleanJson<BloggerAjaxResponse>()
            val sources = bloggerRes?.play.orEmpty().filter { !it.src.isNullOrBlank() }

            if (sources.isNotEmpty()) {
                sources.forEach { video ->
                    val q = video.size ?: Qualities.Unknown.value
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "\$name - serverLabel ({q}p)",
                            url = video.src!!,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "\$mainUrl/"
                            this.quality = q
                        }
                    )
                }
                return@amap
            }

            // Fallback idêntico ao getBloggerIframeUrl() do player.html:
            // Base64 decode -> reverse string -> https://www.blogger.com/video.g?token=...
            runCatching {
                val b64 = sourceToken.replace(" ", "+")
                val decoded = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                val realToken = decoded.reversed()
                val bloggerHost = "https://www.blogger.com"
                val bloggerIframe = "bloggerHost/video.g?token=realToken"
                loadExtractor(bloggerIframe, embedUrl, subtitleCallback, callback)
            }
        }
    } else {
        // Caso 2: Qualquer outro player/hoster externo retornado pelo dooplayer
        loadExtractor(embedUrl, data, subtitleCallback, callback)
    }
}
return true
}
}
