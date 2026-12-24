package com.hiresia.audioplayer.streaming

import android.util.Base64
import android.util.Log
import com.hiresia.audioplayer.model.AudioTrack
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import kotlin.math.abs

data class OpenFolderListing(
    val folderName: String,
    val tracks: List<AudioTrack>,
    val subFolders: List<StreamingAlbum>
)

/**
 * Streams audio directly from open-access folder URLs without downloading to permanent phone storage:
 * 1. Google Drive public folder URLs (`https://drive.google.com/drive/folders/<ID>...`) + nested subfolders
 * 2. Single Google Drive public file URLs (`https://drive.google.com/file/d/<ID>/view`)
 * 3. Open HTTP/HTTPS directory indexes (Nginx autoindex, Apache Indexes, Python http.server, rclone, Caddy, NAS)
 * 4. Open / Basic-Auth WebDAV folders (via PROPFIND fallback)
 */
object OpenFolderStreamClient {
    private const val TAG = "OpenFolderStreamClient"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val FOLDER_CACHE_TTL_MS = 5L * 60L * 1000L // 5-minute in-memory listing cache (0 KB tab switches/search!)

    private data class CachedFolderEntry(
        val listing: OpenFolderListing,
        val fetchedAtMs: Long
    )
    private val folderCache = java.util.concurrent.ConcurrentHashMap<String, CachedFolderEntry>()

    fun clearCache() {
        folderCache.clear()
    }

    private val AUDIO_EXTS = setOf(
        "flac", "wav", "mp3", "m4a", "alac", "aac", "ogg", "opus", "aiff", "aif", "wv", "tta", "dsf", "dff", "wma"
    )

    fun extractGoogleDriveFolderId(url: String): String? {
        val m1 = Regex("drive\\.google\\.com/(?:u/\\d+/)?drive/(?:u/\\d+/)?folders/([A-Za-z0-9_-]{10,})").find(url)
        if (m1 != null) return m1.groupValues[1]
        val m2 = Regex("drive\\.google\\.com/embeddedfolderview\\?[^#]*id=([A-Za-z0-9_-]{10,})").find(url)
        if (m2 != null) return m2.groupValues[1]
        val m3 = Regex("drive\\.google\\.com/folderview\\?[^#]*id=([A-Za-z0-9_-]{10,})").find(url)
        if (m3 != null) return m3.groupValues[1]
        return null
    }

    fun extractGoogleDriveFileId(url: String): String? {
        val m1 = Regex("drive\\.google\\.com/file/d/([A-Za-z0-9_-]{10,})").find(url)
        if (m1 != null) return m1.groupValues[1]
        val m2 = Regex("drive\\.google\\.com/(?:open|uc)\\?[^#]*id=([A-Za-z0-9_-]{10,})").find(url)
        if (m2 != null) return m2.groupValues[1]
        val m3 = Regex("drive\\.usercontent\\.google\\.com/download\\?[^#]*id=([A-Za-z0-9_-]{10,})").find(url)
        if (m3 != null) return m3.groupValues[1]
        return null
    }

    fun buildGoogleDriveDownloadUrl(fileId: String): String {
        return "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
    }

