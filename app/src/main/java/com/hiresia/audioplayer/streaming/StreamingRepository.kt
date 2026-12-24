package com.hiresia.audioplayer.streaming

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Curated verified Hi-Res & Lossless FLAC Radio stations + persisted Custom URLs & OpenSubsonic server config.
 */
object StreamingRepository {
    private const val TAG = "StreamingRepository"
    private const val PREFS_NAME = "hiresia_streaming_prefs"
    private const val KEY_CUSTOM_URLS = "custom_stream_urls_json"
    private const val KEY_SUBSONIC_URL = "subsonic_url"
    private const val KEY_SUBSONIC_USER = "subsonic_user"
    private const val KEY_SUBSONIC_PASS = "subsonic_pass"
    private const val KEY_SUBSONIC_NAME = "subsonic_server_name"
    private const val KEY_SERVER_TYPE = "media_server_type"
    private const val KEY_JELLYFIN_TOKEN = "jellyfin_access_token"
    private const val KEY_JELLYFIN_USER_ID = "jellyfin_user_id"

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    /**
     * Verified live Lossless & Hi-Res Ogg-FLAC stations (100% free, legal, direct bit-perfect C++ dr_flac decode).
     */
    val curatedHiResStations: List<StreamingStation> = listOf(
        StreamingStation(
            id = "radio_calico_24_48",
            name = "Radio Calico",
            subtitle = "Eclectic Pop, Rock & Indie · Ad-Free",
            streamUrl = "https://stream.radio-calico.com/calico",
            formatLabel = "HI-RES FLAC · 24-bit/48kHz",
            sampleRate = 48000,
            bitDepth = 24,
            genre = "Hi-Res FLAC Radio"
        ),
        StreamingStation(
            id = "rp_main_flac",
            name = "Radio Paradise — Main Mix",
            subtitle = "Eclectic Rock, Indie & Electronica",
            streamUrl = "https://stream.radioparadise.com/flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/44.1kHz",
            sampleRate = 44100,
            bitDepth = 16,
            genre = "Lossless FLAC Radio",
            nowPlayingApiUrl = "https://api.radioparadise.com/api/now_playing?chan=0"
        ),
        StreamingStation(
            id = "rp_mellow_flac",
            name = "Radio Paradise — Mellow Mix",
            subtitle = "Acoustic, Ambient & Chill",
            streamUrl = "https://stream.radioparadise.com/mellow-flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/44.1kHz",
            sampleRate = 44100,
            bitDepth = 16,
            genre = "Lossless FLAC Radio",
            nowPlayingApiUrl = "https://api.radioparadise.com/api/now_playing?chan=1"
        ),
        StreamingStation(
            id = "rp_rock_flac",
            name = "Radio Paradise — Rock Mix",
            subtitle = "Classic & Modern Rock",
            streamUrl = "https://stream.radioparadise.com/rock-flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/44.1kHz",
            sampleRate = 44100,
            bitDepth = 16,
            genre = "Lossless FLAC Radio",
            nowPlayingApiUrl = "https://api.radioparadise.com/api/now_playing?chan=2"
        ),
        StreamingStation(
            id = "rp_global_flac",
            name = "Radio Paradise — Global Mix",
            subtitle = "World & International Grooves",
            streamUrl = "https://stream.radioparadise.com/global-flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/44.1kHz",
            sampleRate = 44100,
            bitDepth = 16,
            genre = "Lossless FLAC Radio",
            nowPlayingApiUrl = "https://api.radioparadise.com/api/now_playing?chan=3"
        ),
        StreamingStation(
            id = "cro_jazz_flac",
            name = "Czech Radio Jazz",
            subtitle = "Acoustic, Bebop & Contemporary Jazz",
            streamUrl = "http://amp.cesnet.cz:8000/cro-jazz.flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/48kHz",
            sampleRate = 48000,
            bitDepth = 16,
            genre = "Lossless FLAC Radio"
        ),
        StreamingStation(
            id = "cro_ddur_flac",
            name = "Czech Radio D-dur",
            subtitle = "Classical, Chamber & Symphonic",
            streamUrl = "http://amp.cesnet.cz:8000/cro-d-dur.flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/48kHz",
            sampleRate = 48000,
            bitDepth = 16,
            genre = "Lossless FLAC Radio"
        ),
        StreamingStation(
            id = "cro_vltava_flac",
            name = "Czech Radio Vltava",
            subtitle = "Classical & Cultural Broadcast",
            streamUrl = "http://amp.cesnet.cz:8000/cro3.flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/48kHz",
            sampleRate = 48000,
            bitDepth = 16,
            genre = "Lossless FLAC Radio"
        ),
        StreamingStation(
            id = "sector_prog_flac",
            name = "Sector Radio — Progressive",
            subtitle = "Progressive Electronic & Ambient",
            streamUrl = "http://89.223.45.5:8000/progressive-flac",
            formatLabel = "LOSSLESS FLAC · 16-bit/44.1kHz",
            sampleRate = 44100,
            bitDepth = 16,
            genre = "Lossless FLAC Radio"
        ),
        StreamingStation(
            id = "radiomast_ref_flac",
            name = "RadioMast Audiophile Reference",
            subtitle = "Lossless Ogg-FLAC Reference Test",
            streamUrl = "https://streams.radiomast.io/ref-lossless-ogg-flac-stereo",
            formatLabel = "LOSSLESS FLAC · 16-bit/44.1kHz",
            sampleRate = 44100,
            bitDepth = 16,
            genre = "Reference Stream"
        )
    )

