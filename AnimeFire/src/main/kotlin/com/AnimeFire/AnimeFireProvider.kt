package com.AnimeFire

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder

class AnimeFire : MainAPI() {
    override var mainUrl = "https://animefire.one"
    override var name = "AnimeFire"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie
    )

    private val apiBase = "https://api." + "animefire.one"

    private fun apiHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/"
    )

    data class TitlesDto(
        @JsonProperty("BR") val br: String? = null,
        @JsonProperty("JP") val jp: String? = null,
        @JsonProperty("EN") val en: String? = null
    )

    data class AnimeCardDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("titles") val titles: TitlesDto? = null,
        @JsonProperty("audio") val audio: String? = null,
        @JsonProperty("poster_src") val posterSrc: String? = null,
        @JsonProperty("format") val format: String? = null
    )

    data class HomeSectionDto(
        @JsonProperty("animes") val animes: List<AnimeCardDto>? = null
    )

    data class HomeResponseDto(
        @JsonProperty("data") val data: HomeSectionDto? = null
    )

    data class SearchResponseDto(
        @JsonProperty("data") val data: List<AnimeCardDto>? = null
    )

    data class HeroDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("titles") val titles: TitlesDto? = null,
        @JsonProperty("synopsis") val synopsis: String? = null,
        @JsonProperty("poster_src") val posterSrc: String? = null,
        @JsonProperty("backdrop_src") val backdropSrc: String? = null
    )

    data class EpisodeItemDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("audio") val audio: String? = null,
        @JsonProperty("season") val season: Int? = null,
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("still_src") val stillSrc: String? = null,
        @JsonProperty("synopsis") val synopsis: String? = null
    )

    data class AnimeDetailDataDto(
        @JsonProperty("format") val format: String? = null,
        @JsonProperty("hero") val hero: HeroDto? = null,
        @JsonProperty("episodes") val episodes: List<EpisodeItemDto>? = null
    )

    data class AnimeDetailResponseDto(
        @JsonProperty("data") val data: AnimeDetailDataDto? = null
    )

    data class StreamItemDto(
        @JsonProperty("audio") val audio: String? = null,
        @JsonProperty("is_offline") val isOffline: Boolean? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("qualities") val qualities: List<String>? = null
    )

    data class EpisodeDetailDataDto(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("streams") val streams: List<StreamItemDto>? = null
    )

    data class EpisodeDetailResponseDto(
        @JsonProperty("data") val data: EpisodeDetailDataDto? = null
    )

    private fun AnimeCardDto.toSearchResponse(): SearchResponse? {
        val animeId = this.id?.takeIf { it.isNotBlank() } ?: return null
        val title = this.titles?.br?.takeIf { it.isNotBlank() }
            ?: this.titles?.en?.takeIf { it.isNotBlank() }
            ?: this.titles?.jp?.takeIf { it.isNotBlank() }
            ?: return null

        val isMovie = this.format.equals("movie", ignoreCase = true)
        val itemUrl = "$mainUrl/anime/$animeId"
                val dubStatus = when {
            this.audio?.contains("Dublado", ignoreCase = true) == true &&
            this.audio.contains("Legendado", ignoreCase = true) -> mutableSetOf(DubStatus.Dubbed, DubStatus.Subbed)
            this.audio?.contains("Dublado", ignoreCase = true) == true -> mutableSetOf(DubStatus.Dubbed)
            else -> mutableSetOf(DubStatus.Subbed)
        }

        return newAnimeSearchResponse(title, itemUrl, if (isMovie) TvType.AnimeMovie else TvType.Anime) {
            this.posterUrl = this@toSearchResponse.posterSrc
            this.dubStatus = dubStatus
        }
    }

    override val mainPage = mainPageOf(
        "/animes/lancamentos" to "Lançamentos",
        "/animes?page=" to "Catálogo Geral",
        "/animes?format=movie&page=" to "Filmes de Anime"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val endpoint = if (request.data.endsWith("page=")) {
            "$apiBase${request.data}$page"
        } else {
            "$apiBase${request.data}"
        }

        val items = if (request.data == "/animes/lancamentos") {
            val resp = app.get(endpoint, headers = apiHeaders()).parsedSafe<HomeResponseDto>()
            resp?.data?.animes?.mapNotNull { it.toSearchResponse() }.orEmpty()
        } else {
            val resp = app.get(endpoint, headers = apiHeaders()).parsedSafe<SearchResponseDto>()
            resp?.data?.mapNotNull { it.toSearchResponse() }.orEmpty()
        }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val resp = app.get("$apiBase/animes?q=$encoded", headers = apiHeaders())
            .parsedSafe<SearchResponseDto>()
        return resp?.data?.mapNotNull { it.toSearchResponse() }.orEmpty()
    }

    override suspend fun load(url: String): LoadResponse? {
        val animeId = url.substringAfter("/anime/").substringBefore("?").substringBefore("/").trim()
        if (animeId.isBlank()) return null

        val detail = app.get("$apiBase/anime/$animeId", headers = apiHeaders())
            .parsedSafe<AnimeDetailResponseDto>()?.data ?: return null

        val hero = detail.hero ?: return null
        val title = hero.titles?.br?.takeIf { it.isNotBlank() }
            ?: hero.titles?.en?.takeIf { it.isNotBlank() }
            ?: hero.titles?.jp?.takeIf { it.isNotBlank() }
            ?: "Sem Título"

        val episodes = detail.episodes.orEmpty().mapNotNull { ep ->
            val epId = ep.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val epNum = ep.number ?: 1
            val epSeason = ep.season ?: 1
            val epName = ep.title?.takeIf { it.isNotBlank() } ?: "Episódio $epNum"

            newEpisode("$apiBase/episode/$epId") {
                this.name = epName
                this.season = epSeason
                this.episode = epNum
                this.posterUrl = ep.stillSrc ?: hero.posterSrc
                this.description = ep.synopsis
            }
        }

        val isMovie = detail.format.equals("movie", ignoreCase = true)
        return newAnimeLoadResponse(title, "$mainUrl/anime/$animeId", if (isMovie) TvType.AnimeMovie else TvType.Anime) {
            this.posterUrl = hero.posterSrc
            this.backgroundPosterUrl = hero.backdropSrc
            this.plot = hero.synopsis
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epUrl = if (data.startsWith("http")) data else "$apiBase/episode/$data"
        val epData = app.get(epUrl, headers = apiHeaders())
            .parsedSafe<EpisodeDetailResponseDto>()?.data ?: return false

        var found = false
        for (stream in epData.streams.orEmpty()) {
            if (stream.isOffline == true) continue
            val rawUrl = stream.url?.replace("\\/", "/")?.trim()?.takeIf { it.isNotBlank() } ?: continue

            val audioLabel = when (stream.audio?.lowercase()) {
                "dublado" -> "Dublado"
                "legendado" -> "Legendado"
                else -> stream.audio?.replaceFirstChar { it.uppercase() } ?: "Player"
            }
            val qualityText = stream.qualities?.joinToString("/")?.takeIf { it.isNotBlank() } ?: "HD"

            found = true
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name $audioLabel ($qualityText)",
                    url = rawUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "Referer" to "$mainUrl/",
                        "Origin" to mainUrl
                    )
                }
            )
        }
        return found
    }
}
