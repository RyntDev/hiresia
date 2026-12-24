package com.hiresia.audioplayer.streaming

import android.net.Uri
import com.hiresia.audioplayer.model.AudioTrack
import kotlin.math.abs

data class StreamingStation(
    val id: String,
    val name: String,
    val subtitle: String,
    val streamUrl: String,
    val formatLabel: String,
    val sampleRate: Int = 44100,
    val bitDepth: Int = 16,
    val genre: String = "Lossless FLAC",
    val nowPlayingApiUrl: String = "",
    val isLive: Boolean = true,
    val isCustom: Boolean = false
) {
    fun toAudioTrack(): AudioTrack {
        val stableId = -100_000L - (abs(id.hashCode().toLong()) % 899_999L)
        val cleanFormat = when {
            formatLabel.contains("DSD", true) -> "DSD"
            formatLabel.contains("WAV", true) -> "WAV"
            formatLabel.contains("ALAC", true) -> "ALAC"
            formatLabel.contains("MP3", true) -> "MP3"
            else -> "FLAC"
        }
        return AudioTrack(
            id = stableId,
            title = name,
            artist = subtitle,
            album = genre,
            path = streamUrl,
            durationMs = 0L,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            channels = 2,
            format = cleanFormat,
            isDsd = false,
            dsdRate = 0,
            albumArtUri = null,
            sizeBytes = 0L,
            rawPath = if (isLive) "live://flac/$id" else streamUrl,
            originGroupName = if (isLive) "Hi-Res Radio" else "Hi-Res Stream"
        )
    }
}

enum class MediaServerType {
    OPENSUBSONIC,
    JELLYFIN,
    OPEN_FOLDER
}

data class SubsonicServerConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val serverName: String = "",
    val serverType: MediaServerType = MediaServerType.OPENSUBSONIC,
    val accessToken: String = "",
    val userId: String = ""
) {
    val isConfigured: Boolean
        get() = url.isNotBlank() && (
            serverType == MediaServerType.OPEN_FOLDER ||
                (serverType == MediaServerType.OPENSUBSONIC && username.isNotBlank()) ||
                (serverType == MediaServerType.JELLYFIN && accessToken.isNotBlank() && userId.isNotBlank())
            )
}

data class SubsonicAlbum(
    val id: String,
    val title: String,
    val artist: String,
    val songCount: Int = 0,
    val coverArtUrl: String? = null
)

data class SubsonicSong(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val suffix: String,
    val sampleRate: Int = 44100,
    val bitDepth: Int = 16,
    val channels: Int = 2,
    val streamUrl: String,
    val coverArtUrl: String? = null
) {
    fun toAudioTrack(): AudioTrack {
        val stableId = -2_000_000L - (abs(id.hashCode().toLong()) % 900_000L)
        val lowerSuffix = suffix.lowercase().trimStart('.')
        val isDsd = lowerSuffix == "dsf" || lowerSuffix == "dff"
        val fmt = if (lowerSuffix.isNotEmpty()) lowerSuffix.uppercase() else "FLAC"
        return AudioTrack(
            id = stableId,
            title = title,
            artist = artist.ifBlank { "Unknown Artist" },
            album = album.ifBlank { "Server Library" },
            path = streamUrl,
            durationMs = durationMs.coerceAtLeast(1000L),
            sampleRate = sampleRate.coerceAtLeast(44100),
            bitDepth = bitDepth.coerceAtLeast(16),
            channels = channels.coerceAtLeast(2),
            format = fmt,
            isDsd = isDsd,
            dsdRate = if (isDsd) 64 else 0,
            albumArtUri = coverArtUrl?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) },
            sizeBytes = 0L,
            rawPath = "subsonic://$id.${lowerSuffix.ifEmpty { "flac" }}",
            originGroupName = "Server · ${album.ifBlank { "Streaming" }}"
        )
    }
}

data class LiveNowPlayingMeta(
    val title: String,
    val artist: String,
    val album: String = "",
    val coverUrl: String? = null
)

enum class StreamingAlbumSource {
    INTERNET_ARCHIVE,
    SUBSONIC,
    JELLYFIN,
    OPEN_FOLDER
}

data class StreamingAlbum(
    val id: String,
    val title: String,
    val artist: String,
    val coverUrl: String?,
    val badge: String = "FLAC",
    val source: StreamingAlbumSource = StreamingAlbumSource.INTERNET_ARCHIVE,
    val subtitle: String = ""
)

