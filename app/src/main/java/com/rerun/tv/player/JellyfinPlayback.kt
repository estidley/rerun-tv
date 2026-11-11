package com.rerun.tv.player

import com.rerun.core.jellyfin.Jellyfin
import com.rerun.core.jellyfin.Jellyfin.text
import com.rerun.core.jellyfin.Jellyfin.flag
import com.rerun.core.jellyfin.Jellyfin.array
import com.rerun.core.model.MediaItem
import com.rerun.core.model.MediaKind
import com.rerun.core.plex.*
import com.rerun.tv.data.JellyfinApi
import kotlinx.serialization.json.*

internal data class JellyfinPlayback(
    val plan: PlaybackPlan,
    val playSession: String?,
)

internal fun jellyfinPlaybackMetadata(itemKey: String, metadata: JsonObject): PlaybackMetadata {
    val source = metadata.array("MediaSources").firstOrNull { !it.flag("IsInfiniteStream") }
        ?: error("Jellyfin did not return a playable media source")
    return PlaybackMetadata(Jellyfin.video(source), Jellyfin.subtitles(itemKey, source),
        requireNotNull(source.text("Id")) { "Jellyfin media source has no ID" })
}

/** Negotiates streams without playback reports. Server jobs are closed separately by their own ID. */
internal suspend fun prepareJellyfin(
    api: JellyfinApi, userId: String, base: String, item: MediaItem, offset: Long,
    metadata: PlaybackMetadata, audio: AudioStream?, subtitle: SubtitleStream?,
    sdr: Boolean, audioFallback: Boolean,
): JellyfinPlayback {
    val sourceId = requireNotNull(metadata.jellyfinSourceId)
    val forceVideo = sdr || (subtitle != null && subtitle.mimeType == null)
    val force = forceVideo || audioFallback || metadata.video.audio.size > 1
    val music = item.kind == MediaKind.TRACK
    val codec = if (sdr) "h264" else "h264,hevc,vp9,av1,mpeg2video"
    val profile = buildJsonObject {
        put("Name", "Rerun Android TV")
        put("MaxStreamingBitrate", 120_000_000)
        putJsonArray("DirectPlayProfiles") {
            add(buildJsonObject { put("Type", if (music) "Audio" else "Video"); put("Container", if (music) "mp3,flac,m4a,ogg,wav,opus,aac" else "mkv,mp4,m4v,webm,mpegts,mov"); put("AudioCodec", "aac,ac3,eac3,mp3,flac,opus,vorbis,pcm_s16le"); if (!music) put("VideoCodec", codec) })
        }
        putJsonArray("TranscodingProfiles") {
            add(buildJsonObject {
                put("Type", if (music) "Audio" else "Video"); put("Container", if (music) "mp3" else "ts")
                put("Protocol", if (music) "http" else "hls"); put("AudioCodec", if (music) "mp3" else "aac")
                if (!music) { put("VideoCodec", "h264"); put("BreakOnNonKeyFrames", true) }
                put("Context", "Streaming"); put("MaxAudioChannels", "2"); put("MinSegments", 2)
            })
        }
        putJsonArray("SubtitleProfiles") {
            add(buildJsonObject { put("Format", "srt"); put("Method", if (force) "Encode" else "External") })
            for (format in listOf("pgs", "pgssub", "dvdsub", "dvbsub")) add(buildJsonObject { put("Format", format); put("Method", "Encode") })
        }
        if (sdr) putJsonArray("CodecProfiles") {
            add(buildJsonObject { put("Type", "Video"); put("Codec", "h264"); putJsonArray("Conditions") {
                add(buildJsonObject { put("Condition", "LessThanEqual"); put("Property", "VideoBitDepth"); put("Value", "8"); put("IsRequired", true) })
            } })
        }
    }
    val result = api.playback(item.key, buildJsonObject {
        put("UserId", userId); put("MediaSourceId", sourceId)
        put("StartTimeTicks", Math.multiplyExact(offset.coerceAtLeast(0), 10_000L))
        put("IsPlayback", true); put("AutoOpenLiveStream", false); put("EnableDirectPlay", !force)
        put("EnableDirectStream", !forceVideo); put("EnableTranscoding", true)
        put("AllowVideoStreamCopy", !forceVideo); put("AllowAudioStreamCopy", !audioFallback)
        put("AlwaysBurnInSubtitleWhenTranscoding", true)
        put("MaxStreamingBitrate", 120_000_000); put("DeviceProfile", profile)
        audio?.let { put("AudioStreamIndex", it.id) }; put("SubtitleStreamIndex", subtitle?.id ?: -1)
    })
    val picked = result.array("MediaSources").firstOrNull { it.text("Id") == sourceId }
        ?: error("Jellyfin could not negotiate the selected media source. Check transcoding permissions.")
    val plan = if (!force && picked.flag("SupportsDirectPlay")) {
        val direct = JellyfinApi.url(base, "/${if (music) "Audio" else "Videos"}/${Jellyfin.id(item.key)}/stream") +
            "?Static=true&MediaSourceId=${java.net.URLEncoder.encode(requireNotNull(picked.text("Id")), "UTF-8")}"
        PlaybackPlan.Direct(direct, offset)
    } else {
        val transcode = requireNotNull(picked.text("TranscodingUrl")) { "Jellyfin did not provide a compatible stream. Check transcoding permissions." }
        val safe = JellyfinApi.url(base, transcode)
        PlaybackPlan.Transcoded(safe, if (safe.substringBefore('?').endsWith(".m3u8", true)) TranscodeFormat.HLS else if (music) TranscodeFormat.MP3 else error("Unsupported Jellyfin stream protocol"))
    }
    return JellyfinPlayback(plan, result.text("PlaySessionId"))
}
