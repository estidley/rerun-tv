package com.rerun.core.jellyfin

import com.rerun.core.model.MediaKind
import com.rerun.core.plex.DynamicRange
import com.rerun.core.plex.selectSubtitle
import kotlin.test.*

class JellyfinTest {
    private val showId = "11111111111111111111111111111111"
    private val itemId = "22222222222222222222222222222222"
    @Test fun episodeInheritsSeriesAnimeAndFranchiseMetadataAndOriginalYear() {
        val show = Jellyfin.objectOf("""{"Id":"$showId","Type":"Series","Name":"Series","ProductionYear":1999,"Genres":["Anime"],"Tags":["Marvel"],"ProviderIds":{"Tmdb":"123"},"Studios":[{"Name":"Disney Channel"}]}""")
        val row = Jellyfin.objectOf("""{"Id":"$itemId","Type":"Episode","Name":"Episode","ProductionYear":2001,"RunTimeTicks":18000000000,"SeriesId":"$showId","ProviderIds":{"Tmdb":"999"},"ParentIndexNumber":1,"IndexNumber":3}""")
        val item = assertNotNull(Jellyfin.item(row, mapOf(showId to show), mapOf(showId to setOf("Marvel chronology"))))
        assertEquals(MediaKind.EPISODE, item.kind)
        assertEquals(1_800_000L, item.durationMs)
        assertEquals(1999, item.year)
        assertEquals("123", item.tmdbId)
        assertEquals(setOf("Anime"), item.genres)
        assertEquals(setOf("Marvel"), item.labels)
        assertEquals(setOf("Marvel chronology"), item.collections)
        assertEquals("jf:$showId", item.showKey)
        assertEquals("Disney Channel", item.network)
        assertEquals(3, item.episode)
        val channels = com.rerun.core.catalog.Catalog.builtInChannels()
        assertTrue(com.rerun.core.resolve.Resolver.inBase(channels.first { it.id == "toonami" }, item))
        assertTrue(com.rerun.core.resolve.Resolver.inBase(channels.first { it.id == "marvel:tv" }, item))
    }
    @Test fun normalAnimationDoesNotBecomeAnimeAndVirtualOrDurationlessItemsAreExcluded() {
        val row = """{"Id":"$itemId","Type":"Movie","Name":"Cartoon","Genres":["Animation"],"RunTimeTicks":10000000} """
        assertEquals(setOf("Animation"), assertNotNull(Jellyfin.item(Jellyfin.objectOf(row), emptyMap())).genres)
        assertNull(Jellyfin.item(Jellyfin.objectOf(row.replace("10000000", "0")), emptyMap()))
        assertNull(Jellyfin.item(Jellyfin.objectOf(row.replace("\"Type\":\"Movie\"", "\"Type\":\"Movie\",\"IsPlaceHolder\":true")), emptyMap()))
    }
    @Test fun movieAndEpisodeIdsRemainDifferentAndIdsCannotInjectUrls() {
        assertEquals("jf:$showId", Jellyfin.key("11111111-1111-1111-1111-111111111111"))
        assertFailsWith<IllegalArgumentException> { Jellyfin.id("../../Users") }
        assertFailsWith<IllegalArgumentException> { Jellyfin.id("https://elsewhere/") }
    }
    @Test fun languageChannelsUseTheFirstAudioStreamInsteadOfTheAccountPreference() {
        val row = Jellyfin.objectOf("""{"Id":"$itemId","Type":"Movie","Name":"Film","RunTimeTicks":10000000,"MediaSources":[{"Id":"source1","DefaultAudioStreamIndex":2,"MediaStreams":[{"Type":"Audio","Index":1,"Language":"ja"},{"Type":"Audio","Index":2,"Language":"eng"}]}]}""")
        assertEquals("jpn", Jellyfin.item(row, emptyMap())?.language)
    }
    @Test fun musicInheritsAlbumGenreWithoutBecomingVideo() {
        val album = Jellyfin.objectOf("""{"Id":"$showId","Name":"Album","Genres":["Rock"],"ProductionYear":1988}""")
        val row = Jellyfin.objectOf("""{"Id":"$itemId","Type":"Audio","Name":"Track","Album":"Album","AlbumId":"$showId","Artists":["Artist"],"RunTimeTicks":20000000}""")
        val item = assertNotNull(Jellyfin.item(row, mapOf(showId to album)))
        assertEquals(MediaKind.TRACK, item.kind)
        assertEquals(setOf("Rock"), item.genres)
        assertEquals("Artist", item.studio)
        assertEquals("Album", item.showTitle)
        assertTrue(assertNotNull(item.partKey).startsWith("/Audio/"))
    }
    @Test fun hdrAudioAndSubtitlesMapToSharedTrackSelectors() {
        val source = Jellyfin.objectOf("""{"Id":"source1","MediaStreams":[{"Type":"Video","Codec":"hevc","VideoRangeType":"DOVIWithHDR10","DvProfile":7},{"Type":"Audio","Index":1,"Codec":"aac","Language":"eng","IsDefault":true},{"Type":"Subtitle","Index":2,"Codec":"ass","Language":"eng","IsDefault":true,"Title":"Signs","IsForced":true,"IsHearingImpaired":true},{"Type":"Subtitle","Index":3,"Codec":"pgssub","Language":"jpn","IsExternal":true}]}""")
        assertEquals(DynamicRange.DOLBY_VISION, Jellyfin.video(source).range)
        assertEquals(1, Jellyfin.video(source).audio.single().id)
        val subs = Jellyfin.subtitles(itemId, source)
        assertEquals("application/x-subrip", selectSubtitle(subs, "en")?.mimeType)
        assertEquals("ass", subs.first().codec)
        assertEquals("Signs", subs.first().title)
        assertTrue(subs.first().forced && subs.first().hearingImpaired && !subs.first().external)
        assertTrue(subs.last().external)
        assertTrue(assertNotNull(subs.first().key).endsWith("/Subtitles/2/Stream.srt"))
        assertNull(subs.last().mimeType)
        assertEquals(DynamicRange.SDR, Jellyfin.video(Jellyfin.objectOf("""{"MediaStreams":[{"Type":"Video","Codec":"h264","VideoRange":"SDR","DvProfile":0}]}""")).range)
    }
    @Test fun serverDefaultAudioAndSubtitleIndicesOverrideFileDefaultFlags() {
        val source = Jellyfin.objectOf("""{"Id":"source1","DefaultAudioStreamIndex":2,"DefaultSubtitleStreamIndex":4,"MediaStreams":[{"Type":"Audio","Index":1,"IsDefault":true},{"Type":"Audio","Index":2},{"Type":"Subtitle","Index":3,"Codec":"srt","IsDefault":true},{"Type":"Subtitle","Index":4,"Codec":"srt"}]}""")
        assertEquals(2, com.rerun.core.plex.selectAudio(Jellyfin.video(source).audio, "auto")?.id)
        assertEquals(4, selectSubtitle(Jellyfin.subtitles(itemId, source), "auto")?.id)
    }
}
