package com.hiresia.audioplayer.streaming

import android.util.Log
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 100% Public Domain (CC0) Radio Browser API client — 45,000+ live global music stations.
 * Zero API key, zero registration, zero commercial/donation restrictions.
 * Filters strictly for direct FLAC & MP3 streams for instant native C++20 playback.
 */
object RadioBrowserClient {
    private const val TAG = "RadioBrowserClient"

    private val MIRRORS = listOf(
        "https://de1.api.radio-browser.info",
        "https://de2.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info"
    )

    val CATEGORIES: List<Pair<String, String>> = listOf(
        "Hi-Res FLAC" to "__CURATED_FLAC__",
        "Indonesia" to "country:ID",
        "Pop" to "tag:pop",
        "Jazz" to "tag:jazz",
        "Lo-Fi" to "tag:lofi",
        "Rock" to "tag:rock",
        "Classical" to "tag:classical",
        "Chill" to "tag:chillout",
        "K-Pop" to "tag:kpop",
        "J-Pop" to "tag:jpop"
    )

    fun browseCategory(categorySpec: String, limit: Int = 25): Result<List<StreamingStation>> {
        if (categorySpec == "__CURATED_FLAC__") {
            return Result.success(StreamingRepository.curatedHiResStations)
        }
        val queryParams = when {
            categorySpec.startsWith("country:") -> {
                val cc = categorySpec.removePrefix("country:")
                "countrycode=${enc(cc)}&order=clickcount&reverse=true&hidebroken=true&limit=${limit * 2}"
            }
            categorySpec.startsWith("tag:") -> {
                val tag = categorySpec.removePrefix("tag:")
                "tag=${enc(tag)}&order=clickcount&reverse=true&hidebroken=true&limit=${limit * 2}"
            }
            else -> "order=clickcount&reverse=true&hidebroken=true&limit=${limit * 2}"
        }
        return queryStations("/json/stations/search?$queryParams", limit)
    }

    fun searchStations(query: String, limit: Int = 12): Result<List<StreamingStation>> {
        val clean = query.trim()
        if (clean.isBlank()) return Result.success(emptyList())
        val path = "/json/stations/search?name=${enc(clean)}&order=clickcount&reverse=true&hidebroken=true&limit=${limit * 2}"
        return queryStations(path, limit)
    }

    private fun queryStations(path: String, limit: Int): Result<List<StreamingStation>> {
        var lastErr: Exception? = null
        for (base in MIRRORS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4500
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "Hiresia/1.1.5 (Android; Open Audio Player)")
                    setRequestProperty("Accept", "application/json")
                }
                if (conn.responseCode !in 200..299) {
                    lastErr = Exception("HTTP ${conn.responseCode}")
                    continue
                }
                val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val arr = JSONArray(body)
                val out = ArrayList<StreamingStation>(limit)
                val seenUrls = HashSet<String>()

                for (i in 0 until arr.length()) {
                    if (out.size >= limit) break
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name", "").trim()
                    val url = o.optString("url_resolved", "").ifBlank { o.optString("url", "") }.trim()
                    val codec = o.optString("codec", "").uppercase()
                    val bitrate = o.optInt("bitrate", 0)
                    val hls = o.optInt("hls", 0)

                    if (name.isBlank() || url.isBlank()) continue
                    if (hls == 1 || url.contains(".m3u8", true) || url.contains(".pls", true)) continue
                    // Only keep FLAC and MP3 direct streams so Hiresia C++20 dr_flac/dr_mp3 plays 100% reliably
                    val isFlac = codec.contains("FLAC") || url.contains("flac", true)
                    val isMp3 = codec.contains("MP3")
                    if (!isFlac && !isMp3) continue
                    if (!seenUrls.add(url.lowercase())) continue

                    val country = o.optString("country", "").trim()
                    val tags = o.optString("tags", "").split(',')
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .take(3)
                        .joinToString(" · ")
                    val subtitle = listOf(country, tags).filter { it.isNotBlank() }.joinToString(" · ")
                        .ifBlank { "Live Radio" }

                    val formatLabel = when {
                        isFlac -> "LOSSLESS FLAC · Live"
                        bitrate > 0 -> "MP3 · ${bitrate}kbps"
                        else -> "MP3 · Live"
                    }

                    out.add(
                        StreamingStation(
                            id = "rb_${o.optString("stationuuid", i.toString())}",
                            name = name,
                            subtitle = subtitle,
                            streamUrl = url,
                            formatLabel = formatLabel,
                            sampleRate = if (isFlac) 48000 else 44100,
                            bitDepth = 16,
                            genre = if (isFlac) "Lossless FLAC Radio" else "Live Radio",
                            isLive = true,
                            isCustom = false
                        )
                    )
                }
                return Result.success(out)
            } catch (e: Exception) {
                lastErr = e
                Log.w(TAG, "RadioBrowser mirror $base error: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
        return Result.failure(lastErr ?: Exception("Radio Browser unavailable"))
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
}

