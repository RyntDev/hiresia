package com.hiresia.audioplayer.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class StreamDownloadResult(
    val file: File?,
    val errorReason: String? = null
)

/**
 * Rotating app-private disk cache + resilient multi-host HTTP opener for Hi-Res streams
 * (Internet Archive FLAC, Audius, OpenSubsonic/Navidrome/Jellyfin `format=raw`, and Direct URLs).
 */
object StreamCacheManager {
    private const val TAG = "StreamCacheManager"
    private const val CACHE_DIR_NAME = "hiresia_stream_cache"
    private const val MAX_CACHE_BYTES = 300L * 1024L * 1024L // 300 MB LRU cap

    fun isMeteredNetwork(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.isActiveNetworkMetered == true
        } catch (_: Exception) {
            false
        }
    }

    private fun getCacheDir(context: Context): File {
        val dir = File(context.cacheDir, CACHE_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun cacheKey(keySource: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(keySource.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            sb.append(String.format("%02x", bytes[i]))
        }
        return sb.toString()
    }

    fun stableSeedFor(streamUrl: String, hintPath: String): String {
        return when {
            hintPath.startsWith("subsonic://") -> hintPath
            hintPath.startsWith("jellyfin://") -> hintPath
            hintPath.startsWith("gdrive://") -> hintPath
            hintPath.startsWith("openfolder://") -> hintPath
            hintPath.startsWith("sc://") -> hintPath
            hintPath.startsWith("ia://") -> hintPath
            else -> streamUrl
        }
    }

    fun getCachedFile(context: Context, streamUrl: String, hintPath: String): File? {
        val dir = getCacheDir(context)
        val hash = cacheKey(stableSeedFor(streamUrl, hintPath))
        val existing = dir.listFiles()?.firstOrNull {
            it.name.startsWith("$hash.") && !it.name.endsWith(".tmp") && it.length() > 1024
        }
        if (existing != null) {
            existing.setLastModified(System.currentTimeMillis())
        }
        return existing
    }

    fun prepareCacheTarget(
        context: Context,
        streamUrl: String,
        hintPath: String,
        contentType: String?
    ): Pair<File, File> {
        val dir = getCacheDir(context)
        val hash = cacheKey(stableSeedFor(streamUrl, hintPath))
        val ext = guessExtension(streamUrl, hintPath, contentType)
        return File(dir, "$hash.$ext") to File(dir, "$hash.$ext.tmp")
    }

    fun commitTempFile(context: Context, tmpFile: File, finalFile: File) {
        try {
            if (!tmpFile.exists() || tmpFile.length() < 512) {
                tmpFile.delete()
                return
            }
            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            trimCacheIfNeeded(getCacheDir(context))
            Log.i(TAG, "Stream cached cleanly: ${finalFile.name} (${finalFile.length()} bytes)")
        } catch (e: Exception) {
            Log.w(TAG, "commitTempFile warning: ${e.message}")
            try { tmpFile.delete() } catch (_: Exception) {}
        }
    }

    fun buildCandidateUrls(streamUrl: String, hintPath: String): List<String> {
        return listOf(streamUrl)
    }

    fun openResilientConnection(
        streamUrl: String,
        hintPath: String,
        isCancelled: () -> Boolean,
        onConnCreated: ((HttpURLConnection) -> Unit)? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<HttpURLConnection?, String?> {
        val candidates = buildCandidateUrls(streamUrl, hintPath)
        val maxAttempts = maxOf(candidates.size, 3)
        var lastReason = "Connection failed"

        for (attempt in 0 until maxAttempts) {
            if (isCancelled()) return null to "Cancelled"
            val targetUrl = candidates[attempt % candidates.size]
            try {
                val conn = openFollowingRedirects(
                    initialUrl = targetUrl,
                    isCancelled = isCancelled,
                    onConnCreated = onConnCreated,
                    extraHeaders = extraHeaders
                )
                val code = conn.responseCode
                if (code in 200..299) {
                    return conn to null
                }
                lastReason = "HTTP $code"
                Log.w(TAG, "Stream attempt ${attempt + 1}/$maxAttempts failed ($lastReason) for $targetUrl")
                conn.disconnect()
                // Don't burn retries on permanent 404/403 unless trying a different Audius discovery node
                if ((code == 404 || code == 403) && candidates.size == 1) {
                    return null to lastReason
                }
            } catch (e: Exception) {
                lastReason = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "Stream attempt ${attempt + 1}/$maxAttempts error ($lastReason) for $targetUrl")
            }
            if (!isCancelled() && attempt + 1 < maxAttempts) {
                try { Thread.sleep(350L * (attempt + 1)) } catch (_: InterruptedException) { break }
            }
        }
        return null to lastReason
    }

    private fun guessExtension(url: String, hintPath: String, contentType: String?): String {
        val check = listOf(hintPath, url.substringBefore('?'))
        val known = listOf("flac", "wav", "dsf", "dff", "alac", "m4a", "wv", "tta", "aiff", "aif", "ogg", "opus", "webm", "mp3")
        for (s in check) {
            val ext = s.substringAfterLast('.', "").lowercase()
            if (ext in known) return ext
        }
        val ct = contentType?.lowercase() ?: ""
        return when {
            ct.contains("flac") -> "flac"
            ct.contains("wav") -> "wav"
            ct.contains("mp4") || ct.contains("m4a") || ct.contains("alac") -> "m4a"
            ct.contains("webm") -> "webm"
            ct.contains("opus") -> "opus"
            ct.contains("ogg") -> "ogg"
            ct.contains("mpeg") || ct.contains("mp3") -> "mp3"
            else -> "flac"
        }
    }

    fun getOrDownload(
        context: Context,
        streamUrl: String,
        hintPath: String,
        isCancelled: () -> Boolean,
        onConnCreated: ((HttpURLConnection) -> Unit)? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): StreamDownloadResult {
        getCachedFile(context, streamUrl, hintPath)?.let { existing ->
            Log.i(TAG, "Stream cache HIT: ${existing.name} (${existing.length()} bytes)")
            return StreamDownloadResult(existing, null)
        }

        val (conn, openErr) = openResilientConnection(streamUrl, hintPath, isCancelled, onConnCreated, extraHeaders)
        if (conn == null) {
            return StreamDownloadResult(null, openErr ?: "Unable to connect")
        }

        var tmpFile: File? = null
        try {
            val (finalFile, temp) = prepareCacheTarget(context, streamUrl, hintPath, conn.contentType)
            tmpFile = temp

            conn.inputStream.use { input ->
                FileOutputStream(temp).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (isCancelled()) return StreamDownloadResult(null, "Cancelled")
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read > 0) out.write(buf, 0, read)
                    }
                    out.flush()
                }
            }

            if (isCancelled() || !temp.exists() || temp.length() < 256) {
                temp.delete()
                return StreamDownloadResult(null, if (isCancelled()) "Cancelled" else "Empty stream")
            }

            commitTempFile(context, temp, finalFile)
            return StreamDownloadResult(finalFile, null)
        } catch (e: Exception) {
            Log.w(TAG, "Stream download error: ${e.message}")
            try { tmpFile?.delete() } catch (_: Exception) {}
            return StreamDownloadResult(null, e.message ?: e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(
        initialUrl: String,
        maxHops: Int = 8,
        isCancelled: () -> Boolean = { false },
        onConnCreated: ((HttpURLConnection) -> Unit)? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0 until maxHops) {
            if (isCancelled()) throw IllegalStateException("Cancelled")
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 5500
                readTimeout = 14000
                setRequestProperty("User-Agent", extraHeaders["User-Agent"] ?: "Hiresia/1.1.5 (Android; Bit-Perfect Audio)")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Connection", "keep-alive")
                setRequestProperty("Icy-MetaData", "0")
                for ((k, v) in extraHeaders) {
                    if (!k.equals("User-Agent", true)) setRequestProperty(k, v)
                }
            }
            onConnCreated?.invoke(conn)
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Empty redirect location")
                currentUrl = URL(URL(currentUrl), loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun trimCacheIfNeeded(dir: File) {
        try {
            val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= MAX_CACHE_BYTES) return
            val oldestFirst = files.sortedBy { it.lastModified() }
            for (f in oldestFirst) {
                if (total <= MAX_CACHE_BYTES * 8 / 10) break
                val len = f.length()
                if (f.delete()) {
                    total -= len
                }
            }
        } catch (_: Exception) {}
    }

    fun clearCache(context: Context) {
        try {
            getCacheDir(context).listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {}
    }
}