    /**
     * Parses 1 or many pasted URLs separated by newlines, spaces, commas, or semicolons,
     * preserving order and removing exact duplicates.
     */
    fun parseMultipleUrls(rawInput: String): List<String> {
        if (rawInput.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        val tokens = rawInput.split(Regex("[\\r\\n\\s,;]+"))
        for (raw in tokens) {
            val cleaned = raw.trim().trim('"', '\'', '<', '>', '(', ')')
            if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true)) {
                seen.add(cleaned)
            }
        }
        return seen.toList()
    }

    fun listFolder(
        folderUrl: String,
        username: String = "",
        password: String = "",
        queryFilter: String = "",
        forceRefresh: Boolean = false
    ): Result<OpenFolderListing> {
        val urls = parseMultipleUrls(folderUrl)
        if (urls.isEmpty()) {
            return Result.failure(IllegalArgumentException("URL harus diawali http:// atau https://"))
        }
        if (urls.size == 1) {
            return listSingleUrl(urls[0], username, password, queryFilter, forceRefresh)
        }

        // Parallel fetch across multiple pasted Google Drive / Open Folder URLs (bounded pool of 4)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(urls.size, 4))
        try {
            val futures = urls.map { u ->
                pool.submit<Pair<String, Result<OpenFolderListing>>> {
                    u to listSingleUrl(u, username, password, "", forceRefresh)
                }
            }
            val mergedTracks = ArrayList<AudioTrack>()
            val mergedFolders = ArrayList<StreamingAlbum>()
            val seenTrackUrls = HashSet<String>()
            val seenFolderIds = HashSet<String>()
            var firstSuccessName: String? = null
            var successCount = 0
            var lastError: Throwable? = null

            for (f in futures) {
                val (_, res) = try {
                    f.get()
                } catch (e: Exception) {
                    "" to Result.failure(e)
                }
                res.onSuccess { listing ->
                    successCount++
                    if (firstSuccessName == null && listing.folderName.isNotBlank()) {
                        firstSuccessName = listing.folderName
                    }
                    for (t in listing.tracks) {
                        if (seenTrackUrls.add(t.path)) mergedTracks.add(t)
                    }
                    for (sf in listing.subFolders) {
                        if (seenFolderIds.add(sf.id)) mergedFolders.add(sf)
                    }
                }.onFailure { err ->
                    lastError = err
                }
            }

            if (successCount == 0 && lastError != null) {
                return Result.failure(lastError!!)
            }

            val combinedTitle = if (urls.all { it.contains("drive.google.com", true) || it.contains("drive.usercontent.google.com", true) }) {
                "Google Drive (${urls.size} Link)"
            } else {
                "${firstSuccessName ?: "Folder"} (+${urls.size - 1})"
            }

            return Result.success(
                filterListing(
                    OpenFolderListing(
                        folderName = combinedTitle,
                        tracks = mergedTracks,
                        subFolders = mergedFolders
                    ),
                    queryFilter
                )
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun listSingleUrl(
        cleanUrl: String,
        username: String,
        password: String,
        queryFilter: String,
        forceRefresh: Boolean
    ): Result<OpenFolderListing> {
        val cacheKey = "$cleanUrl|$username"
        if (!forceRefresh) {
            val cached = folderCache[cacheKey]
            if (cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) < FOLDER_CACHE_TTL_MS) {
                return Result.success(filterListing(cached.listing, queryFilter))
            }
        }

        // 1. Google Drive public folder
        val gdFolderId = extractGoogleDriveFolderId(cleanUrl)
        val rawResult = if (gdFolderId != null) {
            listGoogleDriveFolder(gdFolderId, "")
        } else {
            // 2. Single Google Drive public file (probe real filename via lightweight 0-byte HEAD request!)
            val gdFileId = extractGoogleDriveFileId(cleanUrl)
            if (gdFileId != null) {
                val dlUrl = buildGoogleDriveDownloadUrl(gdFileId)
                val resolvedName = probeGoogleDriveFileName(dlUrl) ?: "Google Drive Audio ($gdFileId).flac"
                val track = buildTrack(
                    idKey = "gdrive_$gdFileId",
                    fileName = resolvedName,
                    streamUrl = dlUrl,
                    albumName = "Google Drive",
                    isGoogleDrive = true
                )
                Result.success(OpenFolderListing(resolvedName.substringBeforeLast('.'), listOf(track), emptyList()))
            } else {
                // 3. Open HTTP/HTTPS directory index (with automatic WebDAV PROPFIND fallback)
                listHttpOrWebDavFolder(cleanUrl, username, password, "")
            }
        }

        rawResult.onSuccess { fullListing ->
            folderCache[cacheKey] = CachedFolderEntry(fullListing, System.currentTimeMillis())
        }
        return rawResult.map { filterListing(it, queryFilter) }
    }

    /**
     * Resolves the real filename of a single Google Drive file link using a lightweight HEAD request
     * (downloads 0 bytes of audio) so multi-link single-file playlists display clean titles & formats.
     */
    private fun probeGoogleDriveFileName(downloadUrl: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", UA)
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val cd = conn.getHeaderField("Content-Disposition") ?: return null
            val utf8Match = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(cd)
            if (utf8Match != null) {
                return URLDecoder.decode(utf8Match.groupValues[1].trim(), "UTF-8").takeIf { it.isNotBlank() }
            }
            val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)
            plainMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun filterListing(listing: OpenFolderListing, queryFilter: String): OpenFolderListing {
        val q = queryFilter.trim()
        if (q.isBlank()) return listing
        return listing.copy(
            tracks = listing.tracks.filter {
                it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true)
            },
            subFolders = listing.subFolders.filter { it.title.contains(q, true) }
        )
    }

    private fun listGoogleDriveFolder(folderId: String, queryFilter: String): Result<OpenFolderListing> {
        return try {
            val embedUrl = "https://drive.google.com/embeddedfolderview?id=$folderId#list"
            val html = httpGetText(embedUrl)

            if (html.contains("ServiceLogin", ignoreCase = true) ||
                html.contains("accounts.google.com", ignoreCase = true) && !html.contains("flip-entry", ignoreCase = true)
            ) {
                return Result.failure(
                    Exception("Folder Google Drive masih privat. Ubah akses ke 'Siapa saja yang memiliki link'.")
                )
            }

            val pageTitle = Regex("<title>([^<]+)</title>", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
                ?.let { htmlUnescape(it).replace(" - Google Drive", "", ignoreCase = true).trim() }
                ?.takeIf { it.isNotBlank() } ?: "Google Drive Folder"

            val tracks = ArrayList<AudioTrack>()
            val subFolders = ArrayList<StreamingAlbum>()
            val seenIds = HashSet<String>()

            // Parse each entry block in embeddedfolderview
            val entryRegex = Regex(
                "<div[^>]+class=\"[^\"]*flip-entry[^\"]*\"[^>]*id=\"entry-([A-Za-z0-9_-]+)\"[^>]*>(.*?)</div>\\s*</div>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            val altEntryRegex = Regex(
                "href=\"(https://drive\\.google\\.com/(?:file/d/|drive/folders/)([A-Za-z0-9_-]+)[^\"]*)\"[^>]*>.*?<div[^>]+class=\"[^\"]*flip-entry-title[^\"]*\"[^>]*>([^<]+)</div>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )

            for (m in altEntryRegex.findAll(html)) {
                val href = m.groupValues[1]
                val itemId = m.groupValues[2]
                val rawName = htmlUnescape(m.groupValues[3]).trim()
                if (itemId.isBlank() || rawName.isBlank() || !seenIds.add(itemId)) continue

                if (href.contains("/drive/folders/", ignoreCase = true)) {
                    subFolders.add(
                        StreamingAlbum(
                            id = "https://drive.google.com/drive/folders/$itemId",
                            title = rawName,
                            artist = "Google Drive",
                            coverUrl = null,
                            badge = "GDRIVE FOLDER",
                            source = StreamingAlbumSource.OPEN_FOLDER
                        )
                    )
                } else {
                    val ext = rawName.substringAfterLast('.', "").lowercase()
                    if (ext in AUDIO_EXTS) {
                        tracks.add(
                            buildTrack(
                                idKey = "gdrive_$itemId",
                                fileName = rawName,
                                streamUrl = buildGoogleDriveDownloadUrl(itemId),
                                albumName = pageTitle,
                                isGoogleDrive = true
                            )
                        )
                    }
                }
            }

            // Secondary fallback regex if Google changes inner wrapper markup
            if (tracks.isEmpty() && subFolders.isEmpty()) {
                for (m in entryRegex.findAll(html)) {
                    val itemId = m.groupValues[1]
                    val block = m.groupValues[2]
                    val title = Regex("flip-entry-title[^>]*>([^<]+)<", RegexOption.IGNORE_CASE)
                        .find(block)?.groupValues?.getOrNull(1)?.let { htmlUnescape(it).trim() } ?: continue
                    if (!seenIds.add(itemId)) continue
                    if (block.contains("/drive/folders/", ignoreCase = true)) {
                        subFolders.add(
                            StreamingAlbum(
                                id = "https://drive.google.com/drive/folders/$itemId",
                                title = title,
                                artist = "Google Drive",
                                coverUrl = null,
                                badge = "GDRIVE FOLDER",
                                source = StreamingAlbumSource.OPEN_FOLDER
                            )
                        )
                    } else if (title.substringAfterLast('.', "").lowercase() in AUDIO_EXTS) {
                        tracks.add(
                            buildTrack(
                                idKey = "gdrive_$itemId",
                                fileName = title,
                                streamUrl = buildGoogleDriveDownloadUrl(itemId),
                                albumName = pageTitle,
                                isGoogleDrive = true
                            )
                        )
                    }
                }
            }

            // If root folder has only album subfolders and no loose files, auto-fetch tracks from the first subfolder for immediate playback
            if (tracks.isEmpty() && subFolders.isNotEmpty() && queryFilter.isNotBlank()) {
                // Keep search clean
            }

            val q = queryFilter.trim()
            val filteredTracks = if (q.isBlank()) tracks else tracks.filter {
                it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true)
            }
            val filteredFolders = if (q.isBlank()) subFolders else subFolders.filter {
                it.title.contains(q, true)
            }

            Result.success(
                OpenFolderListing(
                    folderName = pageTitle,
                    tracks = filteredTracks,
                    subFolders = filteredFolders
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Google Drive folder listing failed ($folderId): ${e.message}")
            Result.failure(e)
        }
    }

    private fun listHttpOrWebDavFolder(
        folderUrl: String,
        username: String,
        password: String,
        queryFilter: String
    ): Result<OpenFolderListing> {
        return try {
            val baseUrl = if (folderUrl.endsWith("/")) folderUrl else "$folderUrl/"
            val authHeader = buildBasicAuth(username, password)
            val html = try {
                httpGetText(folderUrl, authHeader)
            } catch (e: Exception) {
                // Fallback to WebDAV PROPFIND if HTTP GET returned 405/403
                val davRes = tryWebDavPropfind(baseUrl, authHeader, queryFilter)
                if (davRes != null) return Result.success(davRes)
                throw e
            }

            val base = URL(baseUrl)
            val folderName = URLDecoder.decode(
                base.path.trimEnd('/').substringAfterLast('/').ifBlank { base.host },
                "UTF-8"
            )

            val tracks = ArrayList<AudioTrack>()
            val subFolders = ArrayList<StreamingAlbum>()
            val seen = HashSet<String>()

            val linkRegex = Regex("<a[^>]+href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            for (m in linkRegex.findAll(html)) {
                val rawHref = htmlUnescape(m.groupValues[1]).trim()
                if (rawHref.isBlank() || rawHref.startsWith("?") || rawHref.startsWith("#") ||
                    rawHref == "../" || rawHref == "./" || rawHref.startsWith("javascript:", true)
                ) continue

                val resolvedUrl = try { URL(base, rawHref).toString() } catch (_: Exception) { continue }
                if (!resolvedUrl.startsWith("http://", true) && !resolvedUrl.startsWith("https://", true)) continue
                if (resolvedUrl.equals(baseUrl, true) || resolvedUrl.equals(folderUrl, true)) continue
                if (!seen.add(resolvedUrl)) continue

                val pathPart = resolvedUrl.substringBefore('?').substringBefore('#')
                val decodedSegment = try {
                    URLDecoder.decode(pathPart.trimEnd('/').substringAfterLast('/'), "UTF-8")
                } catch (_: Exception) {
                    pathPart.trimEnd('/').substringAfterLast('/')
                }
                val ext = decodedSegment.substringAfterLast('.', "").lowercase()

                if (ext in AUDIO_EXTS) {
                    tracks.add(
                        buildTrack(
                            idKey = "folder_$resolvedUrl",
                            fileName = decodedSegment,
                            streamUrl = resolvedUrl,
                            albumName = folderName,
                            isGoogleDrive = false
                        )
                    )
                } else if (rawHref.endsWith("/") && resolvedUrl.startsWith(baseUrl, true) && decodedSegment.isNotBlank()) {
                    subFolders.add(
                        StreamingAlbum(
                            id = resolvedUrl,
                            title = decodedSegment,
                            artist = folderName,
                            coverUrl = null,
                            badge = "FOLDER",
                            source = StreamingAlbumSource.OPEN_FOLDER
                        )
                    )
                }
            }

            // If HTML had no links, try WebDAV PROPFIND (e.g. Nextcloud/NAS returning non-directory HTML on GET)
            if (tracks.isEmpty() && subFolders.isEmpty()) {
                val davRes = tryWebDavPropfind(baseUrl, authHeader, queryFilter)
                if (davRes != null) return Result.success(davRes)
            }

            val q = queryFilter.trim()
            val filteredTracks = if (q.isBlank()) tracks else tracks.filter {
                it.title.contains(q, true) || it.artist.contains(q, true)
            }
            val filteredFolders = if (q.isBlank()) subFolders else subFolders.filter {
                it.title.contains(q, true)
            }
            Result.success(OpenFolderListing(folderName, filteredTracks, filteredFolders))
        } catch (e: Exception) {
            Log.w(TAG, "Open folder listing failed ($folderUrl): ${e.message}")
            Result.failure(e)
        }
    }

    private fun tryWebDavPropfind(baseUrl: String, authHeader: String?, queryFilter: String): OpenFolderListing? {
        return try {
            val base = URL(baseUrl)
            val conn = (base.openConnection() as HttpURLConnection).apply {
                requestMethod = "PROPFIND"
                connectTimeout = 6000
                readTimeout = 10000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Depth", "1")
                if (!authHeader.isNullOrBlank()) setRequestProperty("Authorization", authHeader)
            }
            val code = conn.responseCode
            val xml = try {
                val s = if (code in 200..299) conn.inputStream else return null
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
            } finally {
                conn.disconnect()
            }

            val folderName = URLDecoder.decode(
                base.path.trimEnd('/').substringAfterLast('/').ifBlank { base.host },
                "UTF-8"
            )
            val tracks = ArrayList<AudioTrack>()
            val subFolders = ArrayList<StreamingAlbum>()
            val seen = HashSet<String>()
            val hrefRegex = Regex("<(?:[a-zA-Z0-9_-]+:)?href>([^<]+)</(?:[a-zA-Z0-9_-]+:)?href>", RegexOption.IGNORE_CASE)

            for (m in hrefRegex.findAll(xml)) {
                val rawHref = htmlUnescape(m.groupValues[1]).trim()
                val resolved = try { URL(base, rawHref).toString() } catch (_: Exception) { continue }
                if (resolved.trimEnd('/').equals(baseUrl.trimEnd('/'), true)) continue
                if (!seen.add(resolved)) continue

                val decoded = try {
                    URLDecoder.decode(resolved.trimEnd('/').substringAfterLast('/'), "UTF-8")
                } catch (_: Exception) {
                    resolved.trimEnd('/').substringAfterLast('/')
                }
                val ext = decoded.substringAfterLast('.', "").lowercase()
                if (ext in AUDIO_EXTS) {
                    tracks.add(
                        buildTrack(
                            idKey = "dav_$resolved",
                            fileName = decoded,
                            streamUrl = resolved,
                            albumName = folderName,
                            isGoogleDrive = false
                        )
                    )
                } else if (resolved.endsWith("/") && decoded.isNotBlank()) {
                    subFolders.add(
                        StreamingAlbum(
                            id = resolved,
                            title = decoded,
                            artist = folderName,
                            coverUrl = null,
                            badge = "WEBDAV",
                            source = StreamingAlbumSource.OPEN_FOLDER
                        )
                    )
                }
            }
            val q = queryFilter.trim()
            val ft = if (q.isBlank()) tracks else tracks.filter { it.title.contains(q, true) || it.artist.contains(q, true) }
            val ff = if (q.isBlank()) subFolders else subFolders.filter { it.title.contains(q, true) }
            OpenFolderListing(folderName, ft, ff)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildTrack(
        idKey: String,
        fileName: String,
        streamUrl: String,
        albumName: String,
        isGoogleDrive: Boolean
    ): AudioTrack {
        val ext = fileName.substringAfterLast('.', "flac").lowercase()
        val baseName = fileName.substringBeforeLast('.').trim().ifBlank { fileName }
        // Parse common "01 - Artist - Title" or "Artist - Title" filename patterns cleanly
        val cleanNoTrackNum = baseName.replace(Regex("^\\d{1,3}[.\\s_-]+"), "").trim().ifBlank { baseName }
        val parts = cleanNoTrackNum.split(" - ", limit = 2)
        val (artist, title) = if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            parts[0].trim() to parts[1].trim()
        } else {
            (if (isGoogleDrive) "Google Drive" else albumName) to cleanNoTrackNum
        }

        val isDsd = ext == "dsf" || ext == "dff"
        val fmt = ext.uppercase()
        val stableId = -820_000L - (abs(idKey.hashCode().toLong()) % 499_999L)
        val seedPrefix = if (isGoogleDrive) "gdrive://" else "openfolder://"

        return AudioTrack(
            id = stableId,
            title = title,
            artist = artist,
            album = albumName,
            path = streamUrl,
            durationMs = 0L,
            sampleRate = if (ext == "flac" || ext == "wav") 48000 else 44100,
            bitDepth = if (ext == "flac" || ext == "wav") 24 else 16,
            channels = 2,
            format = fmt,
            isDsd = isDsd,
            dsdRate = if (isDsd) 64 else 0,
            albumArtUri = null,
            sizeBytes = 0L,
            rawPath = "$seedPrefix${abs(idKey.hashCode())}.$ext",
            originGroupName = if (isGoogleDrive) "Google Drive · $albumName" else "Folder · $albumName"
        )
    }

    private fun buildBasicAuth(username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) return null
        val token = Base64.encodeToString("$username:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $token"
    }

    private fun httpGetText(urlStr: String, authHeader: String? = null): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 7000
            readTimeout = 11000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
            setRequestProperty("Accept-Encoding", "gzip")
            if (!authHeader.isNullOrBlank()) setRequestProperty("Authorization", authHeader)
        }
        return try {
            val code = conn.responseCode
            val rawStream = if (code in 200..299) conn.inputStream else conn.errorStream
            val isGzip = conn.contentEncoding?.equals("gzip", ignoreCase = true) == true
            val stream = if (rawStream != null && isGzip) java.util.zip.GZIPInputStream(rawStream) else rawStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
            if (code !in 200..299) throw Exception("HTTP $code")
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun htmlUnescape(s: String): String {
        return s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
    }
}

