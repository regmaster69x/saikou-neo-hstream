package anime.sources.hstream

import ani.saikou.neo.extension.api.Anime
import ani.saikou.neo.extension.api.AnimeIds
import ani.saikou.neo.extension.api.AnimeTitles
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.ExtractionRequest
import ani.saikou.neo.extension.api.ExtractionResult
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.StreamFormat
import ani.saikou.neo.extension.api.SubtitleFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HstreamSourceTest {
    private class FakeHost(private val handler: (HostRequest) -> HostResponse) : HostServices {
        override suspend fun http(request: HostRequest): HostResponse = handler(request)

        override suspend fun extract(request: ExtractionRequest): ExtractionResult = error("Not used")
    }

    private val episode =
        Episode(
            anime =
                Anime(
                    ids = AnimeIds(anilist = 1, mal = null, anidb = null, kitsu = null),
                    titles = AnimeTitles(romaji = "Test Show", english = null, native = null, synonyms = emptyList()),
                    season = null,
                    year = null,
                ),
            number = 1,
        )

    private val searchHtml =
        """
        <html><body><div class="flex items-center justify-center">
        <div class="group w-full p-1"><a href="https://hstream.moe/hentai/test-show-3"><img alt="Test Show - 3" src="/images/x.webp"></a></div>
        <div class="group w-full p-1"><a href="https://hstream.moe/hentai/test-show-1"><img alt="Test Show - 1" src="/images/x.webp"></a></div>
        </div></body></html>
        """.trimIndent()

    private val showHtml =
        """
        <html><body><h1>Test Show</h1>
        <a href="https://hstream.moe/hentai/test-show-1">Ep 1</a>
        <a href="https://hstream.moe/hentai/test-show-2">Ep 2</a>
        </body></html>
        """.trimIndent()

    private val episodeHtml =
        """
        <html><body>
        <input id="e_id" type="hidden" value="77" />
        <input type="hidden" name="_token" value="tok123" />
        </body></html>
        """.trimIndent()

    private fun host(): FakeHost =
        FakeHost { request ->
            val url = request.url
            when {
                url.contains("/search?search=") -> HostResponse(200, body = searchHtml)
                url == "https://hstream.moe/hentai/test-show/" -> HostResponse(200, body = showHtml)
                url == "https://hstream.moe/hentai/test-show-1" -> HostResponse(200, body = episodeHtml)
                url == "https://hstream.moe/player/api" ->
                    HostResponse(
                        200,
                        body = """{"stream_url":"2024/Test/E01","stream_domains":["https://d1.test","https://d2.test"]}""",
                    )
                url == "https://d1.test/2024/Test/E01/1080/manifest.mpd" -> HostResponse(200, body = "<MPD></MPD>")
                url == "https://d1.test/2024/Test/E01/720/manifest.mpd" -> HostResponse(200, body = "<MPD></MPD>")
                url == "https://d1.test/2024/Test/E01/eng.ass" -> HostResponse(200, body = "[Script Info]")
                else -> HostResponse(404)
            }
        }

    @Test
    fun findsServersAndDashQualities() =
        runTest {
            val source = HstreamSource()
            source.attach(host())
            val servers = source.servers(episode)
            assertEquals(2, servers.size)
            assertEquals("Server 1", servers.first().name)
            assertEquals(Edition.Sub, servers.first().edition)

            val stream = source.stream(servers.first())
            assertEquals(listOf(1080, 720), stream.qualities.map { it.height })
            assertTrue(stream.qualities.all { it.format == StreamFormat.Dash })
            assertEquals("https://d1.test/2024/Test/E01/1080/manifest.mpd", stream.qualities.first().url)
            assertEquals(1, stream.subtitles.size)
            assertEquals(SubtitleFormat.Ass, stream.subtitles.first().format)
            assertEquals("https://d1.test/2024/Test/E01/eng.ass", stream.subtitles.first().url)
        }

    @Test
    fun titleMatchingScores() {
        assertEquals(100, TitleMatcher.score("Test Show", "test show"))
        assertTrue(TitleMatcher.score("Another Show", "Test Show") < 50)
    }
}