    fun findStationByUrl(url: String): StreamingStation? {
        return curatedHiResStations.firstOrNull { it.streamUrl == url }
            ?: getCustomStreams().firstOrNull { it.streamUrl == url }
    }

    fun getCustomStreams(): List<StreamingStation> {
        val raw = prefs?.getString(KEY_CUSTOM_URLS, null) ?: return emptyList()
        val list = mutableListOf<StreamingStation>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url")
                if (url.isBlank()) continue
                list.add(
                    StreamingStation(
                        id = o.optString("id", "custom_$i"),
                        name = o.optString("name", url),
                        subtitle = url,
                        streamUrl = url,
                        formatLabel = o.optString("formatLabel", "DIRECT STREAM"),
                        sampleRate = o.optInt("sampleRate", 48000),
                        bitDepth = o.optInt("bitDepth", 24),
                        genre = "Custom Stream",
                        isLive = o.optBoolean("isLive", !looksLikeFiniteAudioFile(url)),
                        isCustom = true
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse custom streams: ${e.message}")
        }
        return list
    }

    fun addCustomStream(name: String, url: String): StreamingStation {
        val cleanUrl = url.trim()
        val isFile = looksLikeFiniteAudioFile(cleanUrl)
        val ext = cleanUrl.substringBefore('?').substringAfterLast('.', "").uppercase()
        val formatLabel = when {
            ext in listOf("FLAC", "WAV", "DSF", "DFF", "ALAC", "WV", "TTA", "MP3", "OGG") -> "DIRECT $ext"
            else -> "DIRECT FLAC/STREAM"
        }
        val item = StreamingStation(
            id = "custom_${System.currentTimeMillis()}",
            name = name.trim().ifBlank { cleanUrl.substringAfterLast('/').ifBlank { "Custom Stream" } },
            subtitle = cleanUrl,
            streamUrl = cleanUrl,
            formatLabel = formatLabel,
            sampleRate = 48000,
            bitDepth = 24,
            genre = "Custom Stream",
            isLive = !isFile,
            isCustom = true
        )
        val existing = getCustomStreams().toMutableList()
        existing.removeAll { it.streamUrl.equals(cleanUrl, ignoreCase = true) }
        existing.add(0, item)
        saveCustomStreams(existing)
        return item
    }

    fun removeCustomStream(id: String) {
        val existing = getCustomStreams().filterNot { it.id == id }
        saveCustomStreams(existing)
    }

    private fun saveCustomStreams(list: List<StreamingStation>) {
        val arr = JSONArray()
        for (s in list) {
            val o = JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("url", s.streamUrl)
                put("formatLabel", s.formatLabel)
                put("sampleRate", s.sampleRate)
                put("bitDepth", s.bitDepth)
                put("isLive", s.isLive)
            }
            arr.put(o)
        }
        prefs?.edit()?.putString(KEY_CUSTOM_URLS, arr.toString())?.apply()
    }

