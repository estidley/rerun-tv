package com.rerun.tv.data

import com.rerun.core.jellyfin.Jellyfin
import com.rerun.core.jellyfin.Jellyfin.objectOf
import com.rerun.core.jellyfin.Jellyfin.text
import com.rerun.core.jellyfin.Jellyfin.number
import com.rerun.core.plex.PlaybackPlan
import com.rerun.core.plex.TokenRedaction
import com.rerun.tv.player.prepareJellyfin
import com.rerun.tv.player.jellyfinPlaybackMetadata
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class JellyfinApiTest {
    private val movieId = "22222222222222222222222222222222"
    private val userId = "33333333333333333333333333333333"
    private fun settings(base: String): Settings = mock(Settings::class.java).apply {
        `when`(isJellyfin).thenReturn(true)
        `when`(mediaService).thenReturn(MediaService.JELLYFIN)
        `when`(pinnedServerBase()).thenReturn(base)
        `when`(clientId).thenReturn("rerun-test-device")
        `when`(accountToken).thenReturn("test-placeholder-only")
        `when`(jellyfinUserId).thenReturn(userId)
    }
    @Test fun proxyBasePathsAndTokenRemovalCannotEscapeTheSelectedServer() {
        val base = "https://example.com/jellyfin"
        assertEquals("$base/Items", JellyfinApi.url(base, "/Items"))
        assertEquals("$base/Items", JellyfinApi.url(base, "/jellyfin/Items"))
        assertEquals("$base/Items?x=1", JellyfinApi.url(base, "Items?api_key=test-only&x=1"))
        assertFalse(JellyfinApi.trusted(base, "https://example.com/other/Items".toHttpUrl()))
        assertFalse(JellyfinApi.trusted(base, "https://example.com:444/jellyfin/Items".toHttpUrl()))
        try { JellyfinApi.url(base, "https://elsewhere.example/Items"); fail() } catch (_: IllegalArgumentException) { }
        try { JellyfinApi.url(base, "https://name:password@example.com/jellyfin/Items"); fail() } catch (_: IllegalArgumentException) { }
        try { JellyfinApi.normalizeBase("http://remote.example"); fail() } catch (_: IllegalArgumentException) { }
        try { JellyfinApi.normalizeBase("https://name:password@example.com"); fail() } catch (_: IllegalArgumentException) { }
        assertEquals("a.m3u8?x=1&y=2", TokenRedaction.stripQuery("a.m3u8?api_key=test&x=1&X-Emby-Token=another&y=2"))
    }
    @Test fun transportUsesJellyfinHeadersAndStripsThemOnCrossOriginRedirects() = runBlocking {
        JellyfinTestServer { JellyfinTestServer.Reply() }.use { target ->
            JellyfinTestServer { JellyfinTestServer.Reply(code = 302, headers = mapOf("Location" to target.base + "/outside")) }.use { source ->
                val settings = settings(source.base + "/jellyfin")
                val api = JellyfinApi(settings, plexHttpClient(settings))
                assertEquals("{}", api.request(source.base + "/jellyfin", "/Items"))
                assertEquals("test-placeholder-only", source.requests.single().headers["x-emby-token"])
                assertNull(source.requests.single().headers["x-plex-token"])
                assertNull(target.requests.single().headers["x-emby-token"])
                assertNull(target.requests.single().headers["authorization"])
            }
        }
    }
    @Test fun libraryImportKeepsSeriesTmdbAndCollectionMembership() = runBlocking {
        val showId = "11111111111111111111111111111111"
        val boxId = "44444444444444444444444444444444"
        val libraryId = "55555555555555555555555555555555"
        JellyfinTestServer { req ->
            val body = when {
                "IncludeItemTypes=BoxSet" in req.path -> """{"Items":[{"Id":"$boxId","Name":"Marvel","Type":"BoxSet"}],"TotalRecordCount":1}"""
                "ParentId=$boxId" in req.path -> """{"Items":[{"Id":"$showId","Type":"Series"}],"TotalRecordCount":1}"""
                else -> """{"Items":[{"Id":"$showId","Type":"Series","Name":"Show","Genres":["Anime"],"ProviderIds":{"Tmdb":"42"}},{"Id":"$movieId","Type":"Episode","Name":"Episode","SeriesId":"$showId","RunTimeTicks":18000000000}],"TotalRecordCount":2}"""
            }
            JellyfinTestServer.Reply(body)
        }.use { server ->
            val settings = settings(server.base)
            `when`(settings.serverBase()).thenReturn(server.base)
            val api = JellyfinApi(settings, plexHttpClient(settings))
            val items = api.catalog(listOf(com.rerun.core.plex.Section(libraryId, "show", "TV")), false) {}
            assertEquals("42", items.single().tmdbId)
            assertEquals(setOf("Anime"), items.single().genres)
            assertEquals(setOf("Marvel"), items.single().collections)
            assertTrue(server.requests.all { it.method == "GET" })
        }
    }
    @Test fun partialLibraryResponseFailsRatherThanReplacingTheCatalogWithEmptyData() = runBlocking {
        JellyfinTestServer { JellyfinTestServer.Reply("""{"Items":[],"TotalRecordCount":12}""") }.use { server ->
            val settings = settings(server.base)
            `when`(settings.serverBase()).thenReturn(server.base)
            try { JellyfinApi(settings, plexHttpClient(settings)).rows(types = "Movie") { _, _, _ -> }; fail() }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun directAndTranscodedPlaybackUseOffsetsAndNeverSendHistoryReports() = runBlocking {
        val source = """{"Id":"source1","MediaStreams":[{"Type":"Video","Codec":"h264","VideoRangeType":"SDR"},{"Type":"Audio","Index":1,"Codec":"aac","Language":"eng","IsDefault":true}]}"""
        for (transcode in listOf(false, true)) JellyfinTestServer { req ->
            JellyfinTestServer.Reply(when {
                req.method == "DELETE" -> ""
                "PlaybackInfo" in req.path -> """{"PlaySessionId":"test-session","MediaSources":[{"Id":"source1","SupportsDirectPlay":${!transcode},"TranscodingUrl":"/Videos/$movieId/master.m3u8?api_key=test-placeholder-only"}]}"""
                else -> """{"Id":"$movieId","MediaSources":[$source]}"""
            })
        }.use { server ->
            val settings = settings(server.base)
            `when`(settings.serverBase()).thenReturn(server.base)
            `when`(settings.audioLanguageValue()).thenReturn("auto")
            `when`(settings.hdrModeValue()).thenReturn("AUTO")
            val api = JellyfinApi(settings, plexHttpClient(settings))
            val media = requireNotNull(Jellyfin.item(objectOf("""{"Id":"$movieId","Type":"Movie","Name":"Movie","RunTimeTicks":18000000000}"""), emptyMap()))
            val metadata = jellyfinPlaybackMetadata(media.key, api.item(media.key))
            val prepared = prepareJellyfin(api, userId, server.base, media, 90_000,
                metadata, metadata.video.audio.single(), null, sdr = false, audioFallback = transcode)
            if (transcode) assertFalse((prepared.plan as PlaybackPlan.Transcoded).url.contains("api_key"))
            else assertEquals(90_000L, (prepared.plan as PlaybackPlan.Direct).startMs)
            val posted = objectOf(server.requests.first { it.method == "POST" }.body)
            assertEquals(900_000_000L, posted.number("StartTimeTicks"))
            api.stopEncoding(server.base, "test-placeholder-only", requireNotNull(prepared.playSession))
            assertTrue(server.requests.last().path.contains("PlaySessionId=test-session"))
            assertTrue(server.requests.none { it.path.contains("Sessions/") || it.path.contains("PlayingItems") || it.path.contains("PlayedItems") || it.path.contains("UserData") })
        }
    }
}
