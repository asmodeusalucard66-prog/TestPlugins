package com.Tomato

import android.content.Context
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

class TomatoProvider(private val appContext: Context) : MainAPI() {
    override var mainUrl = "https://prod-api.tomatoanimes.com"
    private val edgeUrl = "https://edge.betomato.com"
    override var name = "Tomato"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val appVersion = "1.4.3"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val mapper: ObjectMapper = ObjectMapper()
        .registerKotlinModule()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private fun getActiveToken(): String {
        val raw = TomatoPlugin.getToken(appContext)
        return raw.trim()
            .removePrefix("Bearer ")
            .removePrefix("bearer ")
            .trim()
    }

    // Interceptor alinhado ao fluxo do APK oficial
    private val authInterceptor = Interceptor { chain ->
        val original = chain.request()
        val path = original.url.encodedPath
        val token = getActiveToken()

        val reqBuilder = original.newBuilder()
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", "okhttp/4.11.0")
            .header("request-time", System.currentTimeMillis().toString())

        if (token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $token")
        }

        if (path == "/v2/animes/feed") {
            reqBuilder.header("x-app", appVersion)
        } else {
            reqBuilder.removeHeader("x-app")
        }

        chain.proceed(reqBuilder.build())
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .build()
    }

    private fun executeRequest(
        url: String,
        body: RequestBody? = null
    ): String {
        val builder = Request.Builder().url(url)
        if (body != null) {
            builder.post(body)
        } else {
            builder.get()
        }
        return runCatching {
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
            }
        }.getOrDefault("")
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FeedSectionDto(
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("data") val data: List<FeedAnimeItemDto>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FeedAnimeItemDto(
        @JsonProperty("anime_id") val animeId: Int? = null,
        @JsonProperty("ep_anime_id") val epAnimeId: Int? = null,
        @JsonProperty("anime_name") val animeName: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("anime_cover_url") val animeCoverUrl: String? = null,
        @JsonProperty("cover") val cover: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("image") val image: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchResponseDto(
        @JsonProperty("data") val data: List<FeedAnimeItemDto>? = null,
        @JsonProperty("results") val results: List<FeedAnimeItemDto>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeDetailsContainerDto(
        @JsonProperty("anime_details") val animeDetails: AnimeDetailsDto? = null,
        @JsonProperty("anime_seasons") val animeSeasons: List<AnimeSeasonDto>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeDetailsDto(
        @JsonProperty("anime_id") val animeId: Int? = null,
        @JsonProperty("anime_name") val animeName: String? = null,
        @JsonProperty("anime_description") val animeDescription: String? = null,
        @JsonProperty("anime_cover_url") val animeCoverUrl: String? = null,
        @JsonProperty("anime_banner_url") val animeBannerUrl: String? = null,
        @JsonProperty("anime_genre") val animeGenre: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeSeasonDto(
        @JsonProperty("season_id") val seasonId: Int? = null,
        @JsonProperty("season_name") val seasonName: String? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("season_dubbed") val seasonDubbed: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SeasonEpisodesResponseDto(
        @JsonProperty("data") val data: List<EpisodeItemDto>? = null,
        @JsonProperty("episodes") val episodes: List<EpisodeItemDto>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeItemDto(
        @JsonProperty("ep_id") val epId: Int? = null,
        @JsonProperty("ep_name") val epName: String? = null,
        @JsonProperty("ep_number") val epNumber: Float? = null,
        @JsonProperty("ep_thumbnail") val epThumbnail: String? = null,
        @JsonProperty("dubbed") val dubbed: Boolean? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeInfoDto(
        @JsonProperty("streams") val streams: EpisodeStreamDto? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeStreamDto(
        @JsonProperty("fhd") val fhd: String? = null,
        @JsonProperty("mhd") val mhd: String? = null,
        @JsonProperty("shd") val shd: String? = null
    )

    private fun FeedAnimeItemDto.toSearchResponse(): SearchResponse? {
        val realId = animeId ?: epAnimeId ?: return null
        val realTitle = listOfNotNull(animeName, name, title)
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() } ?: return null
        val realPoster = listOfNotNull(animeCoverUrl, cover, thumbnail, image)
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }

        return newAnimeSearchResponse(realTitle, "$mainUrl/v2/anime/$realId", TvType.Anime) {
            this.posterUrl = realPoster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val raw = executeRequest("$mainUrl/v2/animes/feed")
        if (raw.isBlank()) return null

        val feedListType = mapper.typeFactory.constructCollectionType(
            List::class.java,
            FeedSectionDto::class.java
        )
        val sections: List<FeedSectionDto> = runCatching {
            @Suppress("UNCHECKED_CAST")
            mapper.readValue(raw, feedListType) as List<FeedSectionDto>
        }.getOrDefault(emptyList())

        val lists = sections.mapNotNull { section ->
            val items = section.data.orEmpty().mapNotNull { it.toSearchResponse() }
            if (items.isEmpty()) return@mapNotNull null
            HomePageList(section.title?.ifBlank { "Catálogo" } ?: "Catálogo", items)
        }

        if (lists.isEmpty()) return null
        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val token = getActiveToken()
        val bodyMap = mapOf(
            "token" to token,
            "search" to query.trim(),
            "content_type" to "anime",
            "page" to 0,
            "tags" to emptyList<String>()
        )
        val body = mapper.writeValueAsString(bodyMap).toRequestBody(jsonMediaType)

        val raw = executeRequest("$edgeUrl/v2/content/search", body = body)

        val parsed = runCatching { mapper.readValue(raw, SearchResponseDto::class.java) }.getOrNull()
            ?: return emptyList()
        val rawList = parsed.data ?: parsed.results.orEmpty()
        return rawList.mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val targetUrl = if (url.startsWith("http")) url else "$mainUrl/v2/anime/$url"
        val raw = executeRequest(targetUrl)

        val container = runCatching { mapper.readValue(raw, AnimeDetailsContainerDto::class.java) }.getOrNull()
            ?: return null
        val details = container.animeDetails ?: return null
        val title = details.animeName?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val poster = details.animeCoverUrl?.trim()?.takeIf { it.isNotBlank() }
            ?: details.animeBannerUrl?.trim()?.takeIf { it.isNotBlank() }
        val tags = details.animeGenre
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }

        val token = getActiveToken()
        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()
        val seasons = container.animeSeasons.orEmpty().sortedBy { it.seasonNumber ?: 1 }

        for (season in seasons) {
            val sId = season.seasonId ?: continue
            val sNum = season.seasonNumber ?: 1
            val isSeasonDub = season.seasonDubbed == 1
            var epPage = 0

            while (true) {
                val reqPayload = mapper.writeValueAsString(
                    mapOf(
                        "token" to token,
                        "page" to epPage,
                        "order" to "ASC"
                    )
                ).toRequestBody(jsonMediaType)

                val epRaw = executeRequest("$mainUrl/season/$sId/episodes", body = reqPayload)

                val epRes = runCatching {
                    mapper.readValue(epRaw, SeasonEpisodesResponseDto::class.java)
                }.getOrNull()

                val list = epRes?.data ?: epRes?.episodes.orEmpty()
                if (list.isEmpty()) break

                list.forEach { ep ->
                    val epId = ep.epId ?: return@forEach
                    val epNumInt = ep.epNumber?.toInt()
                    val epObj = newEpisode("$mainUrl/v2/anime/episode/$epId/stream") {
                        this.name = ep.epName?.trim()?.takeIf { it.isNotBlank() }
                            ?: "Episódio ${epNumInt ?: ""}"
                        this.season = sNum
                        this.episode = epNumInt
                        this.posterUrl = ep.epThumbnail
                    }
                    if (isSeasonDub || ep.dubbed == true) {
                        dubEpisodes.add(epObj)
                    } else {
                        subEpisodes.add(epObj)
                    }
                }

                if (list.size < 25) break
                epPage++
            }
        }

        return newAnimeLoadResponse(title, targetUrl, TvType.Anime) {
            this.posterUrl = poster
            this.plot = details.animeDescription
            this.tags = tags
            if (subEpisodes.isNotEmpty()) addEpisodes(DubStatus.Subbed, subEpisodes)
            if (dubEpisodes.isNotEmpty()) addEpisodes(DubStatus.Dubbed, dubEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val targetUrl = if (data.startsWith("http")) data else "$mainUrl/v2/anime/episode/$data/stream"
        val raw = executeRequest(targetUrl)

        val info = runCatching { mapper.readValue(raw, EpisodeInfoDto::class.java) }.getOrNull()
            ?: return false
        val streams = info.streams ?: return false

        val candidates = listOfNotNull(
            streams.fhd?.trim()?.takeIf { it.isNotBlank() }?.let { Triple(it, "1080p", Qualities.P1080.value) },
            streams.mhd?.trim()?.takeIf { it.isNotBlank() }?.let { Triple(it, "720p", Qualities.P720.value) },
            streams.shd?.trim()?.takeIf { it.isNotBlank() }?.let { Triple(it, "480p", Qualities.P480.value) }
        )

        if (candidates.isEmpty()) return false

        candidates.forEach { (streamUrl, label, q) ->
            val linkType = if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "$name - $label",
                    url = streamUrl,
                    type = linkType
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = q
                    this.headers = mapOf(
                        "User-Agent" to "tomato-android",
                        "Referer" to "$mainUrl/"
                    )
                }
            )
        }
        return true
    }
}