    fun getSubsonicConfig(): SubsonicServerConfig {
        val p = prefs ?: return SubsonicServerConfig()
        val typeName = p.getString(KEY_SERVER_TYPE, MediaServerType.OPENSUBSONIC.name) ?: MediaServerType.OPENSUBSONIC.name
        val serverType = try {
            MediaServerType.valueOf(typeName)
        } catch (_: Exception) {
            MediaServerType.OPENSUBSONIC
        }
        return SubsonicServerConfig(
            url = p.getString(KEY_SUBSONIC_URL, "") ?: "",
            username = p.getString(KEY_SUBSONIC_USER, "") ?: "",
            password = p.getString(KEY_SUBSONIC_PASS, "") ?: "",
            serverName = p.getString(KEY_SUBSONIC_NAME, "") ?: "",
            serverType = serverType,
            accessToken = p.getString(KEY_JELLYFIN_TOKEN, "") ?: "",
            userId = p.getString(KEY_JELLYFIN_USER_ID, "") ?: ""
        )
    }

    fun saveSubsonicConfig(config: SubsonicServerConfig) {
        prefs?.edit()
            ?.putString(KEY_SUBSONIC_URL, config.url.trim())
            ?.putString(KEY_SUBSONIC_USER, config.username.trim())
            ?.putString(KEY_SUBSONIC_PASS, config.password)
            ?.putString(KEY_SUBSONIC_NAME, config.serverName.trim())
            ?.putString(KEY_SERVER_TYPE, config.serverType.name)
            ?.putString(KEY_JELLYFIN_TOKEN, config.accessToken.trim())
            ?.putString(KEY_JELLYFIN_USER_ID, config.userId.trim())
            ?.apply()
    }

    fun clearSubsonicConfig() {
        prefs?.edit()
            ?.remove(KEY_SUBSONIC_URL)
            ?.remove(KEY_SUBSONIC_USER)
            ?.remove(KEY_SUBSONIC_PASS)
            ?.remove(KEY_SUBSONIC_NAME)
            ?.remove(KEY_SERVER_TYPE)
            ?.remove(KEY_JELLYFIN_TOKEN)
            ?.remove(KEY_JELLYFIN_USER_ID)
            ?.apply()
    }

    fun looksLikeFiniteAudioFile(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase()
        return clean.endsWith(".flac") && !clean.contains("amp.cesnet.cz") ||
            clean.endsWith(".wav") ||
            clean.endsWith(".dsf") ||
            clean.endsWith(".dff") ||
            clean.endsWith(".alac") ||
            clean.endsWith(".m4a") ||
            clean.endsWith(".wv") ||
            clean.endsWith(".tta") ||
            clean.endsWith(".aiff") ||
            clean.endsWith(".aif")
    }

    fun fetchNowPlayingMeta(apiUrl: String): LiveNowPlayingMeta? {
        if (apiUrl.isBlank()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "Hiresia/1.1")
            }
            if (conn.responseCode !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val title = json.optString("title").trim()
            val artist = json.optString("artist").trim()
            if (title.isBlank()) return null
            val album = json.optString("album").trim()
            val cover = json.optString("cover").trim().ifBlank { null }
            LiveNowPlayingMeta(title = title, artist = artist, album = album, coverUrl = cover)
        } catch (e: Exception) {
            Log.d(TAG, "Now-playing meta skipped: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}

