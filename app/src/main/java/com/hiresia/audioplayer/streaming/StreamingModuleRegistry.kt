package com.hiresia.audioplayer.streaming

import android.util.Log
import com.hiresia.audioplayer.model.AudioTrack
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope

/**
 * Identifiers for built-in legal/open online streaming modules.
 * Each module is isolated so any provider can be cleanly enabled or removed in one place.
 */
enum class StreamProviderId {
    FLAC_ARCHIVE,
    RADIO_BROWSER
}

enum class ResolvedStreamKind {
    CHUNKED_HTTP,
    FMP4_HLS,
    PROGRESSIVE_HTTP,
    MP3_HLS
}

data class ResolvedModularStream(
    val kind: ResolvedStreamKind,
    val streamUrl: String = "",
    val initSegmentUrl: String = "",
    val segmentUrls: List<String> = emptyList(),
    val segmentDurationsMs: List<Long> = emptyList(),
    val userAgent: String = "Hiresia/1.1.5 (Android; Bit-Perfect Audio)",
    val formatLabel: String = "M4A",
    val sampleRate: Int = 44100,
    val channels: Int = 2,
    val durationMs: Long = 0L,
    val contentLength: Long = -1L,
    val cacheSeed: String = "",
    val clientTag: String = "",
    val supportsClientFailover: Boolean = false
)

/**
 * Modular contract for on-demand streaming track catalogs & playback resolvers.
 */
interface StreamTrackProvider {
    val id: StreamProviderId
    val displayName: String
    val categories: List<Pair<String, String>>
    val defaultCategory: String get() = categories.firstOrNull()?.first ?: ""
    val searchPriority: Int get() = 50
    val searchLimit: Int get() = 14

    fun prewarm() {}
    fun getFeatured(categoryQuery: String = "", limit: Int = 20): Result<List<AudioTrack>>
    fun search(query: String, limit: Int = searchLimit): Result<List<AudioTrack>>

    fun handlesTrack(track: AudioTrack): Boolean = false
    fun resolveAdaptiveUrl(track: AudioTrack, isMetered: Boolean): String? = null
    fun resolvePlayback(
        track: AudioTrack,
        forceRefresh: Boolean = false,
        skipClientName: String? = null
    ): Result<ResolvedModularStream>? = null
}

/**
 * Central pluggable registry for legal, open online streaming modules:
 *  - Internet Archive Lossless FLAC (`FLAC_ARCHIVE`) — official archive.org public API
 *  - Radio Browser (`RADIO_BROWSER`) — CC0 Public Domain radio directory + curated FLAC streams
 */
object StreamingModuleRegistry {
    private const val TAG = "StreamingModuleRegistry"

    private val trackProviders: LinkedHashMap<StreamProviderId, StreamTrackProvider> = linkedMapOf()

    private val enabledAuxiliaryModules: Set<StreamProviderId> = setOf(
        StreamProviderId.FLAC_ARCHIVE,
        StreamProviderId.RADIO_BROWSER
    )

    fun isEnabled(id: StreamProviderId): Boolean {
        return trackProviders.containsKey(id) || enabledAuxiliaryModules.contains(id)
    }

    fun getTrackProvider(id: StreamProviderId): StreamTrackProvider? = trackProviders[id]

    fun getAllTrackProviders(): List<StreamTrackProvider> {
        return trackProviders.values.sortedBy { it.searchPriority }
    }

    fun prewarmAll() {
        for (provider in trackProviders.values) {
            try {
                provider.prewarm()
            } catch (e: Exception) {
                Log.w(TAG, "Prewarm warning (${provider.id}): ${e.message}")
            }
        }
    }

    fun findPlaybackProvider(track: AudioTrack): StreamTrackProvider? {
        return trackProviders.values.firstOrNull { it.handlesTrack(track) }
    }

    fun resolveAdaptiveStreamUrl(track: AudioTrack, isMetered: Boolean): String {
        for (provider in trackProviders.values) {
            val adapted = provider.resolveAdaptiveUrl(track, isMetered)
            if (!adapted.isNullOrBlank()) return adapted
        }
        return track.path
    }

    suspend fun searchAllTracks(query: String, perProviderLimit: Int? = null): List<AudioTrack> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val ordered = getAllTrackProviders()
        if (ordered.isEmpty()) return emptyList()
        return supervisorScope {
            val deferreds = ordered.map { provider ->
                async {
                    try {
                        provider.search(clean, perProviderLimit ?: provider.searchLimit)
                            .getOrDefault(emptyList())
                    } catch (e: Exception) {
                        Log.w(TAG, "Search failed for ${provider.id}: ${e.message}")
                        emptyList()
                    }
                }
            }
            val merged = ArrayList<AudioTrack>()
            for (d in deferreds) {
                merged.addAll(d.await())
            }
            merged
        }
    }

    suspend fun getQuickFeaturedTracks(limitPerProvider: Int = 10): List<AudioTrack> = coroutineScope {
        val primary = getAllTrackProviders()
        if (primary.isEmpty()) return@coroutineScope emptyList()
        supervisorScope {
            val deferreds = primary.map { provider ->
                async {
                    try {
                        provider.getFeatured("", limitPerProvider).getOrDefault(emptyList())
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }
            val out = ArrayList<AudioTrack>()
            for (d in deferreds) {
                out.addAll(d.await())
            }
            out
        }
    }
}
