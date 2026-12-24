package com.hiresia.audioplayer.streaming

import android.net.Uri
import android.util.Log
import com.hiresia.audioplayer.model.AudioTrack
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Pure Kotlin client for Internet Archive (archive.org) Lossless FLAC Audio Catalog.
 * Provides thousands of legal, free, public 16-bit & 24-bit FLAC albums and live recordings
 * that stream bit-perfectly through Hiresia's native C++20 dr_flac decoder.
 * No API key, OAuth, or fork required.
 */
object InternetArchiveClient {
    private const val TAG = "InternetArchiveClient"

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun getJson(urlStr: String): JSONObject {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 9000
                readTimeout = 15000
                setRequestProperty("User-Agent", "Hiresia/1.1.5 (Bit-Perfect Audio Player)")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            return JSONObject(body)
        } finally {
            conn?.disconnect()
        }
    }

    fun getFeaturedFlacAlbums(rows: Int = 20): Result<List<StreamingAlbum>> {
        return searchFlacAlbums(query = "", rows = rows)
    }

    fun searchFlacAlbums(query: String, rows: Int = 24): Result<List<StreamingAlbum>> {
        return try {
            val clean = query.trim().replace("\"", "")
            val luceneQuery = if (clean.isBlank()) {
                "mediatype:audio AND format:Flac AND collection:netlabels"
            } else {
                "mediatype:audio AND (format:Flac OR format:\"VBR MP3\" OR format:\"Ogg Vorbis\") AND ($clean)"
            }
            val sort = "downloads+desc"
            val url = "https://archive.org/advancedsearch.php" +
                "?q=${enc(luceneQuery)}" +
                "&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=format&fl[]=downloads" +
                "&sort[]=$sort&rows=$rows&page=1&output=json"

            val root = getJson(url)
            val docs = root.optJSONObject("response")?.optJSONArray("docs")
            val albums = mutableListOf<StreamingAlbum>()
            if (docs != null) {
                for (i in 0 until docs.length()) {
                    val d = docs.optJSONObject(i) ?: continue
                    val id = d.optString("identifier").trim()
                    if (id.isBlank()) continue
                    val title = extractStringField(d, "title").ifBlank { id }
                    val creator = extractStringField(d, "creator").ifBlank { "Internet Archive" }
                    val fmtRaw = d.opt("format")?.toString() ?: ""
                    val hasFlac = fmtRaw.contains("Flac", ignoreCase = true)
                    val is24Bit = hasFlac && (fmtRaw.contains("24bit", ignoreCase = true) || title.contains("24bit", ignoreCase = true) || title.contains("24-bit", ignoreCase = true))
                    val badge = when {
                        is24Bit -> "HI-RES 24-BIT FLAC"
                        hasFlac -> "LOSSLESS FLAC"
                        else -> "ARCHIVE AUDIO"
                    }
                    albums.add(
                        StreamingAlbum(
                            id = id,
                            title = title,
                            artist = creator,
                            coverUrl = "https://archive.org/services/img/$id",
                            badge = badge,
                            source = StreamingAlbumSource.INTERNET_ARCHIVE,
                            subtitle = if (hasFlac) "Internet Archive · Lossless" else "Internet Archive · Open Audio"
                        )
                    )
                }
            }
            // Prioritize FLAC albums first when searching broadly
            val ordered = albums.sortedByDescending { it.badge.contains("FLAC") }
            Result.success(ordered)
        } catch (e: Exception) {
            Log.w(TAG, "searchFlacAlbums failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun getAlbumFlacTracks(
        identifier: String,
        fallbackAlbumTitle: String = "FLAC Album",
        fallbackArtist: String = "Internet Archive",
        coverUrl: String? = "https://archive.org/services/img/$identifier"
    ): Result<List<AudioTrack>> {
        return try {
            val root = getJson("https://archive.org/metadata/${enc(identifier)}")
            val meta = root.optJSONObject("metadata")
            val albumTitle = meta?.let { extractStringField(it, "title") }.orEmpty().ifBlank { fallbackAlbumTitle }
            val albumArtist = meta?.let { extractStringField(it, "creator") }.orEmpty().ifBlank { fallbackArtist }
            val files = root.optJSONArray("files")

            val flacTracks = mutableListOf<Pair<Int, AudioTrack>>()
            val fallbackTracks = mutableListOf<Pair<Int, AudioTrack>>()
            if (files != null) {
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val name = f.optString("name").trim()
                    val lowerName = name.lowercase()
                    val isFlac = lowerName.endsWith(".flac")
                    val isMp3 = lowerName.endsWith(".mp3")
                    val isOgg = lowerName.endsWith(".ogg")
                    if (!isFlac && !isMp3 && !isOgg) continue

                    val fmt = f.optString("format", if (isFlac) "Flac" else if (isMp3) "MP3" else "OGG")
                    val is24Bit = isFlac && (fmt.contains("24", true) || name.contains("24bit", true) || name.contains("24-bit", true))
                    val trackTitle = f.optString("title").trim().ifBlank {
                        name.substringAfterLast('/').substringBeforeLast('.').replace('_', ' ')
                    }
                    val artist = f.optString("artist").trim().ifBlank {
                        f.optString("creator").trim().ifBlank { albumArtist }
                    }
                    val trackNum = f.optString("track").substringBefore('/').toIntOrNull() ?: (1000 + i)
                    val durMs = parseDurationMs(f.optString("length"))
                    val sizeBytes = f.optString("size").toLongOrNull() ?: 0L

                    val encodedPath = name.split('/').joinToString("/") { seg ->
                        URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
                    }
                    val downloadUrl = "https://archive.org/download/$identifier/$encodedPath"
                    val stableId = -4_000_000L - (abs("$identifier/$name".hashCode().toLong()) % 900_000L)
                    val audioFormat = when {
                        isFlac -> "FLAC"
                        isMp3 -> "MP3"
                        else -> "OGG"
                    }

                    val entry = trackNum to AudioTrack(
                        id = stableId,
                        title = trackTitle,
                        artist = artist,
                        album = albumTitle,
                        path = downloadUrl,
                        durationMs = durMs.coerceAtLeast(1000L),
                        sampleRate = if (is24Bit) 96000 else 44100,
                        bitDepth = if (is24Bit) 24 else 16,
                        channels = 2,
                        format = audioFormat,
                        isDsd = false,
                        dsdRate = 0,
                        albumArtUri = coverUrl?.let { Uri.parse(it) },
                        sizeBytes = sizeBytes,
                        rawPath = "ia://$identifier/$name",
                        originGroupName = "Archive · $albumTitle"
                    )
                    if (isFlac) flacTracks.add(entry) else fallbackTracks.add(entry)
                }
            }

            // Prefer FLAC if the album has FLAC tracks; otherwise seamlessly play MP3/OGG!
            val chosen = if (flacTracks.isNotEmpty()) flacTracks else fallbackTracks
            val sorted = chosen.sortedBy { it.first }.map { it.second }.take(80)
            Result.success(sorted)
        } catch (e: Exception) {
            Log.w(TAG, "getAlbumFlacTracks($identifier) failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun extractStringField(obj: JSONObject, key: String): String {
        val raw = obj.opt(key) ?: return ""
        return when (raw) {
            is String -> raw.trim()
            is org.json.JSONArray -> raw.optString(0, "").trim()
            else -> raw.toString().trim()
        }
    }

    private fun parseDurationMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val trimmed = raw.trim()
        trimmed.toDoubleOrNull()?.let { return (it * 1000.0).toLong() }
        val parts = trimmed.split(':')
        return when (parts.size) {
            2 -> ((parts[0].toLongOrNull() ?: 0L) * 60L + (parts[1].toDoubleOrNull()?.toLong() ?: 0L)) * 1000L
            3 -> ((parts[0].toLongOrNull() ?: 0L) * 3600L + (parts[1].toLongOrNull() ?: 0L) * 60L + (parts[2].toDoubleOrNull()?.toLong() ?: 0L)) * 1000L
            else -> 0L
        }
    }
}

