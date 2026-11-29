    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        val firstChar = cleanQuery.firstOrNull()?.lowercaseChar() ?: 'a'
        val results = mutableListOf<SearchResponse>()

        val pagesToCheck = listOf(
            "$mainUrl/genero/dublado/",
            "$mainUrl/genero/legendado/",
            "$mainUrl/anime/"
        )

        for (baseUrl in pagesToCheck) {
            for (page in 1..3) {
                try {
                    val pageUrl = if (page == 1) baseUrl else "${baseUrl}page/$page/"
                    val doc = app.get(pageUrl, headers = defaultHeaders).document
                    doc.select("div.items article.item").mapNotNull { it.toSearchResult() }
                        .filter { it.name.contains(cleanQuery, ignoreCase = true) }
                        .forEach { results.add(it) }
                } catch (_: Exception) {
                }
            }
            if (results.isNotEmpty()) break
        }

        if (results.isEmpty() && firstChar in 'a'..'z') {
            try {
                val letterDoc = app.get("$mainUrl/letra/$firstChar/", headers = defaultHeaders).document
                letterDoc.select("div.items article.item, table tbody tr").mapNotNull { row ->
                    val link = row.selectFirst("div.data h3 a, td.bb a, a") ?: return@mapNotNull null
                    val title = link.text().trim()
                    if (!title.contains(cleanQuery, ignoreCase = true)) return@mapNotNull null
                    val href = fixUrl(link.attr("href"))
                    val poster = fixUrlNull(row.selectFirst("img")?.attr("src"))
                    newAnimeSearchResponse(title, href, TvType.Anime) {
                        this.posterUrl = poster
                    }
                }.forEach { results.add(it) }
            } catch (_: Exception) {
            }
        }

        return results.distinctBy { it.url }
    }
