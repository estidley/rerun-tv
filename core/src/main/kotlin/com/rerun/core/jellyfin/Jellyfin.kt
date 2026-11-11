package com.rerun.core.jellyfin

import com.rerun.core.model.MediaItem
import com.rerun.core.model.MediaKind
import com.rerun.core.plex.AudioStream
import com.rerun.core.plex.DynamicRange
import com.rerun.core.plex.PlexParse.languageCode
import com.rerun.core.plex.SubtitleStream
import com.rerun.core.plex.VideoDetails
import kotlinx.serialization.json.*

/** Jellyfin IDs are opaque server IDs; never confuse them with Plex rating keys. */
object Jellyfin {
    val json = Json { ignoreUnknownKeys = true }
    fun objectOf(text: String): JsonObject = json.parseToJsonElement(text).jsonObject
    fun id(value: String): String {
        val raw = value.removePrefix("jf:").replace("-", "")
        require(raw.matches(Regex("[0-9a-fA-F]{32}"))) { "Invalid Jellyfin item ID" }
        return raw.lowercase()
    }
    fun key(value: String) = "jf:${id(value)}"
    fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    fun JsonObject.number(name: String): Long? = (get(name) as? JsonPrimitive)?.longOrNull
    fun JsonObject.flag(name: String) = (get(name) as? JsonPrimitive)?.booleanOrNull == true
    fun JsonObject.array(name: String): List<JsonObject> = (get(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    fun JsonObject.tags(name: String): Set<String> = (get(name) as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    }.toSet()
    fun JsonObject.tmdb() = (get("ProviderIds") as? JsonObject)?.entries?.firstOrNull {
        it.key.equals("Tmdb", true)
    }?.value?.jsonPrimitive?.contentOrNull

    fun item(row: JsonObject, shows: Map<String, JsonObject>, collections: Map<String, Set<String>> = emptyMap()): MediaItem? {
        val kind = when (row.text("Type")) {
            "Movie", "Video" -> MediaKind.MOVIE
            "Episode" -> MediaKind.EPISODE
            "Audio" -> MediaKind.TRACK
            else -> return null
        }
        if (row.flag("IsPlaceHolder") || row.flag("IsVirtualItem") || row.text("LocationType") == "Virtual") return null
        val duration = (row.number("RunTimeTicks") ?: return null) / 10_000
        if (duration <= 0) return null
        val rawId = id(row.text("Id") ?: return null)
        val seriesId = row.text("SeriesId")?.let(::id)
        val show = shows[seriesId]
        val album = row.text("AlbumId")?.let { shows[id(it)] }
        val artist = row.array("ArtistItems").firstOrNull()?.text("Id")?.let { shows[id(it)] }
        val sources = row.array("MediaSources")
        if (sources.isNotEmpty() && sources.all { it.text("Protocol")?.lowercase() !in setOf(null, "file", "http") }) return null
        val source = sources.firstOrNull()
        val streams = source?.array("MediaStreams")?.takeIf { it.isNotEmpty() } ?: row.array("MediaStreams")
        val primaryAudio = streams.firstOrNull { it.text("Type") == "Audio" }
        val studio = if (kind == MediaKind.TRACK) row.text("AlbumArtist") ?: row.tags("Artists").firstOrNull() ?: artist?.text("Name")
            else (show ?: row).array("Studios").firstOrNull()?.text("Name") ?: row.text("SeriesStudio")
        val posterId = when (kind) {
            MediaKind.EPISODE -> seriesId ?: rawId
            MediaKind.TRACK -> row.text("AlbumId")?.let(::id) ?: rawId
            else -> rawId
        }
        return MediaItem(
            key = key(rawId),
            kind = kind,
            title = row.text("Name") ?: "Untitled",
            year = (show?.number("ProductionYear") ?: row.number("ProductionYear") ?: album?.number("ProductionYear"))?.toInt(),
            durationMs = duration,
            genres = row.tags("Genres") + show?.tags("Genres").orEmpty() + album?.tags("Genres").orEmpty() + artist?.tags("Genres").orEmpty(),
            network = if (kind == MediaKind.EPISODE) studio else null,
            studio = studio,
            contentRating = row.text("OfficialRating") ?: show?.text("OfficialRating"),
            showKey = seriesId?.let(::key),
            showTitle = if (kind == MediaKind.TRACK) row.text("Album") else row.text("SeriesName") ?: show?.text("Name"),
            season = row.number("ParentIndexNumber")?.toInt(),
            episode = row.number("IndexNumber")?.toInt(),
            tmdbId = if (kind == MediaKind.EPISODE) show?.tmdb() else row.tmdb(),
            labels = row.tags("Tags") + show?.tags("Tags").orEmpty(),
            collections = collections[rawId].orEmpty() + collections[seriesId].orEmpty(),
            partKey = "/${if (kind == MediaKind.TRACK) "Audio" else "Videos"}/$rawId/stream",
            container = source?.text("Container") ?: row.text("Container"),
            videoCodec = streams.firstOrNull { it.text("Type") == "Video" }?.text("Codec"),
            audioCodec = primaryAudio?.text("Codec"),
            thumb = "/Items/$posterId/Images/Primary",
            language = primaryAudio?.text("Language")?.let(::languageCode),
        )
    }

    fun video(source: JsonObject): VideoDetails {
        val streams = source.array("MediaStreams")
        val defaultAudio = source.number("DefaultAudioStreamIndex")?.toInt()
        val video = streams.firstOrNull { it.text("Type") == "Video" }
        val rangeText = video?.text("VideoRangeType").orEmpty() + video?.text("VideoRange").orEmpty()
        val range = when {
            rangeText.contains("DOVI", true) || video?.number("DvProfile")?.let { it > 0 } == true -> DynamicRange.DOLBY_VISION
            rangeText.contains("HLG", true) -> DynamicRange.HLG
            rangeText.contains("HDR", true) -> DynamicRange.HDR10
            else -> DynamicRange.SDR
        }
        return VideoDetails(range, video?.text("Codec"), video?.number("DvProfile")?.toInt(), rangeText.contains("HDR10", true),
            streams.filter { it.text("Type") == "Audio" }.mapNotNull { s ->
                val index = s.number("Index")?.toInt() ?: return@mapNotNull null
                AudioStream(index, s.text("Language"), s.text("DisplayTitle") ?: s.text("Title") ?: "Audio ${index + 1}",
                    s.text("Codec"), s.number("Channels")?.toInt(), if (defaultAudio != null) index == defaultAudio else s.flag("IsDefault"))
            })
    }

    fun subtitles(itemKey: String, source: JsonObject): List<SubtitleStream> {
        val sourceId = source.text("Id")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) } ?: return emptyList()
        val defaultSubtitle = source.number("DefaultSubtitleStreamIndex")?.toInt()
        return source.array("MediaStreams").filter { it.text("Type") == "Subtitle" }.mapNotNull { s ->
            val index = s.number("Index")?.toInt() ?: return@mapNotNull null
            val codec = s.text("Codec")
            val text = s.flag("IsTextSubtitleStream") || codec?.lowercase() in
                setOf("srt", "subrip", "ass", "ssa", "webvtt", "vtt", "mov_text", "text")
            SubtitleStream(
                index, codec, if (text) "/Videos/${id(itemKey)}/$sourceId/Subtitles/$index/Stream.srt" else null,
                s.text("Language"), if (defaultSubtitle != null) index == defaultSubtitle else s.flag("IsDefault"),
                title = s.text("Title"), forced = s.flag("IsForced"), hearingImpaired = s.flag("IsHearingImpaired"),
                external = s.flag("IsExternal"), playbackCodec = if (text) "srt" else null,
            )
        }
    }
}
