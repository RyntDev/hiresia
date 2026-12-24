package com.hiresia.audioplayer.streaming

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure Kotlin OpenSubsonic / Subsonic REST API v1.16.1 client (Navidrome, Jellyfin, Airsonic, Gonic).
 * Always requests `format=raw` so FLAC / Hi-Res 24-bit 192kHz / WAV / ALAC / DSD files arrive
 * untouched for Hiresia's native C++20 bit-perfect audio engine.
 */
object OpenSubsonicClient {
    private const val TAG = "OpenSubsonicClient"
    private const val API_VERSION = "1.16.1"
    private const val CLIENT_NAME = "Hiresia"
    private val rng = SecureRandom()

    private fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    private fun generateSalt(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(10)
        repeat(10) {
            sb.append(chars[rng.nextInt(chars.length)])
        }
        return sb.toString()
    }

    private fun md5Hex(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun buildAuthQuery(config: SubsonicServerConfig): String {
        val salt = generateSalt()
        val token = md5Hex(config.password + salt)
        return "u=${enc(config.username)}&t=$token&s=$salt&v=$API_VERSION&c=$CLIENT_NAME&f=json"
    }

    private fun buildEndpoint(config: SubsonicServerConfig, action: String, extraParams: String = ""): String {
        val base = normalizeBaseUrl(config.url)
        val auth = buildAuthQuery(config)
        val extra = if (extraParams.isNotEmpty()) "&$extraParams" else ""
        return "$base/rest/$action?$auth$extra"
    }

    fun buildRawStreamUrl(config: SubsonicServerConfig, songId: String): String {
        return buildEndpoint(config, "stream.view", "id=${enc(songId)}&format=raw")
    }

    fun buildCoverArtUrl(config: SubsonicServerConfig, coverArtId: String?): String? {
        if (coverArtId.isNullOrBlank()) return null
        return buildEndpoint(config, "getCoverArt.view", "id=${enc(coverArtId)}&size=500")
    }

    private fun getJson(urlStr: String): JSONObject {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 12000
            setRequestProperty("User-Agent", "Hiresia/1.1")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val root = JSONObject(body)
            val resp = root.optJSONObject("subsonic-response")
                ?: throw IllegalStateException("Invalid Subsonic response")
            if (resp.optString("status") != "ok") {
                val err = resp.optJSONObject("error")?.optString("message") ?: "Server error"
                throw IllegalStateException(err)
            }
            return resp
        } finally {
            conn.disconnect()
        }
    }

    fun ping(config: SubsonicServerConfig): Result<String> {
        return try {
            val resp = getJson(buildEndpoint(config, "ping.view"))
            val type = resp.optString("type", "OpenSubsonic")
            val ver = resp.optString("serverVersion", resp.optString("version", API_VERSION))
            Result.success("$type $ver".trim())
        } catch (e: Exception) {
            Log.w(TAG, "Subsonic ping failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun getAlbums(config: SubsonicServerConfig, type: String = "newest", size: Int = 30): Result<List<SubsonicAlbum>> {
        return try {
            val resp = getJson(buildEndpoint(config, "getAlbumList2.view", "type=$type&size=$size"))
            val listObj = resp.optJSONObject("albumList2")
            val arr = listObj?.optJSONArray("album")
            val result = mutableListOf<SubsonicAlbum>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    result.add(
                        SubsonicAlbum(
                            id = id,
                            title = obj.optString("name", obj.optString("title", "Album")),
                            artist = obj.optString("artist", "Unknown Artist"),
                            songCount = obj.optInt("songCount", 0),
                            coverArtUrl = buildCoverArtUrl(config, obj.optString("coverArt"))
                        )
                    )
                }
            }
            Result.success(result)
        } catch (e: Exception) {
            Log.w(TAG, "getAlbums failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun getAlbumSongs(config: SubsonicServerConfig, albumId: String): Result<List<SubsonicSong>> {
        return try {
            val resp = getJson(buildEndpoint(config, "getAlbum.view", "id=${enc(albumId)}"))
            val albumObj = resp.optJSONObject("album")
            val arr = albumObj?.optJSONArray("song")
            Result.success(parseSongs(config, arr))
        } catch (e: Exception) {
            Log.w(TAG, "getAlbumSongs failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun getRandomSongs(config: SubsonicServerConfig, size: Int = 30): Result<List<SubsonicSong>> {
        return try {
            val resp = getJson(buildEndpoint(config, "getRandomSongs.view", "size=$size"))
            val arr = resp.optJSONObject("randomSongs")?.optJSONArray("song")
            Result.success(parseSongs(config, arr))
        } catch (e: Exception) {
            Log.w(TAG, "getRandomSongs failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun searchSongs(config: SubsonicServerConfig, query: String, count: Int = 30): Result<List<SubsonicSong>> {
        return try {
            val resp = getJson(
                buildEndpoint(
                    config,
                    "search3.view",
                    "query=${enc(query)}&songCount=$count&albumCount=0&artistCount=0"
                )
            )
            val arr = resp.optJSONObject("searchResult3")?.optJSONArray("song")
            Result.success(parseSongs(config, arr))
        } catch (e: Exception) {
            Log.w(TAG, "searchSongs failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun parseSongs(config: SubsonicServerConfig, arr: org.json.JSONArray?): List<SubsonicSong> {
        val songs = mutableListOf<SubsonicSong>()
        if (arr == null) return songs
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            if (id.isBlank()) continue
            val suffix = obj.optString("suffix", "flac").ifBlank { "flac" }
            val sr = obj.optInt("samplingRate", 44100).let { if (it > 0) it else 44100 }
            val bd = obj.optInt("bitDepth", 16).let { if (it > 0) it else 16 }
            val ch = obj.optInt("channelCount", 2).let { if (it > 0) it else 2 }
            val durSec = obj.optLong("duration", 0L)
            songs.add(
                SubsonicSong(
                    id = id,
                    title = obj.optString("title", "Track"),
                    artist = obj.optString("artist", "Unknown Artist"),
                    album = obj.optString("album", "Server Library"),
                    durationMs = durSec * 1000L,
                    suffix = suffix,
                    sampleRate = sr,
                    bitDepth = bd,
                    channels = ch,
                    streamUrl = buildRawStreamUrl(config, id),
                    coverArtUrl = buildCoverArtUrl(config, obj.optString("coverArt"))
                )
            )
        }
        return songs
    }
}

