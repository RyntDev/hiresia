package com.hiresia.audioplayer.streaming

import android.content.Context
import android.media.MediaDataSource
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Progressive fMP4 HLS MediaDataSource.
 * Downloads `init.mp4` + `data000.m4s` (~180 KB) first so playback starts in <0.5s,
 * then streams remaining `.m4s` segments sequentially into a local temp `.m4a` file while
 * MediaExtractor reads concurrently. Commits the complete `.m4a` to StreamCacheManager on finish!
 */
class SegmentedFmp4MediaDataSource(
    private val context: Context,
    private val cacheSeed: String,
    private val initSegmentUrl: String,
    private val mediaSegmentUrls: List<String>,
    private val userAgent: String,
    private val isCancelled: () -> Boolean,
    isMetered: Boolean = false,
    private val startSegmentIndex: Int = 0
) : MediaDataSource() {

    companion object {
        private const val TAG = "SegmentedFmp4Source"
        private const val CELLULAR_LOOKAHEAD_BYTES = 420L * 1024L  // ~20s lookahead on Cellular (saves ~85% skip data!)
        private const val WIFI_LOOKAHEAD_BYTES = 768L * 1024L      // ~38s lookahead on Wi-Fi
        private val dlScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    private val maxLookaheadBytes: Long = if (isMetered) CELLULAR_LOOKAHEAD_BYTES else WIFI_LOOKAHEAD_BYTES
    private val targetPair = StreamCacheManager.prepareCacheTarget(context, cacheSeed, cacheSeed, "audio/mp4")
    private val finalFile: File = targetPair.first
    private val tmpFile: File = if (startSegmentIndex == 0) {
        targetPair.second
    } else {
        File(targetPair.second.parentFile, "${targetPair.second.name}.seek_${startSegmentIndex}_${System.nanoTime()}")
    }

    private val syncLock = Object()
    @Volatile private var writtenBytes: Long = 0L
    @Volatile private var lastReadPos: Long = 0L
    @Volatile private var downloadFinished: Boolean = false
    @Volatile private var downloadSucceeded: Boolean = false
    @Volatile private var closed: Boolean = false
    @Volatile private var activeConn: HttpURLConnection? = null
    @Volatile private var readerRaf: RandomAccessFile? = null

    init {
        startBackgroundDownloader()
    }

    private fun startBackgroundDownloader() {
        dlScope.launch {
            var fos: FileOutputStream? = null
            var allOk = true
            try {
                if (tmpFile.exists()) tmpFile.delete()
                fos = FileOutputStream(tmpFile)
                val safeStart = startSegmentIndex.coerceIn(0, (mediaSegmentUrls.size - 1).coerceAtLeast(0))
                val orderedUrls = ArrayList<String>((mediaSegmentUrls.size - safeStart) + 1).apply {
                    if (initSegmentUrl.isNotBlank()) add(initSegmentUrl)
                    for (i in safeStart until mediaSegmentUrls.size) {
                        add(mediaSegmentUrls[i])
                    }
                }
                val buf = ByteArray(16 * 1024)
                for ((segIdx, segUrl) in orderedUrls.withIndex()) {
                    if (closed || isCancelled()) {
                        allOk = false
                        break
                    }
                    // Playhead-paced lookahead: always fetch init + first 2 segments immediately for instant start,
                    // then pause downloading whenever buffer is >= 20-38 seconds ahead of playback to save mobile data!
                    if (segIdx >= 3) {
                        synchronized(syncLock) {
                            while (!closed && !isCancelled() && (writtenBytes - lastReadPos) > maxLookaheadBytes) {
                                try {
                                    syncLock.wait(200L)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        }
                        if (closed || isCancelled()) {
                            allOk = false
                            break
                        }
                    }
                    val conn = (URL(segUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5500
                        readTimeout = 10000
                        setRequestProperty("User-Agent", userAgent)
                        setRequestProperty("Accept", "*/*")
                    }
                    activeConn = conn
                    try {
                        if (conn.responseCode !in 200..299) {
                            Log.w(TAG, "Segment HTTP ${conn.responseCode}: $segUrl")
                            allOk = false
                            break
                        }
                        conn.inputStream.use { input ->
                            while (!closed && !isCancelled()) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    fos.write(buf, 0, n)
                                    fos.flush()
                                    synchronized(syncLock) {
                                        writtenBytes += n
                                        syncLock.notifyAll()
                                    }
                                }
                            }
                        }
                    } finally {
                        if (activeConn === conn) activeConn = null
                        try { conn.disconnect() } catch (_: Exception) {}
                    }
                }
                downloadSucceeded = allOk && !closed && !isCancelled() && writtenBytes > 512L
            } catch (e: Exception) {
                if (!closed && !isCancelled()) {
                    Log.w(TAG, "Segmented download error: ${e.message}")
                }
                downloadSucceeded = false
            } finally {
                try { fos?.close() } catch (_: Exception) {}
                synchronized(syncLock) {
                    downloadFinished = true
                    syncLock.notifyAll()
                }
                if (startSegmentIndex == 0 && downloadSucceeded && tmpFile.exists()) {
                    // Copy cleanly to final cache file only when started from segment 0
                    try {
                        tmpFile.copyTo(finalFile, overwrite = true)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    override fun getSize(): Long {
        // Return -1L while streaming so MediaExtractor never seeks past buffered bytes to EOF!
        return if (downloadFinished) writtenBytes else -1L
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || isCancelled() || position < 0L) return -1
        if (size <= 0) return 0

        synchronized(syncLock) {
            if (position > lastReadPos) {
                lastReadPos = position
                syncLock.notifyAll()
            }
            while (!closed && !isCancelled() && !downloadFinished && writtenBytes <= position) {
                try {
                    syncLock.wait(150L)
                } catch (_: InterruptedException) {
                    return -1
                }
            }
            if (closed || isCancelled()) return -1
            if (position >= writtenBytes) return -1
        }

        return try {
            var raf = readerRaf
            if (raf == null) {
                raf = RandomAccessFile(tmpFile, "r")
                readerRaf = raf
            }
            val avail = (writtenBytes - position).coerceAtMost(size.toLong()).toInt()
            if (avail <= 0) return -1
            raf.seek(position)
            raf.read(buffer, offset, avail)
        } catch (e: Exception) {
            Log.w(TAG, "readAt($position) error: ${e.message}")
            -1
        }
    }

    fun abortNow() {
        closed = true
        val conn = activeConn
        activeConn = null
        if (conn != null) {
            dlScope.launch {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
        synchronized(syncLock) { syncLock.notifyAll() }
        try { readerRaf?.close() } catch (_: Exception) {}
        readerRaf = null
        try { tmpFile.delete() } catch (_: Exception) {}
    }

    override fun close() {
        abortNow()
    }
}

