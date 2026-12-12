package com.Goyabu

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object GoyabuExtractor {
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val itagQualityMap = mapOf(
        37 to Qualities.P1080.value,
        22 to Qualities.P720.value,
        59 to Qualities.P480.value,
        35 to Qualities.P480.value,
        18 to Qualities.P360.value,
        34 to Qualities.P360.value,
        5 to Qualities.P240.value,
        13 to Qualities.P144.value
    )

    // Prioriza MP4 (18/22/37) antes de FLV/3GP (35/34/5/13)
    private val itagPriority = listOf(37, 22, 18, 59, 35, 34, 5, 13)

    data class StreamCandidate(
        val url: String,
        val itag: Int,
        val quality: Int,
        val mimeType: String
    )

    fun cleanEscaped(raw: String): String {
        val unescapedUnicode = Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) { m ->
            try {
                m.groupValues[1].toInt(16).toChar().toString()
            } catch (_: Exception) {
                ""
            }
        }
        return unescapedUnicode
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .trim()
            .removeSuffix("\\")
            .trim('"', '\'', ',', ']', '}')
    }

    fun decryptBloggerUrl(encrypted: String?): String? {
        if (encrypted.isNullOrBlank()) return null
        return try {
            val cleaned = encrypted.trim().replace('-', '+').replace('_', '/')
            val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).reversed()
        } catch (_: Exception) {
            null
        }
    }

    fun extractBloggerUrlOrToken(html: String): Pair<String?, String?> {
        val tokenRegex = """token=([A-Za-z0-9_\-]+)""".toRegex()

        val directBloggerUrl = Regex("""https?://www\.blogger\.com/video\.g\?token=[A-Za-z0-9_\-]+""")
            .find(html)?.value
        if (!directBloggerUrl.isNullOrBlank()) {
            val tok = tokenRegex.find(directBloggerUrl)?.groupValues?.getOrNull(1)
            return directBloggerUrl to tok
        }

        val playersDataToken = Regex(""""blogger_token"\s*:\s*"([^"]+)"""")
            .find(html)?.groupValues?.getOrNull(1)
        if (!playersDataToken.isNullOrBlank()) {
            return "https://www.blogger.com/video.g?token=$playersDataToken" to playersDataToken
        }

        val encryptedAttr = Regex("""data-blogger-url-encrypted="([^"]+)"""")
            .find(html)?.groupValues?.getOrNull(1)
        val decrypted = decryptBloggerUrl(encryptedAttr)
        if (!decrypted.isNullOrBlank()) {
            val tok = tokenRegex.find(decrypted)?.groupValues?.getOrNull(1)
            val fullUrl = if (decrypted.startsWith("http")) decrypted
            else if (!tok.isNullOrBlank()) "https://www.blogger.com/video.g?token=$tok"
            else null
            return fullUrl to tok
        }

        return null to null
    }

    fun parseStreamsFromBloggerHtml(bloggerHtml: String): List<StreamCandidate> {
        val candidates = mutableListOf<StreamCandidate>()

        val urlPattern =
            """https?://[A-Za-z0-9.\-]+\.googlevideo\.com/videoplayback(?:\\u003d|=)[^"'\s<>\\]+(?:(?:\\u0026|&)[^"'\s<>\\]+)*""".toRegex()

        urlPattern.findAll(bloggerHtml).forEach { match ->
            val cleanedUrl = cleanEscaped(match.value)
            if (!cleanedUrl.contains("googlevideo.com/videoplayback", ignoreCase = true)) return@forEach

            val itag = Regex("""(?:[?&]|\\u0026)itag(?:=|\\u003d)(\d+)""")
                .find(cleanedUrl)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 18

            val mime = Regex("""(?:[?&]|\\u0026)mime(?:=|\\u003d)([^&"'\s\\]+)""")
                .find(cleanedUrl)?.groupValues?.getOrNull(1)
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                ?: if (itag == 18 || itag == 22 || itag == 37) "video/mp4" else "video/x-flv"

            val quality = itagQualityMap[itag] ?: Qualities.Unknown.value
            candidates.add(StreamCandidate(cleanedUrl, itag, quality, mime))
        }

        return candidates
            .distinctBy { "${it.itag}_${it.url.substringBefore("?")}" }
            .sortedBy { cand ->
                val idx = itagPriority.indexOf(cand.itag)
                if (idx == -1) Int.MAX_VALUE else idx
            }
    }

    suspend fun extractVideoLinks(
        episodeUrl: String,
        sourceName: String = "Goyabu",
        labelPrefix: String = "Goyabu",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageHeaders = mapOf(
            "User-Agent" to MOBILE_UA,
            "Referer" to "https://goyabu.io/"
        )

        val episodeHtml = try {
            app.get(episodeUrl, headers = pageHeaders).text
        } catch (_: Exception) {
            return false
        }

        val (bloggerUrl, token) = extractBloggerUrlOrToken(episodeHtml)
        val streamHeaders = mapOf(
            "User-Agent" to MOBILE_UA,
            "Referer" to "https://www.blogger.com/",
            "Origin" to "https://www.blogger.com",
            "Range" to "bytes=0-"
        )

        var emittedAny = false
        val emittedUrls = mutableSetOf<String>()

        // 1. Caminho principal: lê os googlevideo direto do HTML de blogger.com/video.g?token=...
        if (!bloggerUrl.isNullOrBlank()) {
            val bloggerHtml = try {
                app.get(
                    bloggerUrl,
                    headers = mapOf(
                        "User-Agent" to MOBILE_UA,
                        "Referer" to episodeUrl
                    )
                ).text
            } catch (_: Exception) {
                ""
            }

            if (bloggerHtml.isNotBlank()) {
                val streams = parseStreamsFromBloggerHtml(bloggerHtml)
                for (stream in streams) {
                    if (!emittedUrls.add(stream.url)) continue
                    val tagSuffix = when {
                        stream.mimeType.contains("mp4", true) -> "MP4"
                        stream.mimeType.contains("flv", true) -> "FLV"
                        else -> stream.mimeType.substringAfter("/").uppercase()
                    }
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix ($tagSuffix)",
                            url = stream.url,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = stream.quality
                            this.referer = "https://www.blogger.com/"
                            this.headers = streamHeaders
                        }
                    )
                    emittedAny = true
                }
            }
        }

        // 2. Fallback: admin-ajax.php (decode_blogger_video) se não achou no HTML do Blogger
        if (!emittedAny && !token.isNullOrBlank()) {
            val ajaxRaw = try {
                app.post(
                    url = "https://goyabu.io/wp-admin/admin-ajax.php",
                    headers = pageHeaders + mapOf(
                        "Referer" to episodeUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    data = mapOf(
                        "action" to "decode_blogger_video",
                        "token" to token
                    )
                ).text
            } catch (_: Exception) {
                ""
            }

            if (ajaxRaw.isNotBlank()) {
                val streams = parseStreamsFromBloggerHtml(ajaxRaw)
                for (stream in streams) {
                    if (!emittedUrls.add(stream.url)) continue
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix AJAX",
                            url = stream.url,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = stream.quality
                            this.referer = "https://www.blogger.com/"
                            this.headers = streamHeaders
                        }
                    )
                    emittedAny = true
                }
            }
        }

        // 3. Último fallback: batchexecute (WcwnYd)
        if (!emittedAny && !token.isNullOrBlank()) {
            val batchRaw = try {
                val cpn = UUID.randomUUID().toString().replace("-", "").take(16)
                val inner = JSONArray().apply {
                    put(token)
                    put(JSONObject().apply {
                        put("c", "WEB_EMBEDDED_PLAYER")
                        put("cpn", cpn)
                    })
                }.toString()
                val fReq = JSONArray().apply {
                    put(JSONArray().apply {
                        put(JSONArray().apply {
                            put("WcwnYd")
                            put(inner)
                            put(JSONObject.NULL)
                            put("generic")
                        })
                    })
                }.toString()

                app.post(
                    url = "https://www.blogger.com/_/BloggerVideoPlayerUi/data/batchexecute?rpcids=WcwnYd&source-path=%2Fvideo.g&hl=pt-BR&rt=c",
                    headers = mapOf(
                        "User-Agent" to MOBILE_UA,
                        "Referer" to "https://www.blogger.com/",
                        "Origin" to "https://www.blogger.com",
                        "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8"
                    ),
                    data = mapOf("f.req" to fReq)
                ).text
            } catch (_: Exception) {
                ""
            }

            if (batchRaw.isNotBlank()) {
                val streams = parseStreamsFromBloggerHtml(batchRaw)
                for (stream in streams) {
                    if (!emittedUrls.add(stream.url)) continue
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = "$labelPrefix RPC",
                            url = stream.url,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = stream.quality
                            this.referer = "https://www.blogger.com/"
                            this.headers = streamHeaders
                        }
                    )
                    emittedAny = true
                }
            }
        }

        return emittedAny
    }
}
