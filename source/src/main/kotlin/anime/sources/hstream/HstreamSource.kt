package anime.sources.hstream

import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.HostMethod
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.Quality
import ani.saikou.neo.extension.api.Server
import ani.saikou.neo.extension.api.SourceException
import ani.saikou.neo.extension.api.SourceExtension
import ani.saikou.neo.extension.api.Stream
import ani.saikou.neo.extension.api.StreamFormat
import ani.saikou.neo.extension.api.SubtitleFormat
import ani.saikou.neo.extension.api.SubtitleTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder

/**
 * Hstream (hstream.moe) for Saikou Neo.
 *
 * The site is server-rendered: search results and episode lists are plain HTML. Playing an episode
 * needs a JSON POST to /player/api carrying the page's CSRF token and the episode's hidden id; the
 * reply lists the stream domains and the stream's base path. Each domain serves per-resolution DASH
 * manifests (720, 1080, 2160) with an English .ass subtitle next to them; an older layout serves
 * progressive MP4/WebM files instead.
 */
class HstreamSource : SourceExtension {
    override val siteUrl: String = "$BASE/"

    private lateinit var host: HostServices
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override fun attach(host: HostServices) {
        this.host = host
    }

    override suspend fun servers(episode: Episode): List<Server> {
        val titles = episode.anime.titles
        val targets = TitleMatcher.targets(titles.romaji, titles.english, titles.native, titles.synonyms)
        if (targets.isEmpty()) return emptyList()
        val slug = findSlug(titles.romaji, titles.english, titles.synonyms, targets) ?: return emptyList()
        val episodeUrl = findEpisodeUrl(slug, episode.number) ?: return emptyList()
        val player = fetchPlayer(episodeUrl) ?: return emptyList()
        if (player.domains.isEmpty() || player.streamUrl.isBlank()) return emptyList()
        return player.domains.mapIndexed { index, domain ->
            Server(
                id = listOf(domain, player.streamUrl, episodeUrl).joinToString(SEP),
                name = "Server ${index + 1}",
                edition = Edition.Sub,
                runtime = null,
                qualities = emptyList(),
            )
        }
    }

    override suspend fun stream(server: Server): Stream {
        val parts = server.id.split(SEP, limit = 3)
        if (parts.size != 3) throw SourceException.NotFound("Invalid server")
        val (domain, streamUrl, _) = parts
        val urlBase = "$domain/${streamUrl.trimStart('/')}"
        val headers = mapOf("Referer" to "$BASE/", "Origin" to BASE)

        val qualities = mutableListOf<Quality>()
        for (height in DASH_HEIGHTS) {
            val manifestUrl = "$urlBase/$height/manifest.mpd"
            val response = get(manifestUrl, headers)
            if (response.status in 200..299 && response.body.contains("<MPD", ignoreCase = true)) {
                qualities.add(Quality(height = height, url = manifestUrl, format = StreamFormat.Dash))
            }
        }
        if (qualities.isEmpty()) {
            // Older layout: progressive files.
            for (height in LEGACY_HEIGHTS) {
                val path = if (height == 720) "x264.720p.mp4" else "av1.$height.webm"
                val url = "$urlBase/$path"
                val probe = get(url, headers + ("Range" to "bytes=0-1023"))
                if (probe.status in 200..299) {
                    qualities.add(Quality(height = height, url = url, format = StreamFormat.Progressive))
                }
            }
        }
        if (qualities.isEmpty()) throw SourceException.NotFound("No playable stream found")

        val subtitles = mutableListOf<SubtitleTrack>()
        val subUrl = "$urlBase/eng.ass"
        val subProbe = get(subUrl, headers + ("Range" to "bytes=0-1023"))
        if (subProbe.status in 200..299) {
            subtitles.add(SubtitleTrack(url = subUrl, language = "en", label = "English", format = SubtitleFormat.Ass))
        }
        return Stream(
            qualities = qualities.sortedByDescending { it.height },
            subtitles = subtitles,
            headers = mapOf("Referer" to "$BASE/"),
        )
    }

    // ============================== Search ==============================

    private suspend fun findSlug(
        romaji: String,
        english: String?,
        synonyms: List<String>,
        targets: List<String>,
    ): String? {
        val candidates = LinkedHashMap<String, String>() // slug -> title
        for (query in TitleMatcher.queries(romaji, english, synonyms)) {
            val res = get("$BASE/search?search=${encode(query)}&page=1&order=view-count")
            if (res.status !in 200..299) continue
            for (item in parseSearchResults(res.body)) {
                candidates.putIfAbsent(item.first, item.second)
            }
            if (candidates.values.any { TitleMatcher.best(listOf(it), targets) >= 100 }) break
        }
        if (candidates.isEmpty()) return null
        val scored =
            candidates.entries
                .map { Triple(it.key, TitleMatcher.best(listOf(it.value), targets), it.value) }
                .sortedByDescending { it.second }
        val top = scored.first()
        return if (top.second >= MIN_SCORE) top.first else null
    }

