package com.hiresia.audioplayer.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.util.Log
import com.hiresia.audioplayer.model.AudioTrack
import com.hiresia.audioplayer.native.AudioUtilsJNI
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

object AudioDecoder {
    private const val TAG = "AudioDecoder"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var decodeJob: Job? = null
    private val decodeMutex = Mutex()
    @Volatile private var isDecoding = false
    @Volatile private var isPaused = false
    @Volatile private var seekRequestedMs: Long? = null
    @Volatile private var activeHttpConn: java.net.HttpURLConnection? = null
    @Volatile private var activeDataSource: com.hiresia.audioplayer.streaming.ChunkedHttpMediaDataSource? = null
    @Volatile private var activeSegmentedSource: com.hiresia.audioplayer.streaming.SegmentedFmp4MediaDataSource? = null

    private var currentTrack: AudioTrack? = null

    private fun abortActiveHttp() {
        val ds = activeDataSource
        activeDataSource = null
        if (ds != null) {
            try { ds.abortNow() } catch (_: Exception) {}
        }
        val segDs = activeSegmentedSource
        activeSegmentedSource = null
        if (segDs != null) {
            try { segDs.abortNow() } catch (_: Exception) {}
        }
        val conn = activeHttpConn
        activeHttpConn = null
        if (conn != null) {
            scope.launch(Dispatchers.IO) {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
    }

    fun isRunning(): Boolean = decodeJob?.isActive == true

    fun playTrack(
        track: AudioTrack,
        startPositionMs: Long = 0L,
        startPaused: Boolean = false,
        onTrackComplete: () -> Unit
    ) {
        isDecoding = false
        abortActiveHttp()
        val previousJob = decodeJob
        previousJob?.cancel()

        decodeJob = scope.launch {
            previousJob?.join()
            decodeMutex.withLock {
                currentTrack = track
                isDecoding = true
                isPaused = startPaused
                seekRequestedMs = if (startPositionMs > 0L) startPositionMs else null

                try {
                    val isNetwork = isNetworkUrl(track.path)
                    if (isNetwork) {
                        if (isLiveNetworkStream(track)) {
                            decodeLiveNetworkStream(track)
                        } else {
                            decodeCachedNetworkTrack(track, onTrackComplete)
                        }
                        return@withLock
                    }

                    val isContentUri = track.path.startsWith("content://")
                    val file = if (!isContentUri) File(track.path) else null
                    val canRead = if (isContentUri) true else (file != null && file.exists() && file.canRead())

                    if (canRead) {
                        if (isNativeLosslessCandidate(track) && decodeNativeLossless(track, onTrackComplete)) {
                            return@withLock
                        }
                        if (!isDecoding || !isActive) return@withLock
                        Log.i(TAG, "Decoding media file via MediaCodec (bit-exact int32): ${track.path}")
                        decodeRealFile(track, onTrackComplete)
                    } else {
                        Log.i(TAG, "Generating high-fidelity audiophile synthesizer for demo: ${track.title}")
                        generateSyntheticStream(track, onTrackComplete)
                    }
                } catch (e: CancellationException) {
                    Log.d(TAG, "Decode coroutine cancelled normally for ${track.title}")
                } catch (e: Exception) {
                    if (isNetworkUrl(track.path)) {
                        Log.e(TAG, "Network stream playback error for ${track.title}: ${e.message}", e)
                        withContext(Dispatchers.Main) {
                            AudioPlayerController.setStreamBuffering(false)
                            AudioPlayerController.notifyStreamError(
                                com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                                    "Gagal memutar stream: ${e.message ?: "Periksa koneksi internet"}",
                                    "Stream playback failed: ${e.message ?: "Check internet connection"}"
                                )
                            )
                        }
                        return@withLock
                    }
                    Log.e(TAG, "Playback decode error, falling back to harmonic generator", e)
                    try {
                        if (isDecoding && isActive) {
                            generateSyntheticStream(track, onTrackComplete)
                        }
                    } catch (ignored: Exception) {}
                }
            }
        }
    }

    fun pause() {
        isPaused = true
    }

    fun resume() {
        isPaused = false
    }

    fun seekTo(positionMs: Long) {
        seekRequestedMs = positionMs
    }

    fun stop() {
        isDecoding = false
        isPaused = false
        seekRequestedMs = null
        abortActiveHttp()
        decodeJob?.cancel()
        decodeJob = null
    }

    suspend fun stopAndJoin() {
        isDecoding = false
        isPaused = false
        seekRequestedMs = null
        abortActiveHttp()
        val job = decodeJob
        decodeJob = null
        job?.cancelAndJoin()
    }

    fun isNetworkUrl(path: String): Boolean {
        return path.startsWith("http://", ignoreCase = true) ||
            path.startsWith("https://", ignoreCase = true) ||
            path.startsWith("sc://", ignoreCase = true)
    }

    fun isLiveNetworkStream(track: AudioTrack): Boolean {
        if (!isNetworkUrl(track.path)) return false
        if (track.path.startsWith("sc://", ignoreCase = true)) return false
        if (track.rawPath.startsWith("subsonic://") ||
            track.rawPath.startsWith("jellyfin://") ||
            track.rawPath.startsWith("gdrive://") ||
            track.rawPath.startsWith("openfolder://") ||
            track.rawPath.startsWith("sc://") ||
            track.rawPath.startsWith("ia://")
        ) return false
        if (track.rawPath.startsWith("live://")) return true
        if (track.durationMs > 0L) return false
        return !com.hiresia.audioplayer.streaming.StreamingRepository.looksLikeFiniteAudioFile(track.path)
    }

    /**
     * Streams live Hi-Res / Lossless Ogg-FLAC, FLAC, WAV, or MP3 audio directly from HTTPS/HTTP
     * into Hiresia's native C++20 dr_flac / dr_wav / dr_mp3 bit-perfect pipeline via a zero-disk-usage
     * Linux pipe FD. Automatically reconnects cleanly on Icecast Ogg-FLAC track-change chain boundaries.
     */
    private suspend fun decodeLiveNetworkStream(track: AudioTrack) {
        var consecutiveFailures = 0
        val maxRetries = 3

        while (currentCoroutineContext().isActive && isDecoding) {
            if (isPaused) {
                delay(40)
                continue
            }

            withContext(Dispatchers.Main) {
                AudioPlayerController.setStreamBuffering(true)
            }

            var conn: java.net.HttpURLConnection? = null
            var readFd: ParcelFileDescriptor? = null
            var writeFd: ParcelFileDescriptor? = null
            var pumpJob: Job? = null
            var decodedAnyFrame = false

            try {
                val (openedConn, openErr) = com.hiresia.audioplayer.streaming.StreamCacheManager.openResilientConnection(
                    streamUrl = track.path,
                    hintPath = track.rawPath.ifEmpty { track.path },
                    isCancelled = { !isDecoding },
                    onConnCreated = { activeHttpConn = it }
                )
                if (openedConn == null) {
                    throw java.io.IOException(openErr ?: "Connection failed")
                }
                conn = openedConn
                activeHttpConn = conn

                val httpInput = conn.inputStream
                val pipe = ParcelFileDescriptor.createPipe()
                readFd = pipe[0]
                writeFd = pipe[1]

                val outStream = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
                val activeConn = conn
                pumpJob = scope.launch(Dispatchers.IO) {
                    val buf = ByteArray(16 * 1024)
                    try {
                        while (isActive && isDecoding) {
                            val n = httpInput.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                outStream.write(buf, 0, n)
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { outStream.close() } catch (_: Exception) {}
                        try { httpInput.close() } catch (_: Exception) {}
                        try { activeConn.disconnect() } catch (_: Exception) {}
                    }
                }

                val hint = "${track.path} ${track.format}".lowercase()
                val opened = AudioUtilsJNI.AudioServer_nativeDecoderOpenStreamFd(readFd.fd, hint)
                if (!opened) {
                    throw java.io.IOException("Unsupported stream format")
                }

                val nativeSr = AudioUtilsJNI.AudioServer_nativeDecoderGetSampleRate()
                val nativeBits = AudioUtilsJNI.AudioServer_nativeDecoderGetBitDepth()
                val nativeCh = AudioUtilsJNI.AudioServer_nativeDecoderGetChannels()

                Log.i(TAG, "Native C++ Bit-Perfect Live Stream ACTIVE: ${track.title} ($nativeSr Hz, $nativeBits-bit, $nativeCh ch)")

                if (nativeSr > 0) {
                    // Always configure output engine as 2-ch stereo (NativeLosslessDecoder upmixes mono radio cleanly)
                    AudioUtilsJNI.AudioServer_updateAudioFormat(nativeSr, nativeBits, 2)
                    withContext(Dispatchers.Main) {
                        AudioPlayerController.updateCurrentTrackFormat(nativeSr, nativeBits, nativeCh)
                    }
                }

                // Pre-buffer ~0.6s of live radio PCM before releasing UI buffering spinner so USB DAC never underruns
                val prebufferTargetFrames = ((if (nativeSr > 0) nativeSr else 44100) * 6) / 10
                var prebufferedFrames = 0
                while (currentCoroutineContext().isActive && isDecoding && !isPaused && prebufferedFrames < prebufferTargetFrames) {
                    val f = AudioUtilsJNI.AudioServer_nativeDecoderReadAndQueue(2048)
                    if (f <= 0) break
                    decodedAnyFrame = true
                    consecutiveFailures = 0
                    prebufferedFrames += f
                }

                withContext(Dispatchers.Main) {
                    AudioPlayerController.setStreamBuffering(false)
                }

                while (currentCoroutineContext().isActive && isDecoding) {
                    if (isPaused) {
                        delay(30)
                        continue
                    }

                    // Keep a generous ~2.0s jitter buffer (96,000 frames) for live radio to absorb mobile/Wi-Fi bursts
                    while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 96000) {
                        delay(15)
                    }

                    if (!currentCoroutineContext().isActive || !isDecoding) break
                    val frames = AudioUtilsJNI.AudioServer_nativeDecoderReadAndQueue(2048)
                    if (frames > 0) {
                        decodedAnyFrame = true
                        consecutiveFailures = 0
                    } else {
                        // Ogg-FLAC Icecast streams terminate the logical bitstream at each song transition.
                        // Break out to cleanly reconnect and seamlessly decode the next track!
                        Log.i(TAG, "Live stream segment ended (Ogg chain boundary or EOF) — reconnecting seamlessly...")
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Live stream error (${track.title}): ${e.message}")
                if (!decodedAnyFrame) {
                    consecutiveFailures++
                    if (consecutiveFailures >= maxRetries) {
                        withContext(Dispatchers.Main) {
                            AudioPlayerController.setStreamBuffering(false)
                            AudioPlayerController.notifyStreamError(
                                com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                                    "Tidak dapat terhubung ke stream (${e.message ?: "timeout"})",
                                    "Unable to connect to stream (${e.message ?: "timeout"})"
                                )
                            )
                        }
                        return
                    }
                    delay(700L * consecutiveFailures)
                } else {
                    delay(250L)
                }
            } finally {
                if (activeHttpConn === conn) activeHttpConn = null
                try { pumpJob?.cancel() } catch (_: Exception) {}
                try { conn?.disconnect() } catch (_: Exception) {}
                try { writeFd?.close() } catch (_: Exception) {}
                try { AudioUtilsJNI.AudioServer_nativeDecoderClose() } catch (_: Exception) {}
                try { readFd?.close() } catch (_: Exception) {}
            }

            if (currentCoroutineContext().isActive && isDecoding && decodedAnyFrame) {
                delay(120)
            }
        }

        withContext(Dispatchers.Main) {
            AudioPlayerController.setStreamBuffering(false)
        }
    }

    private fun supportsProgressivePipe(track: AudioTrack): Boolean {
        if (track.isDsd) return false
        if (track.path.startsWith("sc://", ignoreCase = true)) return false
        val hint = (track.rawPath.ifEmpty { track.path }).lowercase()
        val nonPipeExts = arrayOf(".dsf", ".dff", ".m4a", ".mp4", ".alac", ".wv", ".tta", ".aiff", ".aif", ".webm", ".opus", ".ogg")
        return nonPipeExts.none { hint.endsWith(it) }
    }

    /**
     * Streams on-demand tracks:
     * - Modular streaming providers registered via StreamingModuleRegistry (HLS / ranged HTTP).
     * - Remote seekable M4A/OGG/Opus/MP3/FLAC/WAV via ChunkedHttpMediaDataSource into C++ AudioServer.
     * - Lossless Hi-Res (Internet Archive FLAC, Google Drive, Open Folder/WebDAV, Jellyfin/OpenSubsonic raw, Direct URLs):
     *   streams progressively in <1s via Hiresia's native C++20 Bit-Perfect pipe while tee-caching to disk.
     */
    private suspend fun decodeCachedNetworkTrack(track: AudioTrack, onTrackComplete: () -> Unit) {
        val ctx = com.hiresia.audioplayer.HiresiaApplication.instance
        val hint = track.rawPath.ifEmpty { track.path }

        // 0. Modular Streaming Provider lazy resolution (via StreamingModuleRegistry)
        val modularProvider = com.hiresia.audioplayer.streaming.StreamingModuleRegistry.findPlaybackProvider(track)
        if (modularProvider != null) {
            val initialSeed = track.rawPath.ifBlank { track.path }
            val cachedHit = com.hiresia.audioplayer.streaming.StreamCacheManager.getCachedFile(ctx, initialSeed, initialSeed)
            if (cachedHit != null && cachedHit.exists()) {
                withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
                val localTrack = track.copy(path = cachedHit.absolutePath, rawPath = cachedHit.absolutePath)
                if (isNativeLosslessCandidate(localTrack) && decodeNativeLossless(localTrack, onTrackComplete)) return
                decodeRealFile(localTrack, onTrackComplete)
                return
            }

            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(true) }
            val resolvedRes = modularProvider.resolvePlayback(track)
            val resolved = resolvedRes?.getOrNull()
            if (resolved == null) {
                withContext(Dispatchers.Main) {
                    AudioPlayerController.setStreamBuffering(false)
                    val err = resolvedRes?.exceptionOrNull()?.message ?: "Stream tidak tersedia"
                    AudioPlayerController.notifyStreamError(
                        com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                            "Gagal memutar ${modularProvider.displayName} ($err)",
                            "Failed to play ${modularProvider.displayName} ($err)"
                        )
                    )
                }
                return
            }
            if (!isDecoding || !currentCoroutineContext().isActive) {
                withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
                return
            }

            val seed = resolved.cacheSeed.ifBlank { initialSeed }
            val resolvedCachedHit = if (seed != initialSeed) {
                com.hiresia.audioplayer.streaming.StreamCacheManager.getCachedFile(ctx, seed, seed)
            } else null
            if (resolvedCachedHit != null && resolvedCachedHit.exists()) {
                withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
                val localTrack = track.copy(path = resolvedCachedHit.absolutePath, rawPath = resolvedCachedHit.absolutePath)
                if (isNativeLosslessCandidate(localTrack) && decodeNativeLossless(localTrack, onTrackComplete)) return
                decodeRealFile(localTrack, onTrackComplete)
                return
            }

            when (resolved.kind) {
                com.hiresia.audioplayer.streaming.ResolvedStreamKind.FMP4_HLS -> {
                    decodeSegmentedFmp4Track(
                        ctx = ctx,
                        track = track.copy(format = resolved.formatLabel, rawPath = seed),
                        providerName = modularProvider.displayName,
                        resolved = resolved,
                        seed = seed,
                        onTrackComplete = onTrackComplete
                    )
                    return
                }
                com.hiresia.audioplayer.streaming.ResolvedStreamKind.PROGRESSIVE_HTTP -> {
                    val resolvedTrack = track.copy(path = resolved.streamUrl, rawPath = seed, format = resolved.formatLabel)
                    decodeProgressiveNetworkTrack(ctx, resolvedTrack, seed, onTrackComplete)
                    return
                }
                com.hiresia.audioplayer.streaming.ResolvedStreamKind.MP3_HLS -> {
                    if (resolved.segmentUrls.isNotEmpty()) {
                        decodeSegmentedMp3Stream(ctx, track, seed, resolved.segmentUrls, onTrackComplete)
                    } else {
                        withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
                    }
                    return
                }
                com.hiresia.audioplayer.streaming.ResolvedStreamKind.CHUNKED_HTTP -> {
                    val attemptStreams = ArrayList<com.hiresia.audioplayer.streaming.ResolvedModularStream>().apply {
                        add(resolved)
                    }
                    var played = false
                    var idx = 0
                    while (idx < attemptStreams.size && isDecoding && currentCoroutineContext().isActive) {
                        val cur = attemptStreams[idx++]
                        val curSeed = cur.cacheSeed.ifBlank { seed }
                        val updatedTrack = track.copy(
                            path = cur.streamUrl,
                            rawPath = curSeed,
                            format = cur.formatLabel,
                            sampleRate = cur.sampleRate,
                            channels = cur.channels,
                            durationMs = if (cur.durationMs > 0L) cur.durationMs else track.durationMs
                        )
                        val isMetered = com.hiresia.audioplayer.streaming.StreamCacheManager.isMeteredNetwork(ctx)
                        val ds = com.hiresia.audioplayer.streaming.ChunkedHttpMediaDataSource(
                            streamUrl = cur.streamUrl,
                            knownContentLength = cur.contentLength,
                            userAgent = cur.userAgent,
                            isCancelled = { !isDecoding },
                            context = ctx,
                            cacheSeed = curSeed,
                            isMetered = isMetered
                        )
                        activeDataSource = ds
                        try {
                            if (!ds.primeInitialChunk()) {
                                throw java.io.IOException("Initial chunk probe failed on ${cur.clientTag}")
                            }
                            decodeRealFile(updatedTrack, onTrackComplete, mediaDataSource = ds)
                            played = true
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Chunked MediaDataSource failed for ${modularProvider.displayName} (${cur.clientTag}: ${e.message})")
                            if (!isDecoding || !currentCoroutineContext().isActive) return
                            if (idx == 1 && cur.supportsClientFailover) {
                                val alt = modularProvider
                                    .resolvePlayback(track, forceRefresh = true, skipClientName = cur.clientTag)
                                    ?.getOrNull()
                                if (alt != null) {
                                    attemptStreams.add(alt)
                                }
                            }
                        } finally {
                            if (activeDataSource === ds) activeDataSource = null
                            try { ds.abortNow() } catch (_: Exception) {}
                        }
                    }
                    if (played) return

                    val lastResolved = attemptStreams.last()
                    val lastSeed = lastResolved.cacheSeed.ifBlank { seed }
                    val headers = mapOf("User-Agent" to lastResolved.userAgent)
                    val updatedTrack = track.copy(
                        path = lastResolved.streamUrl,
                        rawPath = lastSeed,
                        format = lastResolved.formatLabel,
                        sampleRate = lastResolved.sampleRate,
                        channels = lastResolved.channels,
                        durationMs = if (lastResolved.durationMs > 0L) lastResolved.durationMs else track.durationMs
                    )

                    withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(true) }
                    val dlResult = com.hiresia.audioplayer.streaming.StreamCacheManager.getOrDownload(
                        context = ctx,
                        streamUrl = lastResolved.streamUrl,
                        hintPath = lastSeed,
                        isCancelled = { !isDecoding },
                        onConnCreated = { activeHttpConn = it },
                        extraHeaders = headers
                    )
                    activeHttpConn = null
                    withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }

                    val cachedFile = dlResult.file
                    if (cachedFile == null || !cachedFile.exists()) {
                        if (isDecoding && currentCoroutineContext().isActive) {
                            val reason = dlResult.errorReason ?: "Timeout"
                            withContext(Dispatchers.Main) {
                                AudioPlayerController.notifyStreamError(
                                    com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                                        "Gagal memutar ${modularProvider.displayName} ($reason)",
                                        "Failed to play ${modularProvider.displayName} ($reason)"
                                    )
                                )
                            }
                        }
                        return
                    }
                    decodeRealFile(updatedTrack.copy(path = cachedFile.absolutePath, rawPath = cachedFile.absolutePath), onTrackComplete)
                    return
                }
            }
        }

        // 1. Instant local cache HIT (0ms start + frame-accurate seek)
        val cachedHit = com.hiresia.audioplayer.streaming.StreamCacheManager.getCachedFile(ctx, track.path, hint)
        if (cachedHit != null && cachedHit.exists()) {
            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
            val localTrack = track.copy(path = cachedHit.absolutePath, rawPath = cachedHit.absolutePath)
            if (isNativeLosslessCandidate(localTrack) && decodeNativeLossless(localTrack, onTrackComplete)) {
                return
            }
            if (!isDecoding || !currentCoroutineContext().isActive) return
            decodeRealFile(localTrack, onTrackComplete)
            return
        }

        val lowerHint = hint.lowercase()
        val lowerPath = track.path.substringBefore('?').lowercase()
        val isOpenFolderOrDrive = lowerHint.startsWith("gdrive://") || lowerHint.startsWith("openfolder://")
        val isMediaExtractorRangeCandidate = !track.isDsd && (
            (isOpenFolderOrDrive && !lowerHint.endsWith(".wv") && !lowerHint.endsWith(".tta") &&
                !lowerHint.endsWith(".aiff") && !lowerHint.endsWith(".aif") && !lowerHint.endsWith(".alac")) ||
            lowerHint.endsWith(".m4a") || lowerHint.endsWith(".mp4") ||
            lowerPath.endsWith(".m4a") || lowerPath.endsWith(".mp4") ||
            lowerHint.endsWith(".ogg") || lowerHint.endsWith(".opus") || lowerHint.endsWith(".webm")
        )

        // 2. Fast HTTP Range MediaDataSource for seekable remote files (Google Drive, Open Folder, M4A/MP4/OGG/OPUS)
        // Gives instant <0.5s startup, exact duration from header, and instant forward/backward timeline seeking!
        if (isMediaExtractorRangeCandidate) {
            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(true) }
            val isMetered = com.hiresia.audioplayer.streaming.StreamCacheManager.isMeteredNetwork(ctx)
            val effectiveUrl = com.hiresia.audioplayer.streaming.StreamingModuleRegistry.resolveAdaptiveStreamUrl(track, isMetered)
            val ds = com.hiresia.audioplayer.streaming.ChunkedHttpMediaDataSource(
                streamUrl = effectiveUrl,
                knownContentLength = if (effectiveUrl == track.path) track.sizeBytes else -1L,
                userAgent = "Hiresia/1.1.5 (Android; Bit-Perfect Audio)",
                isCancelled = { !isDecoding },
                isPaused = { isPaused },
                context = ctx,
                cacheSeed = hint,
                isMetered = isMetered
            )
            activeDataSource = ds
            try {
                if (!ds.primeInitialChunk()) {
                    throw java.io.IOException("Initial chunk probe failed")
                }
                decodeRealFile(track, onTrackComplete, mediaDataSource = ds)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Chunked remote MediaDataSource fallback for ${track.title}: ${e.message}")
                if (!isDecoding || !currentCoroutineContext().isActive) return
            } finally {
                if (activeDataSource === ds) activeDataSource = null
                try { ds.abortNow() } catch (_: Exception) {}
            }
        }

        // 2B. Progressive Bit-Perfect Pipe Streaming (instant <1s playback even for 30-250MB FLAC!)
        if (!isOpenFolderOrDrive && supportsProgressivePipe(track)) {
            val handled = decodeProgressiveNetworkTrack(ctx, track, hint, onTrackComplete)
            if (handled || !isDecoding || !currentCoroutineContext().isActive) {
                return
            }
        }

        // 3. Fallback: Resilient full download into cache (for DSD/ALAC/WavPack/TTA or exotic codecs)
        withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(true) }
        val dlResult = com.hiresia.audioplayer.streaming.StreamCacheManager.getOrDownload(
            context = ctx,
            streamUrl = track.path,
            hintPath = hint,
            isCancelled = { !isDecoding },
            onConnCreated = { activeHttpConn = it }
        )
        activeHttpConn = null
        withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }

        val cachedFile = dlResult.file
        if (cachedFile == null || !cachedFile.exists()) {
            if (isDecoding && currentCoroutineContext().isActive) {
                val reason = dlResult.errorReason ?: "Timeout"
                withContext(Dispatchers.Main) {
                    AudioPlayerController.notifyStreamError(
                        com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                            "Gagal memutar stream ($reason)",
                            "Failed to stream audio ($reason)"
                        )
                    )
                }
            }
            return
        }

        val localTrack = track.copy(path = cachedFile.absolutePath, rawPath = cachedFile.absolutePath)
        if (isNativeLosslessCandidate(localTrack) && decodeNativeLossless(localTrack, onTrackComplete)) {
            return
        }
        if (!isDecoding || !currentCoroutineContext().isActive) return
        decodeRealFile(localTrack, onTrackComplete)
    }

    /**
     * Streams HLS-MP3 segments sequentially through a Linux pipe FD
     * straight into Hiresia's native C++20 dr_mp3 decoder in <1s while tee-caching to disk.
     */
    private suspend fun decodeSegmentedMp3Stream(
        ctx: android.content.Context,
        track: AudioTrack,
        cacheSeed: String,
        segmentUrls: List<String>,
        onTrackComplete: () -> Unit
    ) {
        var readFd: ParcelFileDescriptor? = null
        var writeFd: ParcelFileDescriptor? = null
        var pumpJob: Job? = null
        val (finalFile, tmpFile) = com.hiresia.audioplayer.streaming.StreamCacheManager.prepareCacheTarget(
            ctx, cacheSeed, cacheSeed, "audio/mpeg"
        )
        val completedCleanly = java.util.concurrent.atomic.AtomicBoolean(false)

        try {
            val pipe = ParcelFileDescriptor.createPipe()
            readFd = pipe[0]
            writeFd = pipe[1]
            val pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val cacheOut = try { java.io.FileOutputStream(tmpFile) } catch (_: Exception) { null }

            pumpJob = scope.launch(Dispatchers.IO) {
                val buf = ByteArray(16 * 1024)
                var allOk = true
                try {
                    for (segUrl in segmentUrls) {
                        if (!isActive || !isDecoding) {
                            allOk = false
                            break
                        }
                        val conn = (java.net.URL(segUrl).openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 6000
                            readTimeout = 12000
                            setRequestProperty("User-Agent", "Mozilla/5.0")
                        }
                        activeHttpConn = conn
                        try {
                            if (conn.responseCode !in 200..299) {
                                allOk = false
                                break
                            }
                            conn.inputStream.use { input ->
                                while (isActive && isDecoding) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n > 0) {
                                        pipeOut.write(buf, 0, n)
                                        try { cacheOut?.write(buf, 0, n) } catch (_: Exception) {}
                                    }
                                }
                            }
                        } finally {
                            if (activeHttpConn === conn) activeHttpConn = null
                            try { conn.disconnect() } catch (_: Exception) {}
                        }
                    }
                    try { cacheOut?.flush() } catch (_: Exception) {}
                    if (allOk && isDecoding) completedCleanly.set(true)
                } catch (_: Exception) {
                } finally {
                    try { cacheOut?.close() } catch (_: Exception) {}
                    try { pipeOut.close() } catch (_: Exception) {}
                }
            }

            val opened = AudioUtilsJNI.AudioServer_nativeDecoderOpenStreamFd(readFd.fd, "stream.mp3 audio/mpeg mp3")
            if (!opened) {
                withContext(Dispatchers.Main) {
                    AudioPlayerController.setStreamBuffering(false)
                    AudioPlayerController.notifyStreamError(
                        com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                            "Gagal membuka stream MP3 HLS",
                            "Failed to open HLS MP3 stream"
                        )
                    )
                }
                return
            }

            val nativeSr = AudioUtilsJNI.AudioServer_nativeDecoderGetSampleRate()
            val nativeBits = AudioUtilsJNI.AudioServer_nativeDecoderGetBitDepth()
            val nativeCh = AudioUtilsJNI.AudioServer_nativeDecoderGetChannels()
            if (nativeSr > 0) {
                AudioUtilsJNI.AudioServer_updateAudioFormat(nativeSr, nativeBits, nativeCh)
                withContext(Dispatchers.Main) {
                    AudioPlayerController.updateCurrentTrackFormat(nativeSr, nativeBits, nativeCh)
                }
            }
            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }

            var isEos = false
            while (currentCoroutineContext().isActive && isDecoding && !isEos) {
                if (isPaused) {
                    delay(25)
                    continue
                }
                while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 48000) {
                    delay(15)
                }
                if (!currentCoroutineContext().isActive || !isDecoding) break
                val frames = AudioUtilsJNI.AudioServer_nativeDecoderReadAndQueue(2048)
                if (frames <= 0) isEos = true
            }

            var drainWaitMs = 0
            while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 32 && drainWaitMs < 2500) {
                delay(30)
                drainWaitMs += 30
            }

            if (completedCleanly.get() && tmpFile.exists()) {
                com.hiresia.audioplayer.streaming.StreamCacheManager.commitTempFile(ctx, tmpFile, finalFile)
            }
            if (currentCoroutineContext().isActive && isEos && isDecoding) {
                withContext(Dispatchers.Main) { onTrackComplete() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Segmented HLS MP3 stream error: ${e.message}")
            withContext(Dispatchers.Main) {
                AudioPlayerController.setStreamBuffering(false)
                AudioPlayerController.notifyStreamError("HLS Stream: ${e.message ?: "Stream error"}")
            }
        } finally {
            try { pumpJob?.cancel() } catch (_: Exception) {}
            try { writeFd?.close() } catch (_: Exception) {}
            try { AudioUtilsJNI.AudioServer_nativeDecoderClose() } catch (_: Exception) {}
            try { readFd?.close() } catch (_: Exception) {}
            if (!completedCleanly.get()) {
                try { tmpFile.delete() } catch (_: Exception) {}
            }
        }
    }

    private suspend fun decodeProgressiveNetworkTrack(
        ctx: android.content.Context,
        track: AudioTrack,
        hint: String,
        onTrackComplete: () -> Unit
    ): Boolean {
        withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(true) }

        val (conn, openErr) = com.hiresia.audioplayer.streaming.StreamCacheManager.openResilientConnection(
            streamUrl = track.path,
            hintPath = hint,
            isCancelled = { !isDecoding },
            onConnCreated = { activeHttpConn = it }
        )

        if (conn == null) {
            activeHttpConn = null
            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
            if (isDecoding && currentCoroutineContext().isActive) {
                val reason = openErr ?: "Timeout"
                withContext(Dispatchers.Main) {
                    AudioPlayerController.notifyStreamError(
                        com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                            "Gagal terhubung ke server stream ($reason)",
                            "Failed to connect to stream server ($reason)"
                        )
                    )
                }
            }
            return true // Already reported concrete connection error
        }

        activeHttpConn = conn
        var readFd: ParcelFileDescriptor? = null
        var writeFd: ParcelFileDescriptor? = null
        var pumpJob: Job? = null
        var tmpFile: File? = null
        var finalFile: File? = null
        val downloadCompletedCleanly = java.util.concurrent.atomic.AtomicBoolean(false)

        try {
            val contentLen = conn.contentLengthLong
            val shouldCacheToDisk = contentLen in 1L..(80L * 1024L * 1024L)
            if (shouldCacheToDisk) {
                val pair = com.hiresia.audioplayer.streaming.StreamCacheManager.prepareCacheTarget(
                    ctx, track.path, hint, conn.contentType
                )
                finalFile = pair.first
                tmpFile = pair.second
            }

            val httpInput = conn.inputStream
            val pipe = ParcelFileDescriptor.createPipe()
            readFd = pipe[0]
            writeFd = pipe[1]

            val pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val cacheOut = tmpFile?.let { java.io.FileOutputStream(it) }
            val activeConn = conn

            pumpJob = scope.launch(Dispatchers.IO) {
                val buf = ByteArray(16 * 1024)
                var totalBytes = 0L
                try {
                    while (isActive && isDecoding) {
                        val n = httpInput.read(buf)
                        if (n < 0) {
                            if (contentLen <= 0L || totalBytes >= contentLen) {
                                downloadCompletedCleanly.set(true)
                            }
                            break
                        }
                        if (n > 0) {
                            totalBytes += n
                            pipeOut.write(buf, 0, n)
                            try { cacheOut?.write(buf, 0, n) } catch (_: Exception) {}
                        }
                    }
                    try { cacheOut?.flush() } catch (_: Exception) {}
                } catch (_: Exception) {
                } finally {
                    try { cacheOut?.close() } catch (_: Exception) {}
                    try { pipeOut.close() } catch (_: Exception) {}
                    try { httpInput.close() } catch (_: Exception) {}
                    try { activeConn.disconnect() } catch (_: Exception) {}
                }
            }

            val openHint = "${track.rawPath} ${track.path} ${conn.contentType ?: ""} ${track.format}".lowercase()
            val opened = AudioUtilsJNI.AudioServer_nativeDecoderOpenStreamFd(readFd.fd, openHint)
            if (!opened) {
                Log.w(TAG, "Progressive native stream open declined for ${track.title} (CT=${conn.contentType}), falling back to cached decode")
                return false
            }

            val nativeSr = AudioUtilsJNI.AudioServer_nativeDecoderGetSampleRate()
            val nativeBits = AudioUtilsJNI.AudioServer_nativeDecoderGetBitDepth()
            val nativeCh = AudioUtilsJNI.AudioServer_nativeDecoderGetChannels()
            val nativeDurMs = AudioUtilsJNI.AudioServer_nativeDecoderGetDurationMs()

            Log.i(TAG, "Progressive C++ Bit-Perfect Stream ACTIVE: ${track.title} ($nativeSr Hz, $nativeBits-bit, $nativeCh ch, dur=${nativeDurMs}ms)")

            if (nativeSr > 0) {
                AudioUtilsJNI.AudioServer_updateAudioFormat(nativeSr, nativeBits, nativeCh)
                withContext(Dispatchers.Main) {
                    AudioPlayerController.updateCurrentTrackFormat(nativeSr, nativeBits, nativeCh)
                }
            }
            if (nativeDurMs > 0L) {
                withContext(Dispatchers.Main) {
                    AudioPlayerController.updateCurrentTrackDuration(nativeDurMs)
                }
            }

            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }

            var isEos = false
            while (currentCoroutineContext().isActive && isDecoding && !isEos) {
                if (isPaused) {
                    delay(25)
                    continue
                }
                while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 48000) {
                    delay(15)
                }
                if (!currentCoroutineContext().isActive || !isDecoding) break
                val frames = AudioUtilsJNI.AudioServer_nativeDecoderReadAndQueue(2048)
                if (frames <= 0) {
                    isEos = true
                }
            }

            var drainWaitMs = 0
            while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 32 && drainWaitMs < 2500) {
                delay(30)
                drainWaitMs += 30
            }

            if (downloadCompletedCleanly.get() && tmpFile != null && finalFile != null) {
                com.hiresia.audioplayer.streaming.StreamCacheManager.commitTempFile(ctx, tmpFile, finalFile)
            } else {
                try { tmpFile?.delete() } catch (_: Exception) {}
            }

            if (currentCoroutineContext().isActive && isEos && isDecoding) {
                withContext(Dispatchers.Main) {
                    onTrackComplete()
                }
            }
            return true
        } catch (e: CancellationException) {
            try { tmpFile?.delete() } catch (_: Exception) {}
            throw e
        } catch (e: Exception) {
            try { tmpFile?.delete() } catch (_: Exception) {}
            Log.w(TAG, "Progressive stream error (${track.title}): ${e.message}")
            if (isDecoding && currentCoroutineContext().isActive) {
                withContext(Dispatchers.Main) {
                    AudioPlayerController.setStreamBuffering(false)
                    AudioPlayerController.notifyStreamError(
                        com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                            "Stream terputus (${e.message ?: "koneksi lambat"})",
                            "Stream interrupted (${e.message ?: "slow connection"})"
                        )
                    )
                }
            }
            return true
        } finally {
            if (activeHttpConn === conn) activeHttpConn = null
            try { pumpJob?.cancel() } catch (_: Exception) {}
            try { conn.disconnect() } catch (_: Exception) {}
            try { writeFd?.close() } catch (_: Exception) {}
            try { AudioUtilsJNI.AudioServer_nativeDecoderClose() } catch (_: Exception) {}
            try { readFd?.close() } catch (_: Exception) {}
            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
        }
    }

    private fun isNativeLosslessCandidate(track: AudioTrack): Boolean {
        if (track.isDsd) return true
        val lowerPath = (track.rawPath.ifEmpty { track.path }).lowercase()
        val lowerTitle = track.title.lowercase()
        val nativeExts = arrayOf(
            ".flac", ".wav", ".dsf", ".dff",
            ".aiff", ".aif", ".alac", ".m4a",
            ".wv", ".tta", ".ogg", ".mp3"
        )
        return nativeExts.any { lowerPath.endsWith(it) || lowerTitle.endsWith(it) }
    }

    private fun openNativeTrackHandle(targetTrack: AudioTrack): Pair<Boolean, ParcelFileDescriptor?> {
        var pfd: ParcelFileDescriptor? = null
        var opened = false
        val hint = targetTrack.rawPath.ifEmpty { targetTrack.path }
        if (targetTrack.path.startsWith("content://")) {
            val uri = android.net.Uri.parse(targetTrack.path)
            pfd = com.hiresia.audioplayer.HiresiaApplication.instance.contentResolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                opened = AudioUtilsJNI.AudioServer_nativeDecoderOpenFd(pfd.fd, hint)
            }
            if (!opened && targetTrack.rawPath.isNotEmpty() && File(targetTrack.rawPath).canRead()) {
                opened = AudioUtilsJNI.AudioServer_nativeDecoderOpenPath(targetTrack.rawPath)
            }
        } else {
            opened = AudioUtilsJNI.AudioServer_nativeDecoderOpenPath(targetTrack.path)
        }
        if (!opened) {
            try { pfd?.close() } catch (_: Exception) {}
            return false to null
        }
        return true to pfd
    }

    private suspend fun decodeNativeLossless(track: AudioTrack, onTrackComplete: () -> Unit): Boolean {
        var activeTrack = track
        var activePfd: ParcelFileDescriptor? = null
        try {
            val (opened, pfd) = openNativeTrackHandle(activeTrack)
            if (!opened) {
                return false
            }
            activePfd = pfd

            var curNativeSr = AudioUtilsJNI.AudioServer_nativeDecoderGetSampleRate()
            var curNativeBits = AudioUtilsJNI.AudioServer_nativeDecoderGetBitDepth()
            var curNativeCh = AudioUtilsJNI.AudioServer_nativeDecoderGetChannels()
            var curNativeDurMs = AudioUtilsJNI.AudioServer_nativeDecoderGetDurationMs()
            var curNativeIsDsd = AudioUtilsJNI.AudioServer_nativeDecoderIsDsd()
            var curNativeDsdRate = AudioUtilsJNI.AudioServer_nativeDecoderGetDsdRate()

            Log.i(TAG, "Native C++ Lossless Decoder ACTIVE: ${activeTrack.title} ($curNativeSr Hz, $curNativeBits-bit, $curNativeCh ch, dur=${curNativeDurMs}ms, DSD=$curNativeIsDsd / DSD$curNativeDsdRate)")

            // Sync exact decoded native format to AudioEngine & UI (preserves 24-bit/32-bit/192kHz+/DoP/Native DSD!)
            if (curNativeSr > 0) {
                val activeDsdMode = AudioUtilsJNI.AudioServer_getDsdMode()
                val effectiveRate = if (curNativeIsDsd) {
                    when (activeDsdMode) {
                        0 -> 176400 // 64-bit Multi-Stage DSD->PCM
                        2 -> (if (curNativeDsdRate > 0) (curNativeDsdRate * 44100) / 32 else curNativeSr / 2)
                        else -> curNativeSr // DoP carrier rate (dsdClock / 16)
                    }
                } else {
                    curNativeSr
                }
                AudioUtilsJNI.AudioServer_updateAudioFormat(effectiveRate, curNativeBits, curNativeCh)
                withContext(Dispatchers.Main) {
                    AudioPlayerController.updateCurrentTrackFormat(effectiveRate, curNativeBits, curNativeCh)
                }
            }
            if (curNativeDurMs > 0L) {
                withContext(Dispatchers.Main) {
                    AudioPlayerController.updateCurrentTrackDuration(curNativeDurMs)
                }
            }

            // Apply any initial restore seek BEFORE pausing/decoding so resume plays from exact saved timestamp
            seekRequestedMs?.let { initialTargetMs ->
                seekRequestedMs = null
                if (initialTargetMs > 0L) {
                    AudioUtilsJNI.AudioServer_nativeDecoderSeek(initialTargetMs)
                }
            }

            var isEos = false
            while (currentCoroutineContext().isActive && isDecoding && !isEos) {
                if (isPaused) {
                    delay(25)
                    continue
                }

                // Backpressure: keep ~1.0s buffered in native lock-free SPSC int32 ring buffer (scales for 192/384 kHz Hi-Res!)
                val bufferTargetFrames = curNativeSr.coerceIn(48000, 192000)
                while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > bufferTargetFrames) {
                    delay(15)
                }

                seekRequestedMs?.let { targetMs ->
                    seekRequestedMs = null
                    AudioUtilsJNI.AudioServer_nativeDecoderSeek(targetMs)
                }

                if (!currentCoroutineContext().isActive || !isDecoding) break
                val framesDecoded = AudioUtilsJNI.AudioServer_nativeDecoderReadAndQueue(2048)
                if (framesDecoded <= 0) {
                    // TRUE SAMPLE-ACCURATE GAPLESS CHECK:
                    // While ~0.5-1.0s of activeTrack is still smoothly draining in the SPSC ring buffer,
                    // peek the next local lossless track and seamlessly chain its samples if format matches!
                    val nextCandidate = AudioPlayerController.peekGaplessCandidate()
                    var chainedGapless = false
                    if (nextCandidate != null &&
                        !isNetworkUrl(nextCandidate.path) &&
                        isNativeLosslessCandidate(nextCandidate) &&
                        AudioPlayerController.canScheduleGaplessNow() &&
                        AudioUtilsJNI.AudioServer_getQueuedFrames() > 512
                    ) {
                        val prevPfd = activePfd
                        activePfd = null
                        try { AudioUtilsJNI.AudioServer_nativeDecoderClose() } catch (_: Exception) {}
                        try { prevPfd?.close() } catch (_: Exception) {}

                        val (nextOpened, nextPfd) = openNativeTrackHandle(nextCandidate)
                        if (nextOpened) {
                            val nextSr = AudioUtilsJNI.AudioServer_nativeDecoderGetSampleRate()
                            val nextBits = AudioUtilsJNI.AudioServer_nativeDecoderGetBitDepth()
                            val nextCh = AudioUtilsJNI.AudioServer_nativeDecoderGetChannels()
                            val nextDurMs = AudioUtilsJNI.AudioServer_nativeDecoderGetDurationMs()
                            val nextIsDsd = AudioUtilsJNI.AudioServer_nativeDecoderIsDsd()
                            val nextDsdRate = AudioUtilsJNI.AudioServer_nativeDecoderGetDsdRate()

                            val sameHardwareFormat =
                                (nextSr == curNativeSr) &&
                                (nextBits == curNativeBits) &&
                                (nextIsDsd == curNativeIsDsd) &&
                                (nextDsdRate == curNativeDsdRate)

                            if (sameHardwareFormat) {
                                activePfd = nextPfd
                                activeTrack = nextCandidate
                                currentTrack = nextCandidate
                                curNativeSr = nextSr
                                curNativeBits = nextBits
                                curNativeCh = nextCh
                                curNativeDurMs = nextDurMs
                                curNativeIsDsd = nextIsDsd
                                curNativeDsdRate = nextDsdRate

                                val effectiveDur = if (nextDurMs > 0L) nextDurMs else nextCandidate.durationMs
                                AudioUtilsJNI.AudioServer_scheduleGaplessTransition(effectiveDur)
                                AudioPlayerController.registerPendingGaplessTrack(nextCandidate, effectiveDur)
                                Log.i(TAG, "TRUE GAPLESS chained seamlessly -> ${nextCandidate.title} ($nextSr Hz / $nextBits-bit)")
                                chainedGapless = true
                            } else {
                                // Different sample rate/bit depth/DSD -> close cleanly and let normal format re-lock run
                                try { AudioUtilsJNI.AudioServer_nativeDecoderClose() } catch (_: Exception) {}
                                try { nextPfd?.close() } catch (_: Exception) {}
                            }
                        }
                    }
                    if (!chainedGapless) {
                        isEos = true
                    }
                }
            }

            // Drain remaining audio in ring buffer cleanly
            var drainWaitMs = 0
            while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 32 && drainWaitMs < 2500) {
                delay(30)
                drainWaitMs += 30
            }

            if (currentCoroutineContext().isActive && isEos && isDecoding) {
                withContext(Dispatchers.Main) {
                    onTrackComplete()
                }
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Native lossless decoder error for ${activeTrack.title}, falling back to MediaCodec: ${e.message}")
            return false
        } finally {
            try { AudioUtilsJNI.AudioServer_nativeDecoderClose() } catch (ignored: Exception) {}
            try { activePfd?.close() } catch (ignored: Exception) {}
        }
    }

    /**
     * Plays fragmented MP4 HLS streams with instant, segment-accurate seeking.
     * Instead of asking Android's MPEG4Extractor to seek inside an un-indexed streaming fMP4 (which hits EOF
     * and falsely skips to the next song), seeking maps directly to the target `.m4s` segment index and
     * drops only the tiny 0..9s intra-segment offset.
     */
    private suspend fun decodeSegmentedFmp4Track(
        ctx: android.content.Context,
        track: AudioTrack,
        providerName: String,
        resolved: com.hiresia.audioplayer.streaming.ResolvedModularStream,
        seed: String,
        onTrackComplete: () -> Unit
    ) {
        val segUrls = resolved.segmentUrls
        if (segUrls.isEmpty()) {
            withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
            return
        }
        val segStartsMs = LongArray(segUrls.size)
        var accMs = 0L
        for (i in segUrls.indices) {
            segStartsMs[i] = accMs
            val dur = resolved.segmentDurationsMs.getOrNull(i)?.takeIf { it > 0L } ?: 10_000L
            accMs += dur
        }
        val totalSegMs = accMs

        fun mapTargetMsToSegment(targetMs: Long): Pair<Int, Long> {
            val clamped = targetMs.coerceIn(0L, (totalSegMs - 500L).coerceAtLeast(0L))
            var segIdx = 0
            for (i in segStartsMs.indices) {
                if (segStartsMs[i] <= clamped) segIdx = i else break
            }
            val intraOffset = (clamped - segStartsMs[segIdx]).coerceAtLeast(0L)
            return segIdx to intraOffset
        }

        var currentSegIdx = 0
        var intraSegSkipMs = 0L
        seekRequestedMs?.let { initSeek ->
            seekRequestedMs = null
            val (idx, off) = mapTargetMsToSegment(initSeek)
            currentSegIdx = idx
            intraSegSkipMs = off
        }

        val isMetered = com.hiresia.audioplayer.streaming.StreamCacheManager.isMeteredNetwork(ctx)
        while (currentCoroutineContext().isActive && isDecoding) {
            val segDs = com.hiresia.audioplayer.streaming.SegmentedFmp4MediaDataSource(
                context = ctx,
                cacheSeed = seed,
                initSegmentUrl = resolved.initSegmentUrl,
                mediaSegmentUrls = segUrls,
                userAgent = resolved.userAgent,
                isCancelled = { !isDecoding },
                isMetered = isMetered,
                startSegmentIndex = currentSegIdx
            )
            activeSegmentedSource = segDs
            var interruptedBySeek = false
            try {
                interruptedBySeek = decodeRealFile(
                    track = track,
                    onTrackComplete = onTrackComplete,
                    mediaDataSource = segDs,
                    isSegmentedSeekable = true,
                    initialDropMs = intraSegSkipMs
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$providerName fMP4 HLS playback error: ${e.message}")
                if (isDecoding && currentCoroutineContext().isActive) {
                    withContext(Dispatchers.Main) {
                        AudioPlayerController.setStreamBuffering(false)
                        AudioPlayerController.notifyStreamError(
                            com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                                "Gagal memutar $providerName (${e.message ?: "Stream error"})",
                                "Failed to play $providerName (${e.message ?: "Stream error"})"
                            )
                        )
                    }
                }
                return
            } finally {
                if (activeSegmentedSource === segDs) activeSegmentedSource = null
                try { segDs.abortNow() } catch (_: Exception) {}
            }

            if (interruptedBySeek && isDecoding && currentCoroutineContext().isActive) {
                val target = seekRequestedMs ?: break
                seekRequestedMs = null
                val (idx, off) = mapTargetMsToSegment(target)
                currentSegIdx = idx
                intraSegSkipMs = off
                withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(true) }
                continue
            }
            break
        }
    }

    private suspend fun decodeRealFile(
        track: AudioTrack,
        onTrackComplete: () -> Unit,
        httpHeaders: Map<String, String>? = null,
        mediaDataSource: android.media.MediaDataSource? = null,
        isSegmentedSeekable: Boolean = false,
        initialDropMs: Long = 0L
    ): Boolean {
        var pfd: ParcelFileDescriptor? = null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val isRemoteSource = mediaDataSource != null ||
            track.path.startsWith("http://", true) ||
            track.path.startsWith("https://", true)

        try {
            if (mediaDataSource != null) {
                extractor.setDataSource(mediaDataSource)
            } else if (track.path.startsWith("http://", true) || track.path.startsWith("https://", true)) {
                extractor.setDataSource(track.path, httpHeaders ?: emptyMap())
            } else if (track.path.startsWith("content://")) {
                val uri = android.net.Uri.parse(track.path)
                try {
                    extractor.setDataSource(com.hiresia.audioplayer.HiresiaApplication.instance, uri, null)
                } catch (e: Exception) {
                    try {
                        pfd = com.hiresia.audioplayer.HiresiaApplication.instance.contentResolver.openFileDescriptor(uri, "r")
                        if (pfd != null) {
                            extractor.setDataSource(pfd.fileDescriptor)
                        } else if (track.rawPath.isNotEmpty()) {
                            extractor.setDataSource(track.rawPath)
                        }
                    } catch (e2: Exception) {
                        if (track.rawPath.isNotEmpty() && File(track.rawPath).canRead()) {
                            extractor.setDataSource(track.rawPath)
                        } else {
                            throw e2
                        }
                    }
                }
            } else {
                extractor.setDataSource(track.path)
            }
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrackIndex < 0 || audioFormat == null) {
                if (isRemoteSource) {
                    throw java.io.IOException("No audio track found in remote stream")
                }
                Log.w(TAG, "No audio track found in ${track.path}, falling back to synth")
                generateSyntheticStream(track, onTrackComplete)
                return false
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            if (isRemoteSource) {
                withContext(Dispatchers.Main) { AudioPlayerController.setStreamBuffering(false) }
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var isInputEos = false
            var isOutputEos = false

            var decoderChannels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else track.channels.coerceAtLeast(1)

            var decoderSampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else track.sampleRate

            // Standard Android MediaCodec decoder output default is 16-bit integer PCM
            var decoderEncoding = 2 // AudioFormat.ENCODING_PCM_16BIT

            // Sync real duration discovered from MediaExtractor header (critical for Google Drive / Open Folder seekbar!)
            if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                val extractedDurMs = audioFormat.getLong(MediaFormat.KEY_DURATION) / 1000L
                if (extractedDurMs > 0L) {
                    withContext(Dispatchers.Main) {
                        AudioPlayerController.updateCurrentTrackDuration(extractedDurMs)
                    }
                }
            }

            val detectedBitDepth = when {
                audioFormat.containsKey("bits-per-sample") -> audioFormat.getInteger("bits-per-sample").coerceIn(16, 32)
                audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) -> when (audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                    21 -> 24
                    22, 4 -> 32
                    else -> 16
                }
                else -> if (track.bitDepth >= 24) track.bitDepth else 16
            }

            // If real file sample rate or bit depth differs from what AudioEngine was prepared with, update immediately!
            if (decoderSampleRate > 0 && (decoderSampleRate != track.sampleRate || detectedBitDepth != track.bitDepth)) {
                Log.i(TAG, "Audio file native format ($decoderSampleRate Hz / $detectedBitDepth-bit) differs from track (${track.sampleRate} Hz / ${track.bitDepth}-bit). Syncing AudioEngine!")
                AudioUtilsJNI.AudioServer_updateAudioFormat(decoderSampleRate, detectedBitDepth, decoderChannels)
                withContext(Dispatchers.Main) {
                    AudioPlayerController.updateCurrentTrackFormat(decoderSampleRate, detectedBitDepth, decoderChannels)
                }
            }

            // Apply any initial restore seek BEFORE pausing/decoding so resume plays from exact saved timestamp
            if (!isSegmentedSeekable) {
                seekRequestedMs?.let { initialTargetMs ->
                    seekRequestedMs = null
                    if (initialTargetMs > 0L) {
                        extractor.seekTo(initialTargetMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                    }
                }
            }

            val intPcmBuffer = IntArray(4096 * 2)
            var dropBasePtsUs: Long = -1L
            val initialDropUs: Long = initialDropMs.coerceAtLeast(0L) * 1000L
            var abortedForSegmentSeek = false

            while (currentCoroutineContext().isActive && isDecoding && !isOutputEos) {
                if (isPaused) {
                    if (isSegmentedSeekable && seekRequestedMs != null) {
                        abortedForSegmentSeek = true
                        break
                    }
                    delay(25)
                    continue
                }

                // If audio ring buffer has plenty of frames (> 48,000 frames), wait gently
                while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 48000) {
                    if (seekRequestedMs != null) break
                    delay(15)
                }

                // Handle Seek
                if (seekRequestedMs != null) {
                    if (isSegmentedSeekable) {
                        abortedForSegmentSeek = true
                        break
                    }
                    val targetMs = seekRequestedMs!!
                    seekRequestedMs = null
                    extractor.seekTo(targetMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    isInputEos = false
                }

                // Feed input buffers
                if (!isInputEos) {
                    val inputBufIndex = codec.dequeueInputBuffer(5000L)
                    if (inputBufIndex >= 0) {
                        val inputBuf = codec.getInputBuffer(inputBufIndex)
                        if (inputBuf != null) {
                            val sampleSize = extractor.readSampleData(inputBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inputBufIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                isInputEos = true
                            } else {
                                val pts = extractor.sampleTime
                                codec.queueInputBuffer(inputBufIndex, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                // Drain output buffers
                val outputBufIndex = codec.dequeueOutputBuffer(bufferInfo, 5000L)
                if (outputBufIndex >= 0) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        isOutputEos = true
                    }

                    if (bufferInfo.size > 0) {
                        if (initialDropUs > 0L) {
                            if (dropBasePtsUs < 0L) dropBasePtsUs = bufferInfo.presentationTimeUs
                            if ((bufferInfo.presentationTimeUs - dropBasePtsUs) < initialDropUs) {
                                codec.releaseOutputBuffer(outputBufIndex, false)
                                continue
                            }
                        }
                        val outBuf = codec.getOutputBuffer(outputBufIndex)
                        if (outBuf != null) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            var bytesPerSample = when (decoderEncoding) {
                                4 -> 4   // AudioFormat.ENCODING_PCM_FLOAT
                                22 -> 4  // AudioFormat.ENCODING_PCM_32BIT
                                21 -> 3  // AudioFormat.ENCODING_PCM_24BIT_PACKED
                                else -> 2 // AudioFormat.ENCODING_PCM_16BIT
                            }

                            // Sanity check: buffer size must be divisible by frame size
                            if (decoderChannels > 0 && (bufferInfo.size % (decoderChannels * bytesPerSample)) != 0) {
                                if (bufferInfo.size % (decoderChannels * 2) == 0) {
                                    bytesPerSample = 2
                                    decoderEncoding = 2
                                }
                            }

                            val frameBytes = (decoderChannels * bytesPerSample).coerceAtLeast(1)
                            var intIdx = 0

                            // Fully drain outBuf directly into bit-exact left-justified int32 PCM!
                            while (outBuf.remaining() >= frameBytes) {
                                if (intIdx + 2 > intPcmBuffer.size) {
                                    AudioUtilsJNI.AudioServer_queueAudioInt32(intPcmBuffer, intIdx / 2)
                                    intIdx = 0
                                }

                                val left: Int = when {
                                    bytesPerSample == 4 && decoderEncoding == 4 -> {
                                        (outBuf.float.coerceIn(-1.0f, 1.0f).toDouble() * 2147483647.0).toInt()
                                    }
                                    bytesPerSample == 4 -> outBuf.int
                                    bytesPerSample == 3 -> {
                                        val b0 = outBuf.get().toInt() and 0xFF
                                        val b1 = outBuf.get().toInt() and 0xFF
                                        val b2 = outBuf.get().toInt() and 0xFF
                                        (b2 shl 24) or (b1 shl 16) or (b0 shl 8)
                                    }
                                    else -> outBuf.short.toInt() shl 16
                                }

                                val right: Int = if (decoderChannels >= 2) {
                                    when {
                                        bytesPerSample == 4 && decoderEncoding == 4 -> {
                                            (outBuf.float.coerceIn(-1.0f, 1.0f).toDouble() * 2147483647.0).toInt()
                                        }
                                        bytesPerSample == 4 -> outBuf.int
                                        bytesPerSample == 3 -> {
                                            val b0 = outBuf.get().toInt() and 0xFF
                                            val b1 = outBuf.get().toInt() and 0xFF
                                            val b2 = outBuf.get().toInt() and 0xFF
                                            (b2 shl 24) or (b1 shl 16) or (b0 shl 8)
                                        }
                                        else -> outBuf.short.toInt() shl 16
                                    }
                                } else {
                                    left
                                }

                                if (decoderChannels > 2) {
                                    val skipBytes = (decoderChannels - 2) * bytesPerSample
                                    if (outBuf.remaining() >= skipBytes) {
                                        outBuf.position(outBuf.position() + skipBytes)
                                    }
                                }

                                intPcmBuffer[intIdx++] = left
                                intPcmBuffer[intIdx++] = right
                            }

                            if (intIdx > 0) {
                                AudioUtilsJNI.AudioServer_queueAudioInt32(intPcmBuffer, intIdx / 2)
                                intIdx = 0
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outputBufIndex, false)
                } else if (outputBufIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val newFormat = codec.outputFormat
                    Log.i(TAG, "Decoder output format changed: $newFormat")
                    var formatChanged = false
                    if (newFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        val newCh = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (newCh != decoderChannels && newCh > 0) {
                            decoderChannels = newCh
                            formatChanged = true
                        }
                    }
                    if (newFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        val newEnc = newFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        if (newEnc != decoderEncoding && newEnc > 0) {
                            decoderEncoding = newEnc
                            formatChanged = true
                        }
                    } else if (newFormat.containsKey("bits-per-sample")) {
                        val bps = newFormat.getInteger("bits-per-sample")
                        val newEnc = when (bps) {
                            24 -> 21
                            32 -> 22
                            else -> 2
                        }
                        if (newEnc != decoderEncoding) {
                            decoderEncoding = newEnc
                            formatChanged = true
                        }
                    }
                    if (newFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        val newSr = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (newSr > 0 && newSr != decoderSampleRate) {
                            decoderSampleRate = newSr
                            formatChanged = true
                        }
                    }
                    if (formatChanged) {
                        val bitDepth = when (decoderEncoding) {
                            21 -> 24
                            22, 4 -> 32
                            else -> if (track.bitDepth >= 24) track.bitDepth else 16
                        }
                        Log.i(TAG, "Syncing AudioEngine format: $decoderSampleRate Hz, $bitDepth-bit, $decoderChannels ch")
                        AudioUtilsJNI.AudioServer_updateAudioFormat(decoderSampleRate, bitDepth, decoderChannels)
                        withContext(Dispatchers.Main) {
                            AudioPlayerController.updateCurrentTrackFormat(decoderSampleRate, bitDepth, decoderChannels)
                        }
                    }
                } else if (outputBufIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    delay(2)
                }
            }

            if (abortedForSegmentSeek) {
                return true
            }

            // Wait for remaining audio in the ring buffer to finish playing
            var drainWaitMs = 0
            while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 32 && drainWaitMs < 2000) {
                if (isSegmentedSeekable && seekRequestedMs != null) {
                    return true
                }
                delay(30)
                drainWaitMs += 30
            }

            if (currentCoroutineContext().isActive && isOutputEos && isDecoding && !(isSegmentedSeekable && seekRequestedMs != null)) {
                val chunkedDs = mediaDataSource as? com.hiresia.audioplayer.streaming.ChunkedHttpMediaDataSource
                val fatalCode = chunkedDs?.lastFatalHttpCode ?: 0
                if (fatalCode != 0) {
                    Log.w(TAG, "Remote stream ended prematurely due to HTTP $fatalCode (${track.title}); suppressing false track skip.")
                    withContext(Dispatchers.Main) {
                        AudioPlayerController.pause()
                        AudioPlayerController.setStreamBuffering(false)
                        val msg = if (fatalCode == 403) {
                            com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                                "Stream dibatasi oleh server (HTTP 403). Coba putar dari sumber lain.",
                                "Stream restricted by server (HTTP 403). Try playing from another source."
                            )
                        } else {
                            com.hiresia.audioplayer.repository.AppLanguageManager.tr(
                                "Stream terputus oleh server (HTTP $fatalCode)",
                                "Stream interrupted by server (HTTP $fatalCode)"
                            )
                        }
                        AudioPlayerController.notifyStreamError(msg)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        onTrackComplete()
                    }
                }
            }
            return false

        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (e: Exception) {}
            try {
                extractor.release()
            } catch (e: Exception) {}
            try {
                pfd?.close()
            } catch (e: Exception) {}
        }
    }

    private suspend fun generateSyntheticStream(track: AudioTrack, onTrackComplete: () -> Unit) {
        val sampleRate = if (track.sampleRate in 44100..384000) track.sampleRate else 48000
        val blockSize = 512
        val floatBuf = FloatArray(blockSize * 2)

        var sampleIndex = 0L
        val totalSamples = (track.durationMs * sampleRate) / 1000L

        // Musical frequencies (Harmonious Audiophile Chords: F#min7 / A Major / E chord)
        val chordFreqs = when (track.id.toInt() % 4) {
            0 -> floatArrayOf(220.0f, 277.18f, 329.63f, 440.0f) // A Major
            1 -> floatArrayOf(185.0f, 220.0f, 277.18f, 370.0f)  // F# Minor
            2 -> floatArrayOf(196.0f, 246.94f, 293.66f, 392.0f) // G Major
            else -> floatArrayOf(164.81f, 207.65f, 246.94f, 329.63f) // E Major
        }

        while (currentCoroutineContext().isActive && isDecoding && (totalSamples <= 0 || sampleIndex < totalSamples)) {
            if (isPaused) {
                seekRequestedMs?.let { targetMs ->
                    seekRequestedMs = null
                    sampleIndex = (targetMs * sampleRate) / 1000L
                }
                delay(20)
                continue
            }

            seekRequestedMs?.let { targetMs ->
                seekRequestedMs = null
                sampleIndex = (targetMs * sampleRate) / 1000L
            }

            var bufIdx = 0
            for (f in 0 until blockSize) {
                val t = (sampleIndex + f).toDouble() / sampleRate
                val envelope = 0.85 + 0.15 * sin(2.0 * Math.PI * 0.25 * t)

                var sigL = 0.0
                var sigR = 0.0

                for (i in chordFreqs.indices) {
                    val freq = chordFreqs[i]
                    val pan = 0.3 * sin(2.0 * Math.PI * 0.1 * t + i)
                    val note = sin(2.0 * Math.PI * freq * t) * (0.22 / (i + 1))
                    sigL += note * (0.5 - pan)
                    sigR += note * (0.5 + pan)
                }

                floatBuf[bufIdx++] = (sigL * envelope).toFloat().coerceIn(-1.0f, 1.0f)
                floatBuf[bufIdx++] = (sigR * envelope).toFloat().coerceIn(-1.0f, 1.0f)
            }

            sampleIndex += blockSize
            AudioUtilsJNI.AudioServer_queueAudioFloat(floatBuf, blockSize)

            // Pacing delay matched to current sample rate
            val delayMs = ((blockSize * 1000L) / sampleRate).coerceAtLeast(1L)
            delay(delayMs)
        }

        // Wait for remaining audio to play out
        var drainWaitMs = 0
        while (currentCoroutineContext().isActive && isDecoding && !isPaused && AudioUtilsJNI.AudioServer_getQueuedFrames() > 32 && drainWaitMs < 2000) {
            delay(30)
            drainWaitMs += 30
        }

        if (currentCoroutineContext().isActive && isDecoding && sampleIndex >= totalSamples && totalSamples > 0) {
            withContext(Dispatchers.Main) {
                onTrackComplete()
            }
        }
    }
}
