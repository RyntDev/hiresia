package com.hiresia.audioplayer.streaming

import android.net.Uri
import android.util.Log
import com.hiresia.audioplayer.model.AudioTrack
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Native Jellyfin REST API client for Bit-Perfect raw audio streaming (`static=true`,
 * zero transcoding) of personal Hi-Res FLAC, DSD, ALAC, and WAV collections.
 */
object JellyfinClient {
    private const val TAG = "JellyfinClient"
    private const val AUTH_HEADER =
        "MediaBrowser Client=\"Hiresia\", Device=\"Android\", DeviceId=\"hiresia-android-client\", Version=\"1.1.5\""

    data class AuthResult(
        val accessToken: String,
        val userId: String,
        val serverName: String
    )

    private fun normalizeBaseUrl(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
            u = "http://$u"
        }
        return u
    }

    fun authenticate(serverUrl: String, username: String, password: String): Result<AuthResult> {
        return try {
            val base = normalizeBaseUrl(serverUrl)
            val payload = JSONObject().apply {
                put("Username", username.trim())
                put("Pw", password)
            }
            val conn = (URL("$base/Users/AuthenticateByName").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Emby-Authorization", AUTH_HEADER)
                setRequestProperty("Authorization", AUTH_HEADER)
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
                if (code !in 200..299) {
                    return Result.failure(Exception("HTTP $code — periksa URL/username/password Jellyfin"))
                }
                val root = JSONObject(body)
                val token = root.optString("AccessToken", "")
                val userId = root.optJSONObject("User")?.optString("Id", "") ?: ""
                if (token.isBlank() || userId.isBlank()) {
                    return Result.failure(Exception("Token Jellyfin tidak ditemukan"))
                }
                var serverName = "Jellyfin"
                try {
                    val info = getJson("$base/System/Info/Public", null)
                    val parsedName = info.optString("ServerName", "").trim()
                    if (parsedName.isNotBlank()) serverName = "$parsedName (Jellyfin)"
                } catch (_: Exception) {}
                Result.success(AuthResult(token, userId, serverName))
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Jellyfin auth failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun getAlbums(cfg: SubsonicServerConfig, limit: Int = 20): Result<List<StreamingAlbum>> {
        if (!cfg.isConfigured) return Result.success(emptyList())
        return try {
            val base = normalizeBaseUrl(cfg.url)
            val url = "$base/Users/${enc(cfg.userId)}/Items?IncludeItemTypes=MusicAlbum&Recursive=true&SortBy=DateCreated&SortOrder=Descending&Limit=$limit"
            val root = getJson(url, cfg.accessToken)
            val items = root.optJSONArray("Items") ?: return Result.success(emptyList())
            val out = ArrayList<StreamingAlbum>(items.length())
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val id = o.optString("Id", "")
                val title = o.optString("Name", "").trim()
                if (id.isBlank() || title.isBlank()) continue
                val artist = o.optString("AlbumArtist", "").ifBlank {
                    o.optJSONArray("Artists")?.optString(0, "") ?: "Jellyfin"
                }
                val cover = "$base/Items/${enc(id)}/Images/Primary?maxWidth=512&quality=90&api_key=${enc(cfg.accessToken)}"
                out.add(
                    StreamingAlbum(
                        id = id,
                        title = title,
                        artist = artist,
                        coverUrl = cover,
                        badge = "JELLYFIN RAW",
                        source = StreamingAlbumSource.JELLYFIN
                    )
                )
            }
            Result.success(out)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun getAlbumSongs(cfg: SubsonicServerConfig, albumId: String): Result<List<AudioTrack>> {
        if (!cfg.isConfigured) return Result.success(emptyList())
        return try {
            val base = normalizeBaseUrl(cfg.url)
            val url = "$base/Users/${enc(cfg.userId)}/Items?ParentId=${enc(albumId)}&IncludeItemTypes=Audio&SortBy=ParentIndexNumber,IndexNumber,SortName&Fields=MediaSources"
            val root = getJson(url, cfg.accessToken)
            Result.success(parseAudioItems(base, cfg.accessToken, root))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun getSongs(cfg: SubsonicServerConfig, query: String = "", limit: Int = 40): Result<List<AudioTrack>> {
        if (!cfg.isConfigured) return Result.success(emptyList())
        return try {
            val base = normalizeBaseUrl(cfg.url)
            val sb = StringBuilder("$base/Users/${enc(cfg.userId)}/Items?IncludeItemTypes=Audio&Recursive=true&Fields=MediaSources&Limit=$limit")
            if (query.isNotBlank()) {
                sb.append("&SearchTerm=").append(enc(query.trim()))
            } else {
                sb.append("&SortBy=Random")
            }
            val root = getJson(sb.toString(), cfg.accessToken)
            Result.success(parseAudioItems(base, cfg.accessToken, root))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseAudioItems(base: String, token: String, root: JSONObject): List<AudioTrack> {
        val items = root.optJSONArray("Items") ?: return emptyList()
        val out = ArrayList<AudioTrack>(items.length())
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val id = o.optString("Id", "")
            val title = o.optString("Name", "").trim()
            if (id.isBlank() || title.isBlank()) continue

            val artist = o.optJSONArray("Artists")?.optString(0, "")?.ifBlank { null }
                ?: o.optString("AlbumArtist", "Unknown Artist").ifBlank { "Unknown Artist" }
            val album = o.optString("Album", "Jellyfin").ifBlank { "Jellyfin" }
            val runTimeTicks = o.optLong("RunTimeTicks", 0L)
            val durationMs = if (runTimeTicks > 0L) runTimeTicks / 10_000L else 0L

            var container = "flac"
            var sr = 44100
            var bits = 16
            var ch = 2

            val mediaSource = o.optJSONArray("MediaSources")?.optJSONObject(0)
            if (mediaSource != null) {
                container = mediaSource.optString("Container", "flac").substringBefore(',').lowercase()
                val streams = mediaSource.optJSONArray("MediaStreams")
                if (streams != null) {
                    for (s in 0 until streams.length()) {
                        val st = streams.optJSONObject(s) ?: continue
                        if (st.optString("Type", "").equals("Audio", true)) {
                            val parsedSr = st.optInt("SampleRate", 0)
                            val parsedBits = st.optInt("BitDepth", 0)
                            val parsedCh = st.optInt("Channels", 0)
                            val codec = st.optString("Codec", "").lowercase()
                            if (parsedSr > 0) sr = parsedSr
                            if (parsedBits in 8..32) bits = parsedBits
                            if (parsedCh in 1..8) ch = parsedCh
                            if (codec.isNotBlank()) container = codec
                            break
                        }
                    }
                }
            }

            val format = when (container) {
                "flac" -> "FLAC"
                "alac" -> "ALAC"
                "wav", "pcm_s16le", "pcm_s24le", "pcm_s32le" -> "WAV"
                "dsf", "dff", "dsd" -> "DSD"
                "wv", "wavpack" -> "WV"
                "aac", "mp4a", "m4a" -> "M4A"
                "opus" -> "OPUS"
                "vorbis", "ogg" -> "OGG"
                "mp3" -> "MP3"
                else -> container.uppercase().ifBlank { "FLAC" }
            }
            val isDsd = format == "DSD"
            val streamUrl = "$base/Audio/${enc(id)}/stream?static=true&api_key=${enc(token)}"
            val imgId = o.optString("AlbumId", "").ifBlank { id }
            val coverUrl = "$base/Items/${enc(imgId)}/Images/Primary?maxWidth=512&quality=90&api_key=${enc(token)}"
            val stableId = -700_000L - (abs(id.hashCode().toLong()) % 299_999L)

            out.add(
                AudioTrack(
                    id = stableId,
                    title = title,
                    artist = artist,
                    album = album,
                    path = streamUrl,
                    durationMs = durationMs,
                    sampleRate = if (isDsd && sr < 2_000_000) 2_822_400 else sr,
                    bitDepth = if (isDsd) 1 else bits,
                    channels = ch,
                    format = format,
                    isDsd = isDsd,
                    dsdRate = if (isDsd) com.hiresia.audioplayer.repository.MediaRepository.computeDsdRate(sr) else 0,
                    albumArtUri = Uri.parse(coverUrl),
                    sizeBytes = 0L,
                    rawPath = "jellyfin://$id.${container.ifBlank { "flac" }}",
                    originGroupName = "Jellyfin"
                )
            )
        }
        return out
    }

    private fun getJson(urlStr: String, token: String?): JSONObject {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 15000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Emby-Authorization", AUTH_HEADER)
            if (!token.isNullOrBlank()) {
                setRequestProperty("X-Emby-Token", token)
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
            if (code !in 200..299) {
                throw Exception("HTTP $code")
            }
            JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
}