    private fun parseSearchResults(html: String): List<Pair<String, String>> {
        val doc = Jsoup.parse(html, BASE)
        val out = LinkedHashMap<String, String>()
        for (a in doc.select("a[href*=/hentai/]")) {
            val href = a.attr("href")
            val path = runCatching { URI(href).path }.getOrNull() ?: href
            val match = SHOW_PATH.find(path.trimEnd('/')) ?: continue
            val slug = match.groupValues[1]
            val img = a.selectFirst("img[alt]") ?: continue
            val title = EPISODE_SUFFIX.replace(img.attr("alt"), "").trim()
            if (title.isNotBlank()) out.putIfAbsent(slug, title)
        }
        return out.entries.map { it.key to it.value }
    }

    private suspend fun findEpisodeUrl(
        slug: String,
        number: Int,
    ): String? {
        val res = get("$BASE/hentai/$slug/")
        if (res.status !in 200..299) return null
        val doc = Jsoup.parse(res.body, "$BASE/")
        val prefix = "/hentai/$slug-"
        for (a in doc.select("a[href*=/hentai/$slug-]")) {
            val path = runCatching { URI(a.attr("href")).path }.getOrNull() ?: continue
            val trimmed = path.trimEnd('/')
            if (!trimmed.startsWith(prefix)) continue
            val num = trimmed.removePrefix(prefix).toFloatOrNull() ?: continue
            if (num == number.toFloat()) return "$BASE$trimmed"
        }
        return null
    }

    private suspend fun fetchPlayer(episodeUrl: String): PlayerInfo? {
        val page = get(episodeUrl)
        if (page.status !in 200..299) return null
        val doc = Jsoup.parse(page.body, episodeUrl)
        val episodeId = doc.selectFirst("input#e_id")?.attr("value")?.takeIf { it.isNotBlank() } ?: return null
        val token = doc.selectFirst("input[name=_token]")?.attr("value")?.takeIf { it.isNotBlank() } ?: return null
        val body = buildJsonObject { put("episode_id", episodeId) }.toString()
        val res =
            host.http(
                HostRequest(
                    url = "$BASE/player/api",
                    method = HostMethod.Post,
                    headers =
                        mapOf(
                            "Content-Type" to "application/json",
                            "Accept" to "application/json, text/plain, */*",
                            "X-Requested-With" to "XMLHttpRequest",
                            "X-CSRF-TOKEN" to token,
                            "Origin" to BASE,
                            "Referer" to episodeUrl,
                        ),
                    body = body,
                    contentType = "application/json",
                ),
            )
        if (res.status == 419) throw SourceException.Blocked("CSRF token rejected")
        failOnError(res)
        val root = parseJson(res.body) as? JsonObject ?: return null
        val streamUrl = root.string("stream_url") ?: return null
        val domains =
            (root["stream_domains"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        return PlayerInfo(streamUrl, domains)
    }

    // ============================== Plumbing ==============================

    private suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): HostResponse = host.http(HostRequest(url = url, headers = headers))

    private fun failOnError(response: HostResponse) {
        when {
            response.status == 404 -> throw SourceException.NotFound()
            response.status == 403 -> throw SourceException.Blocked()
            response.status == 429 -> throw SourceException.RateLimited()
            response.status >= 500 -> throw SourceException.SourceDown("HTTP ${response.status}")
            response.status !in 200..299 -> throw SourceException.SourceDown("HTTP ${response.status}")
        }
    }

    private fun parseJson(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class PlayerInfo(
        val streamUrl: String,
        val domains: List<String>,
    )

    private companion object {
        const val BASE = "https://hstream.moe"
        const val SEP = "\u0000"
        const val MIN_SCORE = 50

        val DASH_HEIGHTS = listOf(1080, 720, 2160)
        val LEGACY_HEIGHTS = listOf(720, 1080, 2160)

        val SHOW_PATH = Regex("^/hentai/([a-z0-9-]+?)(?:-\\d+(?:\\.\\d+)?)?$", RegexOption.IGNORE_CASE)
        val EPISODE_SUFFIX = Regex("\\s*(?:[-–—]\\s*|\\bEpisode\\s*)\\d+(?:\\.\\d+)?\\s*$", RegexOption.IGNORE_CASE)
    }
}
