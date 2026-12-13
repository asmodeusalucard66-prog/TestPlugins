package com.Goyabu

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class Goyabu(override var mainUrl: String = &quot;https://goyabu.io&quot;) : MainAPI() {
    override var name = &quot;Goyabu&quot;
    override var lang = &quot;pt-br&quot;
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val cfKiller = CloudflareKiller()

    private fun headersFor(referer: String = &quot;$mainUrl/&quot;): Map&lt;String, String&gt; = mapOf(
        &quot;Referer&quot; to referer,
        &quot;User-Agent&quot; to USER_AGENT
    )

    override val mainPage = mainPageOf(
        &quot;$mainUrl/genero/dublado/page/&quot; to &quot;Animes Dublados&quot;,
        &quot;$mainUrl/genero/legendado/page/&quot; to &quot;Animes Legendados&quot;,
        &quot;$mainUrl/lancamentos/page/&quot; to &quot;Lançamentos&quot;
    )

    private fun isValidAnimeUrl(href: String): Boolean {
        val clean = href.substringBefore(&quot;?&quot;).substringBefore(&quot;#&quot;).trimEnd(&#x27;/&#x27;)
        return clean.contains(&quot;/anime/&quot;) &amp;&amp; !clean.endsWith(&quot;/anime&quot;)
    }

    private fun extractPoster(root: Element): String? {
        root.selectFirst(&quot;.coverImg&quot;)?.attr(&quot;style&quot;)?.let { style -&gt;
            Regex(&quot;&quot;&quot;url\([&#x27;&quot;]?([^&#x27;&quot;()]+)[&#x27;&quot;]?\)&quot;&quot;&quot;)
                .find(style)?.groupValues?.getOrNull(1)
                ?.takeIf { it.isNotBlank() &amp;&amp; !it.startsWith(&quot;data:&quot;) }
                ?.let { return fixUrl(it) }
        }

        root.selectFirst(&quot;[data-thumb]&quot;)?.attr(&quot;data-thumb&quot;)
            ?.takeIf { it.isNotBlank() &amp;&amp; !it.startsWith(&quot;data:&quot;) }
            ?.let { return fixUrl(it) }

        val imgEl = root.selectFirst(&quot;img.cover, .streamer-poster img, img&quot;)
        val chosen = listOf(
            imgEl?.attr(&quot;data-src&quot;).orEmpty(),
            imgEl?.attr(&quot;data-lazy-src&quot;).orEmpty(),
            imgEl?.attr(&quot;src&quot;).orEmpty()
        ).firstOrNull { it.isNotBlank() &amp;&amp; !it.startsWith(&quot;data:&quot;) }.orEmpty()

        return if (chosen.isNotBlank()) fixUrl(chosen) else null
    }

    private fun parseSearchCard(el: Element): SearchResponse? {
        val linkEl = if (el.tagName() == &quot;a&quot; &amp;&amp; isValidAnimeUrl(el.attr(&quot;href&quot;))) {
            el
        } else {
            el.select(&quot;a[href*=&#x27;/anime/&#x27;]&quot;).firstOrNull { isValidAnimeUrl(it.attr(&quot;href&quot;)) }
                ?: el.selectFirst(&quot;a[href]&quot;)
                ?: return null
        }

        val rawHref = linkEl.attr(&quot;href&quot;)
        if (rawHref.isBlank()) return null

        val href = fixUrl(rawHref)
        if (!isValidAnimeUrl(href)) return null

        val container = if (el.tagName() == &quot;a&quot;) el.parent() ?: el else el
        val rawTitle = container.selectFirst(&quot;h2, h3, h4, .title, .hidden-text, .headTitle, .entry-title&quot;)?.text()
            ?.ifBlank { null }
            ?: linkEl.attr(&quot;title&quot;).ifBlank { null }
            ?: linkEl.selectFirst(&quot;img&quot;)?.attr(&quot;alt&quot;)?.ifBlank { null }
            ?: linkEl.text()
        val title = rawTitle.trim()
        if (title.isBlank()) return null

        val poster = extractPoster(container) ?: extractPoster(linkEl)
        val isDub = container.selectFirst(&quot;.audio-box.dublado, .dublado&quot;) != null ||
            container.text().contains(&quot;Dublado&quot;, ignoreCase = true) ||
            title.contains(&quot;Dublado&quot;, ignoreCase = true)

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            if (poster != null) {
                this.posterUrl = poster
            }
            addDubStatus(dubExist = isDub, subExist = !isDub)
        }
    }

    private fun collectCards(doc: Document): List&lt;SearchResponse&gt; {
        val primary = doc.select(&quot;article, .boxAN, .anime-card, .item, .post, .box_anime, .anime-item&quot;)
            .mapNotNull { el -&gt; parseSearchCard(el) }
            .distinctBy { it.url }

        if (primary.isNotEmpty()) return primary

        return doc.select(&quot;a[href*=&#x27;/anime/&#x27;]&quot;)
            .filter { isValidAnimeUrl(it.attr(&quot;href&quot;)) }
            .mapNotNull { a -&gt; parseSearchCard(a) }
            .distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page &lt;= 1) request.data.removeSuffix(&quot;page/&quot;) else &quot;${request.data}$page/&quot;
        val doc = app.get(
            url = url,
            headers = headersFor(&quot;$mainUrl/&quot;),
            interceptor = cfKiller
        ).document
        return newHomePageResponse(request.name, collectCards(doc))
    }

    override suspend fun search(query: String): List&lt;SearchResponse&gt; {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, &quot;UTF-8&quot;)
        val doc = app.get(
            url = &quot;$mainUrl/?s=$encoded&quot;,
            headers = headersFor(&quot;$mainUrl/&quot;),
            interceptor = cfKiller
        ).document
        return collectCards(doc)
    }

    private fun extractArrayContent(scriptContent: String, arrayName: String): String {
        val match = Regex(&quot;&quot;&quot;\b$arrayName\s*=\s*\[&quot;&quot;&quot;).find(scriptContent) ?: return &quot;&quot;
        val contentStart = match.range.last + 1
        var depth = 1
        var inString = false
        var escapeNext = false
        var i = contentStart
        while (i &lt; scriptContent.length) {
            val c = scriptContent[i]
            when {
                escapeNext -&gt; escapeNext = false
                c == &#x27;\\&#x27; -&gt; escapeNext = true
                c == &#x27;&quot;&#x27; -&gt; inString = !inString
                !inString &amp;&amp; c == &#x27;[&#x27; -&gt; depth++
                !inString &amp;&amp; c == &#x27;]&#x27; -&gt; {
                    depth--
                    if (depth == 0) return scriptContent.substring(contentStart, i)
                }
            }
            i++
        }
        return &quot;&quot;
    }

    private fun extractJsonObjects(jsonArray: String): List&lt;String&gt; {
        val objects = mutableListOf&lt;String&gt;()
        var depth = 0
        var current = StringBuilder()
        var inString = false
        var escapeNext = false
        for (c in jsonArray) {
            when {
                escapeNext -&gt; {
                    current.append(c)
                    escapeNext = false
                }
                c == &#x27;\\&#x27; -&gt; {
                    current.append(c)
                    escapeNext = true
                }
                c == &#x27;&quot;&#x27; -&gt; {
                    current.append(c)
                    inString = !inString
                }
                !inString &amp;&amp; c == &#x27;{&#x27; -&gt; {
                    if (depth == 0) current = StringBuilder(&quot;{&quot;) else current.append(c)
                    depth++
                }
                !inString &amp;&amp; c == &#x27;}&#x27; -&gt; {
                    depth--
                    current.append(c)
                    if (depth == 0) objects.add(current.toString())
                }
                else -&gt; if (depth &gt; 0) current.append(c)
            }
        }
        return objects
    }

    private fun extractJsonValue(json: String, vararg keys: String): String? {
        for (key in keys) {
            Regex(&quot;&quot;&quot;&quot;$key&quot;\s*:\s*&quot;([^&quot;]*)&quot;&quot;&quot;&quot;)
                .find(json)?.groupValues?.getOrNull(1)?.let { return it }
            Regex(&quot;&quot;&quot;&quot;$key&quot;\s*:\s*(\d+)&quot;&quot;&quot;)
                .find(json)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    private fun extractEpisodesFromAllEpisodes(doc: Document): List&lt;Episode&gt; {
        val episodes = mutableListOf&lt;Episode&gt;()
        for (script in doc.select(&quot;script&quot;)) {
            val content = script.html()
            if (!content.contains(&quot;allEpisodes&quot;)) continue
            val arrayContent = extractArrayContent(content, &quot;allEpisodes&quot;)
            if (arrayContent.isBlank()) continue

            extractJsonObjects(arrayContent).forEachIndexed { idx, obj -&gt;
                val epNum = extractJsonValue(obj, &quot;episodio&quot;, &quot;episode&quot;, &quot;number&quot;)
                    ?.toIntOrNull() ?: (idx + 1)
                val rawId = extractJsonValue(obj, &quot;id&quot;, &quot;url&quot;, &quot;link&quot;).orEmpty()
                val epUrl = when {
                    rawId.matches(Regex(&quot;&quot;&quot;^\d+$&quot;&quot;&quot;)) -&gt; &quot;$mainUrl/$rawId&quot;
                    rawId.startsWith(&quot;http&quot;) -&gt; rawId
                    rawId.startsWith(&quot;/&quot;) -&gt; &quot;$mainUrl$rawId&quot;
                    rawId.isNotBlank() -&gt; fixUrl(rawId)
                    else -&gt; return@forEachIndexed
                }
                val epTitle = extractJsonValue(obj, &quot;episode_name&quot;, &quot;title&quot;, &quot;name&quot;)
                    ?.takeIf { it.isNotBlank() } ?: &quot;Episódio $epNum&quot;

                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epTitle
                        this.episode = epNum
                        this.season = 1
                    }
                )
            }
            if (episodes.isNotEmpty()) return episodes
        }
        return episodes
    }

    private fun extractEpisodesFromDom(root: Element, pageUrl: String): List&lt;Episode&gt; {
        val scoped = root.select(&quot;.boxEP a[href], #episodios-player a[href], .episodes-list a[href], .episodios a[href]&quot;)
        val anchors = if (scoped.isNotEmpty()) scoped else root.select(&quot;a[href]&quot;)

        return anchors.mapIndexedNotNull { index, a -&gt;
            val rawEpUrl = a.attr(&quot;href&quot;)
            if (rawEpUrl.isBlank()) return@mapIndexedNotNull null
            val epUrl = fixUrl(rawEpUrl)
            if (epUrl.isBlank() || epUrl == pageUrl || epUrl.contains(&quot;/anime/&quot;)) {
                return@mapIndexedNotNull null
            }

            val isEpLink = Regex(&quot;&quot;&quot;/\d+/?$&quot;&quot;&quot;).containsMatchIn(epUrl) ||
                epUrl.contains(&quot;/episodio&quot;, ignoreCase = true)
            if (!isEpLink) return@mapIndexedNotNull null

            val epNum = a.selectFirst(&quot;.ep-num&quot;)?.text()?.trim()?.toIntOrNull()
                ?: Regex(&quot;&quot;&quot;Epis[oó]dio\s*(\d+)&quot;&quot;&quot;, RegexOption.IGNORE_CASE)
                    .find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex(&quot;&quot;&quot;(\d+)&quot;&quot;&quot;).find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: (index + 1)

            newEpisode(epUrl) {
                this.name = &quot;Episódio $epNum&quot;
                this.episode = epNum
                this.season = 1
            }
        }
    }

    private fun extractAnimeId(doc: Document): String? {
        val htmlText = doc.html()
        return Regex(&quot;&quot;&quot;animePostId\s*=\s*(\d+)&quot;&quot;&quot;).find(htmlText)?.groupValues?.getOrNull(1)
            ?: Regex(&quot;&quot;&quot;anime_id[&quot;&#x27;]?\s*[:=]\s*[&quot;&#x27;]?(\d+)&quot;&quot;&quot;).find(htmlText)?.groupValues?.getOrNull(1)
            ?: Regex(&quot;&quot;&quot;[?&amp;]p=(\d+)&quot;&quot;&quot;).find(
                doc.selectFirst(&quot;link[rel=&#x27;shortlink&#x27;]&quot;)?.attr(&quot;href&quot;).orEmpty()
            )?.groupValues?.getOrNull(1)
    }

    private fun decryptBloggerUrl(encrypted: String): String? {
        val clean = encrypted.trim()
        if (clean.isBlank()) return null
        return try {
            val decoded = String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
            decoded.reversed().takeIf { it.startsWith(&quot;http&quot;) }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractBloggerToken(htmlText: String): String? {
        val patterns = listOf(
            Regex(&quot;&quot;&quot;blogger\.com/video\.g\?token=([A-Za-z0-9_\-\.]+)&quot;&quot;&quot;),
            Regex(&quot;&quot;&quot;&quot;blogger_token&quot;\s*:\s*&quot;([^&quot;]+)&quot;&quot;&quot;&quot;),
            Regex(&quot;&quot;&quot;blogger_token[&#x27;&quot;]?\s*[:=]\s*[&#x27;&quot;]([^&#x27;&quot;]+)[&#x27;&quot;]&quot;&quot;&quot;)
        )
        for (regex in patterns) {
            val match = regex.find(htmlText)?.groupValues?.getOrNull(1)?.trim()
            if (!match.isNullOrBlank()) return match
        }
        return null
    }

    private suspend fun resolvePlayerUrl(episodeUrl: String): String? {
        val uri = URI(episodeUrl)
        val baseUrl = &quot;${uri.scheme}://${uri.host}&quot;
        val pageHeaders = mapOf(
            &quot;Referer&quot; to &quot;$baseUrl/&quot;,
            &quot;User-Agent&quot; to USER_AGENT
        )
        val response = try {
            app.get(
                url = episodeUrl,
                headers = pageHeaders,
                interceptor = cfKiller
            )
        } catch (_: Exception) {
            return null
        }

        val pageHtml = response.text
        val doc = response.document

        Regex(&quot;&quot;&quot;https?://(?:www\.)?blogger\.com/video\.g\?token=[A-Za-z0-9_\-\.]+&quot;&quot;&quot;)
            .find(pageHtml)?.value?.let { return it }

        val token = extractBloggerToken(pageHtml)
        if (!token.isNullOrBlank()) {
            val ajaxResp = try {
                app.post(
                    url = &quot;$baseUrl/wp-admin/admin-ajax.php&quot;,
                    headers = pageHeaders + mapOf(
                        &quot;Referer&quot; to episodeUrl,
                        &quot;X-Requested-With&quot; to &quot;XMLHttpRequest&quot;
                    ),
                    data = mapOf(
                        &quot;action&quot; to &quot;decode_blogger_video&quot;,
                        &quot;token&quot; to token
                    ),
                    interceptor = cfKiller
                ).text
            } catch (_: Exception) {
                &quot;&quot;
            }
            if (ajaxResp.isNotBlank()) {
                return ajaxResp
            }
            return &quot;https://www.blogger.com/video.g?token=$token&quot;
        }

        val encrypted = doc.selectFirst(&quot;[data-blogger-url-encrypted]&quot;)
            ?.attr(&quot;data-blogger-url-encrypted&quot;)
            .orEmpty()
        decryptBloggerUrl(encrypted)?.let { return it }

        return doc.select(&quot;iframe[src]&quot;)
            .map { it.attr(&quot;abs:src&quot;).ifBlank { it.attr(&quot;src&quot;) } }
            .firstOrNull { it.isNotBlank() &amp;&amp; !it.contains(&quot;google&quot;) &amp;&amp; !it.contains(&quot;facebook&quot;) }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(
            url = fixedUrl,
            headers = headersFor(&quot;$mainUrl/&quot;),
            interceptor = cfKiller
        ).document

        val rawTitle = doc.selectFirst(&quot;h1.text-hidden, h1, .headTitle, .title-post&quot;)?.text().orEmpty()
        val title = rawTitle.trim().ifBlank { &quot;Anime&quot; }

        val ogImg = doc.selectFirst(&quot;meta[property=&#x27;og:image&#x27;]&quot;)?.attr(&quot;content&quot;).orEmpty()
        val poster = ogImg.takeIf { it.isNotBlank() }?.let { fixUrl(it) } ?: extractPoster(doc)

        val rawPlot = doc.selectFirst(&quot;.streamer-sinopse .sinopse-full, .streamer-sinopse .sinopse-short&quot;)
            ?.text()?.ifBlank { null }
            ?: doc.selectFirst(&quot;meta[name=&#x27;description&#x27;]&quot;)?.attr(&quot;content&quot;)
            ?: doc.selectFirst(&quot;.streamer-sinopse, .sinopse, .wp-content p&quot;)?.text()
        val plot = rawPlot?.trim()

        val tags = doc.select(&quot;.streamer-categories a, a[href*=&#x27;/generos/&#x27;], a[href*=&#x27;/genero/&#x27;]&quot;)
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val episodes = mutableListOf&lt;Episode&gt;()
        episodes.addAll(extractEpisodesFromAllEpisodes(doc))

        if (episodes.isEmpty()) {
            val animeId = extractAnimeId(doc)
            if (!animeId.isNullOrBlank()) {
                val ajaxDoc = try {
                    app.get(
                        url = &quot;$mainUrl/wp-admin/admin-ajax.php?action=get_anime_episodes&amp;anime_id=$animeId&quot;,
                        headers = headersFor(fixedUrl),
                        interceptor = cfKiller
                    ).document
                } catch (_: Exception) {
                    null
                }
                if (ajaxDoc != null) {
                    episodes.addAll(extractEpisodesFromDom(ajaxDoc, fixedUrl))
                }
            }
        }

        if (episodes.isEmpty()) {
            episodes.addAll(extractEpisodesFromDom(doc, fixedUrl))
        }

        val finalEpisodes = episodes
            .distinctBy { it.data }
            .sortedBy { it.episode }

        val badgeText = doc.select(&quot;.audio-box, .dub, .audio, .tag, .badge, .info, h1&quot;).text()
        val dubStatus = if (
            title.contains(&quot;Dublado&quot;, ignoreCase = true) ||
            badgeText.contains(&quot;Dublado&quot;, ignoreCase = true)
        ) {
            DubStatus.Dubbed
        } else {
            DubStatus.Subbed
        }

        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
            if (poster != null) {
                this.posterUrl = poster
            }
            this.plot = plot
            if (tags.isNotEmpty()) {
                this.tags = tags
            }
            addEpisodes(dubStatus, finalEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -&gt; Unit,
        callback: (ExtractorLink) -&gt; Unit
    ): Boolean {
        val episodeUrl = fixUrl(data)
        val playerPayload = resolvePlayerUrl(episodeUrl) ?: return false
        return GoyabuExtractor.extractFromPlayer(
            playerUrlOrJson = playerPayload,
            episodeUrl = episodeUrl,
            sourceName = name,
            labelPrefix = name,
            callback = callback
        )
    }
}
