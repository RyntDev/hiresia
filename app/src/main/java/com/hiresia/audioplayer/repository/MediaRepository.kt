package com.hiresia.audioplayer.repository

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.hiresia.audioplayer.HiresiaApplication
import com.hiresia.audioplayer.database.HiresiaLibraryDatabase
import com.hiresia.audioplayer.model.Album
import com.hiresia.audioplayer.model.Artist
import com.hiresia.audioplayer.model.AudioTrack
import com.hiresia.audioplayer.model.FolderItem
import com.hiresia.audioplayer.model.LibraryFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

data class FastAudioInfo(
    val sampleRate: Int,
    val bitDepth: Int,
    val channels: Int,
    val durationMs: Long,
    val format: String? = null,
    val isDsd: Boolean = false
)

data class DetectedAudioFormat(
    val format: String,
    val sampleRate: Int,
    val bitDepth: Int,
    val channels: Int,
    val durationMs: Long,
    val isDsd: Boolean,
    val dsdRate: Int
)

enum class FolderSortOrder {
    NAME_ASC,
    DATE_DESC,
    SIZE_DESC
}

/**
 * MediaRepository - High performance audio library repository backed entirely
 * by the C++ Engine SQLite engine (HiresiaLibraryDatabase).
 *
 * Old Android MediaStore queries and legacy custom_tracks.json have been completely
 * replaced with self-contained, audiophile-indexed database operations.
 */
object MediaRepository {
    private const val TAG = "MediaRepository"

    // Complete audio extension set for C++ Engine audiophile playback
    val SUPPORTED_AUDIO_EXTENSIONS = setOf(
        "flac", "wav", "mp3", "dsf", "dff", "m4a", "alac", "aac",
        "ogg", "opus", "aiff", "aif", "wma", "ape", "wv", "tta", "tak"
    )

    @Volatile
    var isScanAborted = false

    fun abortScan() {
        isScanAborted = true
    }

    /* -------------------------------------------------------------
     * Accurate Binary Audio Header + Container + Codec Inspection
     * ------------------------------------------------------------- */

    private val LOSSY_FORMATS = setOf("MP3", "M4A", "AAC", "OGG", "OPUS", "WMA")

    fun computeDsdRate(sampleRate: Int): Int = when {
        sampleRate >= 20_000_000 -> 512
        sampleRate >= 10_000_000 -> 256
        sampleRate >= 5_000_000 -> 128
        else -> 64
    }

    private fun defaultFormatForExtension(ext: String): String = when (ext.lowercase()) {
        "flac" -> "FLAC"
        "dsf", "dff" -> "DSD"
        "wav" -> "WAV"
        "aiff", "aif" -> "AIFF"
        "ogg" -> "OGG"
        "opus" -> "OPUS"
        "mp3" -> "MP3"
        "aac" -> "AAC"
        "ape" -> "APE"
        "wv" -> "WV"
        "tta" -> "TTA"
        "tak" -> "TAK"
        "wma" -> "WMA"
        "alac" -> "ALAC"
        "m4a", "mp4", "m4b" -> "M4A"
        else -> if (ext.isNotBlank()) ext.uppercase() else "AUDIO"
    }

    private fun ascii4(buf: ByteArray, offset: Int): String {
        if (offset < 0 || offset + 4 > buf.size) return ""
        return String(buf, offset, 4, Charsets.US_ASCII)
    }

    private fun readBe16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun readBe32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)

    private fun readLe16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readLe32(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFF) or
            ((buf[off + 1].toLong() and 0xFF) shl 8) or
            ((buf[off + 2].toLong() and 0xFF) shl 16) or
            ((buf[off + 3].toLong() and 0xFF) shl 24)

    fun extractFastAudioInfo(file: File): FastAudioInfo? {
        if (!file.exists() || !file.canRead() || file.length() < 16) return null
        return try {
            FileInputStream(file).use { fis ->
                parseHeaderBytes(fis, file.length())
            }
        } catch (_: Exception) {
            null
        }
    }

    fun extractFastAudioInfo(pfd: ParcelFileDescriptor): FastAudioInfo? {
        return try {
            val length = pfd.statSize
            ParcelFileDescriptor.dup(pfd.fileDescriptor).use { dupPfd ->
                FileInputStream(dupPfd.fileDescriptor).use { fis ->
                    try { fis.channel.position(0L) } catch (_: Exception) {}
                    parseHeaderBytes(fis, if (length > 0) length else 0L)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseFlacStreamInfo(buf: ByteArray, flacMagicOff: Int, read: Int): FastAudioInfo? {
        // fLaC (4 bytes) + block header (4 bytes) + STREAMINFO (34 bytes)
        if (flacMagicOff + 26 > read) return null
        val blockType = buf[flacMagicOff + 4].toInt() and 0x7F
        if (blockType != 0) return FastAudioInfo(44100, 16, 2, 0L, format = "FLAC")
        val b14 = buf[flacMagicOff + 18].toInt() and 0xFF
        val b15 = buf[flacMagicOff + 19].toInt() and 0xFF
        val b16 = buf[flacMagicOff + 20].toInt() and 0xFF
        val b17 = buf[flacMagicOff + 21].toInt() and 0xFF

        val sr = (b14 shl 12) or (b15 shl 4) or (b16 ushr 4)
        val ch = ((b16 ushr 1) and 0x07) + 1
        val bits = (((b16 and 0x01) shl 4) or (b17 ushr 4)) + 1

        val b18 = buf[flacMagicOff + 22].toLong() and 0xFF
        val b19 = buf[flacMagicOff + 23].toLong() and 0xFF
        val b20 = buf[flacMagicOff + 24].toLong() and 0xFF
        val b21 = buf[flacMagicOff + 25].toLong() and 0xFF
        val totalSamples = ((b17.toLong() and 0x0F) shl 32) or
            (b18 shl 24) or (b19 shl 16) or (b20 shl 8) or b21

        val durationMs = if (sr > 0 && totalSamples > 0) (totalSamples * 1000L) / sr else 0L
        return if (sr in 8000..768000 && bits in 4..32) {
            FastAudioInfo(sr, bits, ch.coerceIn(1, 8), durationMs, format = "FLAC")
        } else {
            FastAudioInfo(44100, 16, 2, durationMs, format = "FLAC")
        }
    }

    private fun parseHeaderBytes(fis: FileInputStream, fileSize: Long = 0L): FastAudioInfo? {
        val header = ByteArray(4096)
        val read = fis.read(header)
        if (read < 16) return null

        // Skip optional leading ID3v2 tag when checking underlying audio magic (e.g. ID3-tagged FLAC/MP3/AAC)
        var startOff = 0
        var hasId3v2 = false
        if (read >= 10 && header[0] == 0x49.toByte() && header[1] == 0x44.toByte() && header[2] == 0x33.toByte()) {
            hasId3v2 = true
            val id3Size = ((header[6].toInt() and 0x7F) shl 21) or
                ((header[7].toInt() and 0x7F) shl 14) or
                ((header[8].toInt() and 0x7F) shl 7) or
                (header[9].toInt() and 0x7F)
            val candidate = 10 + id3Size
            if (candidate in 10 until (read - 4)) {
                startOff = candidate
            }
        }

        val magic = ascii4(header, startOff)

        // 1. FLAC: "fLaC"
        if (magic == "fLaC") {
            return parseFlacStreamInfo(header, startOff, read)
        }

        // 2. DSF: "DSD "
        if (magic == "DSD " && startOff + 76 <= read) {
            val ch = readLe16(header, startOff + 52)
            val sr = readLe32(header, startOff + 60).toInt()
            val bits = readLe16(header, startOff + 64)
            val s0 = header[startOff + 68].toLong() and 0xFF
            val s1 = header[startOff + 69].toLong() and 0xFF
            val s2 = header[startOff + 70].toLong() and 0xFF
            val s3 = header[startOff + 71].toLong() and 0xFF
            val s4 = header[startOff + 72].toLong() and 0xFF
            val s5 = header[startOff + 73].toLong() and 0xFF
            val s6 = header[startOff + 74].toLong() and 0xFF
            val s7 = header[startOff + 75].toLong() and 0xFF
            val sampleCount = s0 or (s1 shl 8) or (s2 shl 16) or (s3 shl 24) or
                (s4 shl 32) or (s5 shl 40) or (s6 shl 48) or (s7 shl 56)
            val finalSr = if (sr in 2_000_000..46_000_000) sr else 2_822_400
            val durationMs = if (finalSr > 0 && sampleCount > 0) (sampleCount * 1000L) / finalSr else 0L
            return FastAudioInfo(
                sampleRate = finalSr,
                bitDepth = if (bits > 0) bits else 1,
                channels = if (ch in 1..8) ch else 2,
                durationMs = durationMs,
                format = "DSD",
                isDsd = true
            )
        }

        // 3. DFF / DSDIFF: "FRM8" + "DSD " at offset +12
        if (magic == "FRM8" && startOff + 16 <= read && ascii4(header, startOff + 12) == "DSD ") {
            var dffSr = 2_822_400
            var dffCh = 2
            var pos = startOff + 16
            while (pos + 12 <= read) {
                val ckId = ascii4(header, pos)
                val ckSizeHi = readBe32(header, pos + 4)
                val ckSizeLo = readBe32(header, pos + 8)
                val ckSize = (ckSizeHi shl 32) or (ckSizeLo and 0xFFFFFFFFL)
                val dataStart = pos + 12
                if (ckId == "PROP" && dataStart + 4 <= read && ascii4(header, dataStart) == "SND ") {
                    var sub = dataStart + 4
                    val propEnd = minOf(read.toLong(), dataStart + ckSize).toInt()
                    while (sub + 12 <= propEnd) {
                        val subId = ascii4(header, sub)
                        val subSize = readBe32(header, sub + 8).toInt()
                        val subData = sub + 12
                        if (subId == "FS  " && subData + 4 <= propEnd) {
                            val parsedSr = readBe32(header, subData).toInt()
                            if (parsedSr in 2_000_000..46_000_000) dffSr = parsedSr
                        } else if (subId == "CHNL" && subData + 2 <= propEnd) {
                            val parsedCh = readBe16(header, subData)
                            if (parsedCh in 1..8) dffCh = parsedCh
                        }
                        if (subSize < 0) break
                        sub = subData + subSize + (subSize and 1)
                    }
                    break
                }
                if (ckSize <= 0 || ckSize > read) break
                pos = dataStart + ckSize.toInt() + (ckSize.toInt() and 1)
            }
            return FastAudioInfo(dffSr, 1, dffCh, 0L, format = "DSD", isDsd = true)
        }

        // 4. WAV: "RIFF" or "RF64" + "WAVE" (walks subchunks properly past JUNK/bext/LIST)
        if ((magic == "RIFF" || magic == "RF64") && startOff + 12 <= read && ascii4(header, startOff + 8) == "WAVE") {
            var pos = startOff + 12
            var ch = 2
            var sr = 44100
            var byteRate = 0L
            var bits = 16
            var foundFmt = false
            var dataSize = 0L
            while (pos + 8 <= read) {
                val ckId = ascii4(header, pos)
                val ckSize = readLe32(header, pos + 4)
                val ckData = pos + 8
                if (ckId == "fmt " && ckData + 16 <= read) {
                    ch = readLe16(header, ckData + 2)
                    sr = readLe32(header, ckData + 4).toInt()
                    byteRate = readLe32(header, ckData + 8)
                    bits = readLe16(header, ckData + 14)
                    foundFmt = true
                } else if (ckId == "data") {
                    dataSize = ckSize
                    if (foundFmt) break
                }
                if (ckSize < 0 || ckSize > Int.MAX_VALUE) break
                val next = ckData.toLong() + ckSize + (ckSize and 1L)
                if (next >= read) break
                pos = next.toInt()
            }
            if (foundFmt && sr in 8000..768000 && bits in 8..64) {
                val effectiveDataBytes = if (dataSize > 0) dataSize else (fileSize - 44L).coerceAtLeast(0L)
                val durationMs = if (byteRate > 0 && effectiveDataBytes > 0) (effectiveDataBytes * 1000L) / byteRate else 0L
                return FastAudioInfo(sr, bits.coerceAtMost(32), ch.coerceIn(1, 8), durationMs, format = "WAV")
            }
            return FastAudioInfo(44100, 16, 2, 0L, format = "WAV")
        }

        // 5. AIFF / AIFF-C: "FORM" + "AIFF"/"AIFC"
        if (magic == "FORM" && startOff + 12 <= read) {
            val subForm = ascii4(header, startOff + 8)
            if (subForm == "AIFF" || subForm == "AIFC") {
                var pos = startOff + 12
                while (pos + 8 <= read) {
                    val ckId = ascii4(header, pos)
                    val ckSize = readBe32(header, pos + 4).toInt()
                    if (ckId == "COMM" && pos + 8 + 18 <= read) {
                        val base = pos + 8
                        val ch = readBe16(header, base)
                        val frames = readBe32(header, base + 2)
                        val bits = readBe16(header, base + 6)
                        val exp = ((((header[base + 8].toInt() and 0x7F) shl 8) or (header[base + 9].toInt() and 0xFF)) - 16383)
                        val mant = ((header[base + 10].toLong() and 0xFF) shl 56) or
                            ((header[base + 11].toLong() and 0xFF) shl 48) or
                            ((header[base + 12].toLong() and 0xFF) shl 40) or
                            ((header[base + 13].toLong() and 0xFF) shl 32)
                        val sr = if (exp in 0..30) (mant ushr (63 - exp)).toInt() else 44100
                        val durationMs = if (sr > 0 && frames > 0) (frames * 1000L) / sr else 0L
                        if (sr in 8000..768000 && bits in 8..64) {
                            return FastAudioInfo(sr, bits.coerceAtMost(32), ch.coerceIn(1, 8), durationMs, format = "AIFF")
                        }
                        break
                    }
                    if (ckSize <= 0) break
                    pos += 8 + ckSize + (ckSize and 1)
                }
                return FastAudioInfo(44100, 16, 2, 0L, format = "AIFF")
            }
        }

        // 6. TTA1: "TTA1"
        if (magic == "TTA1" && startOff + 18 <= read) {
            val ch = readLe16(header, startOff + 6)
            val bits = readLe16(header, startOff + 8)
            val sr = readLe32(header, startOff + 10).toInt()
            val totalSamples = readLe32(header, startOff + 14)
            val durationMs = if (sr > 0 && totalSamples > 0) (totalSamples * 1000L) / sr else 0L
            if (sr in 8000..384000 && bits in 8..32) {
                return FastAudioInfo(sr, bits, ch.coerceIn(1, 8), durationMs, format = "TTA")
            }
            return FastAudioInfo(44100, 16, 2, durationMs, format = "TTA")
        }

        // 7. WavPack: "wvpk"
        if (magic == "wvpk" && startOff + 28 <= read) {
            val totalSamples = readLe32(header, startOff + 12)
            val flags = readLe32(header, startOff + 24).toInt()
            val bytesPerSample = (flags and 0x03) + 1
            val bits = if ((flags and 0x80) != 0) 32 else bytesPerSample * 8
            val isMono = (flags and 0x04) != 0
            val srIdx = (flags ushr 23) and 0x0F
            val wpRates = intArrayOf(6000, 8000, 9600, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 64000, 88200, 96000, 192000, 44100)
            val sr = wpRates[srIdx]
            val durationMs = if (sr > 0 && totalSamples > 0 && totalSamples != 0xFFFFFFFFL) (totalSamples * 1000L) / sr else 0L
            return FastAudioInfo(sr, bits.coerceIn(8, 32), if (isMono) 1 else 2, durationMs, format = "WV")
        }

        // 8. Monkey's Audio: "MAC "
        if (magic == "MAC ") {
            var sr = 44100
            var bits = 16
            var ch = 2
            if (startOff + 76 <= read) {
                val version = readLe16(header, startOff + 4)
                if (version >= 3980) {
                    val descBytes = readLe32(header, startOff + 8).toInt()
                    val hdrOff = startOff + descBytes
                    if (hdrOff in (startOff + 24)..(read - 24)) {
                        val parsedBits = readLe16(header, hdrOff + 16)
                        val parsedCh = readLe16(header, hdrOff + 18)
                        val parsedSr = readLe32(header, hdrOff + 20).toInt()
                        if (parsedBits in 8..32) bits = parsedBits
                        if (parsedCh in 1..8) ch = parsedCh
                        if (parsedSr in 8000..384000) sr = parsedSr
                    }
                }
            }
            return FastAudioInfo(sr, bits, ch, 0L, format = "APE")
        }

        // 9. TAK: "tBaK"
        if (magic == "tBaK") {
            return FastAudioInfo(44100, 16, 2, 0L, format = "TAK")
        }

        // 10. Ogg Container: "OggS" -> distinguish Opus / Ogg-FLAC / Vorbis
        if (magic == "OggS" && startOff + 28 <= read) {
            val numSegs = header[startOff + 26].toInt() and 0xFF
            val payloadOff = startOff + 27 + numSegs
            if (payloadOff + 16 <= read) {
                val p0 = ascii4(header, payloadOff)
                val p4 = ascii4(header, payloadOff + 4)
                // Opus: "OpusHead"
                if (p0 == "Opus" && p4 == "Head") {
                    val ch = (header[payloadOff + 9].toInt() and 0xFF).coerceIn(1, 8)
                    return FastAudioInfo(48000, 16, ch, 0L, format = "OPUS")
                }
                // Ogg-FLAC: 0x7F "FLAC" ... "fLaC"
                if (header[payloadOff] == 0x7F.toByte() && ascii4(header, payloadOff + 1) == "FLAC") {
                    val embeddedFlac = payloadOff + 9
                    if (embeddedFlac + 26 <= read && ascii4(header, embeddedFlac) == "fLaC") {
                        return parseFlacStreamInfo(header, embeddedFlac, read)
                    }
                    return FastAudioInfo(44100, 16, 2, 0L, format = "FLAC")
                }
                // Ogg Vorbis: 0x01 "vorbis"
                if (header[payloadOff] == 0x01.toByte() &&
                    ascii4(header, payloadOff + 1) == "vorb" &&
                    header[payloadOff + 5] == 0x69.toByte() && header[payloadOff + 6] == 0x73.toByte()
                ) {
                    val ch = (header[payloadOff + 11].toInt() and 0xFF).coerceIn(1, 8)
                    val sr = readLe32(header, payloadOff + 12).toInt()
                    return FastAudioInfo(if (sr in 8000..192000) sr else 44100, 16, ch, 0L, format = "OGG")
                }
            }
            return FastAudioInfo(44100, 16, 2, 0L, format = "OGG")
        }

        // 11. ASF / WMA: 30 26 B2 75 8E 66 CF 11
        if (startOff + 8 <= read &&
            header[startOff] == 0x30.toByte() && header[startOff + 1] == 0x26.toByte() &&
            header[startOff + 2] == 0xB2.toByte() && header[startOff + 3] == 0x75.toByte() &&
            header[startOff + 4] == 0x8E.toByte() && header[startOff + 5] == 0x66.toByte() &&
            header[startOff + 6] == 0xCF.toByte() && header[startOff + 7] == 0x11.toByte()
        ) {
            return FastAudioInfo(44100, 16, 2, 0L, format = "WMA")
        }

        // 12. Raw ADTS AAC vs MP3 Frame Sync (0xFF 0xE0..0xFF)
        if (startOff + 4 <= read) {
            val b0 = header[startOff].toInt() and 0xFF
            val b1 = header[startOff + 1].toInt() and 0xFF
            val b2 = header[startOff + 2].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val layerBits = (b1 ushr 1) and 0x03
                if (layerBits == 0 && (b1 and 0xF6) == 0xF0) {
                    // ADTS AAC
                    val aacRates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
                    val srIdx = (b2 ushr 2) and 0x0F
                    val sr = if (srIdx in aacRates.indices) aacRates[srIdx] else 44100
                    val b3 = header[startOff + 3].toInt() and 0xFF
                    val ch = (((b2 and 0x01) shl 2) or (b3 ushr 6)).coerceIn(1, 8)
                    return FastAudioInfo(sr, 16, ch, 0L, format = "AAC")
                } else if (layerBits != 0) {
                    // MPEG Audio Layer I/II/III (MP3)
                    val versionBits = (b1 ushr 3) and 0x03
                    val srIdx = (b2 ushr 2) and 0x03
                    if (versionBits != 1 && srIdx != 3) {
                        val sr = when (versionBits) {
                            3 -> intArrayOf(44100, 48000, 32000)[srIdx] // MPEG1
                            2 -> intArrayOf(22050, 24000, 16000)[srIdx] // MPEG2
                            else -> intArrayOf(11025, 12000, 8000)[srIdx] // MPEG2.5
                        }
                        val b3 = header[startOff + 3].toInt() and 0xFF
                        val ch = if (((b3 ushr 6) and 0x03) == 3) 1 else 2
                        return FastAudioInfo(sr, 16, ch, 0L, format = "MP3")
                    }
                }
            }
        }

        // If ID3v2 tag was larger than our 4 KB probe buffer, let MediaExtractor determine exact codec
        if (hasId3v2) return null

        return null
    }

    /**
     * Structured ISO BMFF / MP4 box walker (`moov -> trak -> mdia -> minf -> stbl -> stsd`).
     * Accurately identifies ALAC (`alac`), AAC (`mp4a`), FLAC (`fLaC`), Opus (`Opus`), etc.
     * Skips `mdat` properly (even when `moov` is at EOF) and NEVER false-triggers on lyrics/title text.
     */
    private data class Mp4CodecInfo(
        val format: String,
        val sampleRate: Int = 0,
        val bitDepth: Int = 0,
        val channels: Int = 0
    )

    private fun inspectMp4Channel(channel: FileChannel, ext: String): Mp4CodecInfo? {
        return try {
            val fileSize = channel.size()
            if (fileSize < 16L) return null
            val probe = ByteArray(12)
            if (readChannelFully(channel, 0L, probe, 12) < 12) return null
            if (ascii4(probe, 4) != "ftyp") return null

            val moovRange = findChildBox(channel, 0L, fileSize, "moov") ?: return null
            var pos = moovRange.first
            val moovEnd = moovRange.second
            val hdr = ByteArray(16)

            while (pos + 8 <= moovEnd) {
                val got = readChannelFully(channel, pos, hdr, minOf(16L, moovEnd - pos).toInt())
                if (got < 8) break
                val (boxSize, headerLen) = parseMp4BoxHeader(hdr, got, moovEnd - pos)
                if (boxSize < headerLen || pos + boxSize > moovEnd) break
                val boxType = ascii4(hdr, 4)
                if (boxType == "trak") {
                    val codec = inspectMp4TrackBox(channel, pos + headerLen, pos + boxSize, ext)
                    if (codec != null) return codec
                }
                pos += boxSize
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun inspectMp4TrackBox(channel: FileChannel, start: Long, end: Long, ext: String): Mp4CodecInfo? {
        val mdia = findChildBox(channel, start, end, "mdia") ?: return null
        val minf = findChildBox(channel, mdia.first, mdia.second, "minf") ?: return null
        val stbl = findChildBox(channel, minf.first, minf.second, "stbl") ?: return null
        val stsd = findChildBox(channel, stbl.first, stbl.second, "stsd") ?: return null

        // stsd is a FullBox: 4 bytes version+flags, 4 bytes entry_count
        val stsdDataStart = stsd.first
        val stsdEnd = stsd.second
        if (stsdDataStart + 16 > stsdEnd) return null
        val stsdHeader = ByteArray(8)
        if (readChannelFully(channel, stsdDataStart, stsdHeader, 8) < 8) return null
        val entryCount = readBe32(stsdHeader, 4).coerceAtMost(8L).toInt()

        var entryPos = stsdDataStart + 8
        val entryHdr = ByteArray(64)
        for (i in 0 until entryCount) {
            if (entryPos + 8 > stsdEnd) break
            val toRead = minOf(64L, stsdEnd - entryPos).toInt()
            val got = readChannelFully(channel, entryPos, entryHdr, toRead)
            if (got < 8) break
            val (entrySize, headerLen) = parseMp4BoxHeader(entryHdr, got, stsdEnd - entryPos)
            if (entrySize < headerLen) break
            val fourCc = ascii4(entryHdr, 4)
            when (fourCc) {
                "alac" -> {
                    var sr = 0
                    var bits = 16
                    var ch = 2
                    // Standard AudioSampleEntry header is 8 + 28 = 36 bytes; nested 'alac' specific box follows
                    val alacBoxPos = entryPos + 36L
                    if (alacBoxPos + 36L <= entryPos + entrySize) {
                        val alacCfg = ByteArray(36)
                        if (readChannelFully(channel, alacBoxPos, alacCfg, 36) >= 36 && ascii4(alacCfg, 4) == "alac") {
                            // FullBox (12 bytes) + ALACSpecificConfig (24 bytes):
                            // +4: compatibleVersion, +5: bitDepth, +9: numChannels, +20..23: sampleRate
                            val parsedBits = alacCfg[12 + 5].toInt() and 0xFF
                            val parsedCh = alacCfg[12 + 9].toInt() and 0xFF
                            val parsedSr = readBe32(alacCfg, 12 + 20).toInt()
                            if (parsedBits in 8..32) bits = parsedBits
                            if (parsedCh in 1..8) ch = parsedCh
                            if (parsedSr in 8000..384000) sr = parsedSr
                        }
                    }
                    return Mp4CodecInfo("ALAC", sr, bits, ch)
                }
                "fLaC" -> return Mp4CodecInfo("FLAC")
                "Opus" -> return Mp4CodecInfo("OPUS", 48000, 16, 2)
                "mp4a" -> {
                    val label = if (ext.equals("aac", true)) "AAC" else "M4A"
                    var ch = 2
                    var sr = 0
                    if (got >= 36) {
                        val parsedCh = readBe16(entryHdr, 24)
                        val parsedSr = readBe16(entryHdr, 32)
                        if (parsedCh in 1..8) ch = parsedCh
                        if (parsedSr in 8000..192000) sr = parsedSr
                    }
                    return Mp4CodecInfo(label, sr, 16, ch)
                }
                "ac-3", "ec-3" -> return Mp4CodecInfo("AC3", 0, 16, 2)
                "lpcm", "twos", "sowt", "raw " -> return Mp4CodecInfo("PCM")
            }
            entryPos += entrySize
        }
        return null
    }

    private fun findChildBox(channel: FileChannel, start: Long, end: Long, targetType: String): Pair<Long, Long>? {
        var pos = start
        val hdr = ByteArray(16)
        while (pos + 8 <= end) {
            val got = readChannelFully(channel, pos, hdr, minOf(16L, end - pos).toInt())
            if (got < 8) break
            val (boxSize, headerLen) = parseMp4BoxHeader(hdr, got, end - pos)
            if (boxSize < headerLen || pos + boxSize > end) break
            if (ascii4(hdr, 4) == targetType) {
                return Pair(pos + headerLen, pos + boxSize)
            }
            pos += boxSize
        }
        return null
    }

    private fun parseMp4BoxHeader(hdr: ByteArray, got: Int, remaining: Long): Pair<Long, Long> {
        val size32 = readBe32(hdr, 0)
        return when {
            size32 == 0L -> Pair(remaining, 8L)
            size32 == 1L && got >= 16 -> {
                val hi = readBe32(hdr, 8)
                val lo = readBe32(hdr, 12)
                Pair((hi shl 32) or (lo and 0xFFFFFFFFL), 16L)
            }
            else -> Pair(size32, 8L)
        }
    }

    private fun readChannelFully(channel: FileChannel, position: Long, dst: ByteArray, length: Int): Int {
        val buf = ByteBuffer.wrap(dst, 0, length)
        var pos = position
        var total = 0
        while (total < length) {
            val n = channel.read(buf, pos)
            if (n <= 0) break
            total += n
            pos += n
        }
        return total
    }

    private fun mapExtractorMimeToFormat(mime: String, ext: String): String? {
        val m = mime.lowercase()
        return when {
            m.contains("alac") -> "ALAC"
            m.contains("flac") -> "FLAC"
            m.contains("opus") -> "OPUS"
            m.contains("vorbis") -> "OGG"
            m == "audio/mpeg" || m.contains("mp3") -> "MP3"
            m.contains("mp4a") || m.contains("aac") -> {
                if (ext.equals("aac", true) || ext.equals("adts", true)) "AAC" else "M4A"
            }
            m.contains("wma") || m.contains("x-ms-wma") -> "WMA"
            m.contains("ac3") || m.contains("eac3") -> "AC3"
            else -> null
        }
    }

    private data class ExtractorAudioInfo(
        val format: String?,
        val sampleRate: Int,
        val bitDepth: Int,
        val channels: Int,
        val durationMs: Long
    )

    private fun inspectWithMediaExtractor(
        filePath: String?,
        pfd: ParcelFileDescriptor?,
        ext: String
    ): ExtractorAudioInfo? {
        val extractor = MediaExtractor()
        return try {
            when {
                !filePath.isNullOrBlank() -> extractor.setDataSource(filePath)
                pfd != null -> extractor.setDataSource(pfd.fileDescriptor)
                else -> return null
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue

                val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                val dur = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
                var bits = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    bits = when (fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                        AudioFormat.ENCODING_PCM_8BIT -> 8
                        AudioFormat.ENCODING_PCM_16BIT -> 16
                        AudioFormat.ENCODING_PCM_FLOAT -> 32
                        21 -> 24 // AudioFormat.ENCODING_PCM_24BIT_PACKED (API 31+)
                        22 -> 32 // AudioFormat.ENCODING_PCM_32BIT (API 31+)
                        else -> 0
                    }
                }
                val mappedFormat = mapExtractorMimeToFormat(mime, ext)
                return ExtractorAudioInfo(mappedFormat, sr, bits, ch, dur)
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Authoritative unified format + audio metadata detector for any local File.
     */
    fun detectAudioFormat(file: File): DetectedAudioFormat {
        val ext = file.extension.lowercase()
        val fast = extractFastAudioInfo(file)
        val mp4 = if (fast == null || ext == "m4a" || ext == "mp4" || ext == "m4b" || ext == "alac") {
            try {
                RandomAccessFile(file, "r").use { raf -> inspectMp4Channel(raf.channel, ext) }
            } catch (_: Exception) {
                null
            }
        } else null

        val needExtractor = (fast == null) ||
            (fast.sampleRate <= 0) ||
            (fast.durationMs <= 0L && fast.format in LOSSY_FORMATS) ||
            (mp4 != null && mp4.sampleRate <= 0)
        val extracted = if (needExtractor) inspectWithMediaExtractor(file.absolutePath, null, ext) else null

        return mergeDetectedFormat(ext, fast, mp4, extracted)
    }

    /**
     * Authoritative unified format + audio metadata detector for SAF ParcelFileDescriptor.
     */
    fun detectAudioFormat(pfd: ParcelFileDescriptor, fileName: String): DetectedAudioFormat {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val fast = extractFastAudioInfo(pfd)
        val mp4 = if (fast == null || ext == "m4a" || ext == "mp4" || ext == "m4b" || ext == "alac") {
            try {
                ParcelFileDescriptor.dup(pfd.fileDescriptor).use { dupPfd ->
                    FileInputStream(dupPfd.fileDescriptor).use { fis -> inspectMp4Channel(fis.channel, ext) }
                }
            } catch (_: Exception) {
                null
            }
        } else null

        val needExtractor = (fast == null) ||
            (fast.sampleRate <= 0) ||
            (fast.durationMs <= 0L && fast.format in LOSSY_FORMATS) ||
            (mp4 != null && mp4.sampleRate <= 0)
        val extracted = if (needExtractor) inspectWithMediaExtractor(null, pfd, ext) else null

        return mergeDetectedFormat(ext, fast, mp4, extracted)
    }

    /**
     * Convenience wrapper used by AudioPlayerController and DB repair.
     */
    fun inspectTrackAudioFormat(context: Context, track: AudioTrack): DetectedAudioFormat? {
        val rawPath = track.path
        if (rawPath.startsWith("http://", true) || rawPath.startsWith("https://", true)) return null
        return try {
            if (rawPath.startsWith("content://")) {
                val uri = Uri.parse(rawPath)
                var name = track.rawPath.substringAfterLast('/').ifBlank { "${track.title}.${track.format.lowercase()}" }
                try {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val dn = c.getString(0)
                            if (!dn.isNullOrBlank()) name = dn
                        }
                    }
                } catch (_: Exception) {}
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    detectAudioFormat(pfd, name)
                }
            } else {
                val f = File(rawPath)
                if (f.exists() && f.canRead()) detectAudioFormat(f) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun mergeDetectedFormat(
        ext: String,
        fast: FastAudioInfo?,
        mp4: Mp4CodecInfo?,
        extracted: ExtractorAudioInfo?
    ): DetectedAudioFormat {
        // Priority: 1. Structured MP4 stsd codec -> 2. Binary magic header -> 3. MediaExtractor MIME -> 4. Extension
        val format = when {
            mp4 != null -> mp4.format
            fast?.format != null -> fast.format
            extracted?.format != null -> extracted.format
            else -> defaultFormatForExtension(ext)
        }

        val isDsd = (fast?.isDsd == true) || format == "DSD" || format == "DSF" || format == "DFF"

        val sampleRate = when {
            fast != null && fast.sampleRate > 0 -> fast.sampleRate
            mp4 != null && mp4.sampleRate > 0 -> mp4.sampleRate
            extracted != null && extracted.sampleRate > 0 -> extracted.sampleRate
            isDsd -> 2_822_400
            else -> 44100
        }

        val channels = when {
            fast != null && fast.channels in 1..8 -> fast.channels
            mp4 != null && mp4.channels in 1..8 -> mp4.channels
            extracted != null && extracted.channels in 1..8 -> extracted.channels
            else -> 2
        }

        val bitDepth = when {
            isDsd -> 1
            format in LOSSY_FORMATS -> 16
            mp4 != null && mp4.bitDepth in 8..32 -> mp4.bitDepth
            fast != null && fast.bitDepth in 8..32 -> fast.bitDepth
            extracted != null && extracted.bitDepth in 8..32 -> extracted.bitDepth
            else -> 16
        }

        val durationMs = when {
            fast != null && fast.durationMs > 0L -> fast.durationMs
            extracted != null && extracted.durationMs > 0L -> extracted.durationMs
            else -> 0L
        }

        val dsdRate = if (isDsd) computeDsdRate(sampleRate) else 0

        return DetectedAudioFormat(
            format = format,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            channels = channels,
            durationMs = durationMs,
            isDsd = isDsd,
            dsdRate = dsdRate
        )
    }

    fun extractAndSaveArtwork(mmr: MediaMetadataRetriever, key: String, parentDir: File? = null): Uri? {
        try {
            val cacheDir = HiresiaApplication.instance.cacheDir
            val coversDir = File(cacheDir, "covers").apply { if (!exists()) mkdirs() }
            val coverFile = File(coversDir, "${Math.abs(key.hashCode())}.jpg")

            val artBytes = mmr.embeddedPicture
            if (artBytes != null && artBytes.isNotEmpty()) {
                if (!coverFile.exists() || coverFile.length() == 0L) {
                    coverFile.writeBytes(artBytes)
                }
                return Uri.fromFile(coverFile)
            }

            // Fallback: check parent directory for standard cover images
            if (parentDir != null && parentDir.exists() && parentDir.isDirectory) {
                val standardNames = listOf("cover.jpg", "folder.jpg", "album.jpg", "front.jpg", "art.jpg", "cover.png")
                for (name in standardNames) {
                    val img = File(parentDir, name)
                    if (img.exists() && img.length() > 0) {
                        return Uri.fromFile(img)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error extracting artwork for $key: ${e.message}")
        }
        return null
    }

    fun parseTrackFromFile(file: File, folderSearchId: Long): AudioTrack {
        val detected = detectAudioFormat(file)
        var title = file.nameWithoutExtension
        var artist = file.parentFile?.name ?: "Unknown Artist"
        var album = file.parentFile?.name ?: "Unknown Album"
        var durationMs: Long = detected.durationMs
        var sampleRate = detected.sampleRate
        val bitDepth = detected.bitDepth
        val channels = detected.channels
        val format = detected.format
        val isDsd = detected.isDsd
        val dsdRate = detected.dsdRate
        var artUri: Uri? = null

        // MMR for ID3/Vorbis/MP4 tags and embedded artwork
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            val metaTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val metaArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val metaAlbum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val metaDuration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val metaSr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)

            if (!metaTitle.isNullOrBlank()) title = metaTitle.trim()
            if (!metaArtist.isNullOrBlank()) artist = metaArtist.trim()
            if (!metaAlbum.isNullOrBlank()) album = metaAlbum.trim()
            metaDuration?.toLongOrNull()?.let { if (it > 0 && durationMs <= 0) durationMs = it }
            metaSr?.toIntOrNull()?.let { if (it > 0 && sampleRate <= 0) sampleRate = it }

            artUri = extractAndSaveArtwork(mmr, file.absolutePath, file.parentFile)
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        return AudioTrack(
            id = System.currentTimeMillis() + (0..9999).random(),
            title = title,
            artist = artist,
            album = album,
            path = file.absolutePath,
            durationMs = durationMs,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            channels = channels,
            format = format,
            isDsd = isDsd,
            dsdRate = dsdRate,
            albumArtUri = artUri,
            sizeBytes = file.length(),
            rawPath = file.absolutePath,
            isUserImported = true,
            folderSearchId = folderSearchId
        )
    }

    fun importFromUri(
        context: Context,
        uri: Uri,
        knownFileName: String? = null,
        knownSize: Long? = null,
        defaultAlbum: String? = null,
        folderSearchId: Long = 0L
    ): AudioTrack? {
        try {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}

            var fileName = knownFileName ?: "Unknown Audio"
            var fileSize: Long = knownSize ?: 0

            if (knownFileName == null || knownSize == null) {
                try {
                    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (cursor.moveToFirst()) {
                            if (nameCol != -1) fileName = cursor.getString(nameCol) ?: fileName
                            if (sizeCol != -1) fileSize = cursor.getLong(sizeCol)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Cursor query error for $uri: ${e.message}")
                }
            }

            val ext = fileName.substringAfterLast('.', "").lowercase()
            var isDsd = ext == "dsf" || ext == "dff"
            var dsdRate = if (isDsd) 64 else 0
            var format = defaultFormatForExtension(ext)
            var title = fileName.substringBeforeLast('.')
            var artist = "Unknown Artist"
            var album = defaultAlbum ?: "Imported Tracks"
            var durationMs: Long = 0
            var sampleRate = if (isDsd) 2_822_400 else 44100
            var bitDepth = if (isDsd) 1 else 16
            var channels = 2
            var artUri: Uri? = null

            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val detected = detectAudioFormat(pfd, fileName)
                    format = detected.format
                    sampleRate = detected.sampleRate
                    bitDepth = detected.bitDepth
                    channels = detected.channels
                    isDsd = detected.isDsd
                    dsdRate = detected.dsdRate
                    if (detected.durationMs > 0) durationMs = detected.durationMs

                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(pfd.fileDescriptor)
                        val metaTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        val metaArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        val metaAlbum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        val metaDuration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        val metaSr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)

                        if (!metaTitle.isNullOrBlank()) title = metaTitle.trim()
                        if (!metaArtist.isNullOrBlank()) artist = metaArtist.trim()
                        if (!metaAlbum.isNullOrBlank()) album = metaAlbum.trim()
                        metaDuration?.toLongOrNull()?.let { if (it > 0 && durationMs <= 0) durationMs = it }
                        metaSr?.toIntOrNull()?.let { if (it > 0 && sampleRate <= 0) sampleRate = it }

                        artUri = extractAndSaveArtwork(mmr, uri.toString())
                    } finally {
                        try { mmr.release() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "FileDescriptor MMR fallback for $uri: ${e.message}")
            }

            val physical = StoragePathUtils.resolvePhysicalPath(context, uri)
            val effectivePath = if (physical != null && File(physical).exists()) physical else uri.toString()
            val effectiveRawPath = physical ?: StoragePathUtils.getDisplayablePath(context, uri.toString())

            return AudioTrack(
                id = System.currentTimeMillis() + (0..9999).random(),
                title = title,
                artist = artist,
                album = album,
                path = effectivePath,
                durationMs = durationMs,
                sampleRate = sampleRate,
                bitDepth = bitDepth,
                channels = channels,
                format = format,
                isDsd = isDsd,
                dsdRate = dsdRate,
                albumArtUri = artUri,
                sizeBytes = fileSize,
                rawPath = effectiveRawPath,
                isUserImported = true,
                folderSearchId = folderSearchId
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import audio from $uri", e)
            return null
        }
    }

    /* -------------------------------------------------------------
     * C++ Engine Recursive Scanner Engine
     * ------------------------------------------------------------- */

    private fun scanPhysicalDirectoryRecursive(
        dir: File,
        folderSearchId: Long,
        outList: MutableList<AudioTrack>,
        onProgress: ((String, Int) -> Unit)?
    ) {
        if (isScanAborted || !dir.exists() || !dir.isDirectory) return

        // Standard check: ignore directories with .nomedia
        if (File(dir, ".nomedia").exists()) return

        val files = dir.listFiles() ?: return
        for (f in files) {
            if (isScanAborted) return
            if (f.name.startsWith(".")) continue

            if (f.isDirectory) {
                scanPhysicalDirectoryRecursive(f, folderSearchId, outList, onProgress)
            } else if (f.isFile && f.canRead()) {
                val ext = f.extension.lowercase()
                if (ext in SUPPORTED_AUDIO_EXTENSIONS && ext != "cue" && ext != "iso") {
                    val track = parseTrackFromFile(f, folderSearchId)
                    outList.add(track)
                    onProgress?.invoke(f.name, outList.size)
                }
            }
        }
    }

    private fun scanSafFolderRecursive(
        context: Context,
        docDir: DocumentFile,
        folderSearchId: Long,
        outList: MutableList<AudioTrack>,
        onProgress: ((String, Int) -> Unit)?
    ) {
        if (isScanAborted || !docDir.exists() || !docDir.isDirectory) return

        val children = docDir.listFiles()
        if (children.any { it.name == ".nomedia" }) return

        for (doc in children) {
            if (isScanAborted) return
            val name = doc.name ?: continue
            if (name.startsWith(".")) continue

            if (doc.isDirectory) {
                scanSafFolderRecursive(context, doc, folderSearchId, outList, onProgress)
            } else if (doc.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext in SUPPORTED_AUDIO_EXTENSIONS && ext != "cue" && ext != "iso") {
                    val resolvedDocPath = StoragePathUtils.resolvePhysicalPath(context, doc.uri)
                    val track = if (resolvedDocPath != null && File(resolvedDocPath).exists()) {
                        parseTrackFromFile(File(resolvedDocPath), folderSearchId)
                    } else {
                        importFromUri(
                            context = context,
                            uri = doc.uri,
                            knownFileName = name,
                            knownSize = doc.length(),
                            defaultAlbum = docDir.name ?: "SAF Music",
                            folderSearchId = folderSearchId
                        )
                    }
                    if (track != null) {
                        outList.add(track)
                        onProgress?.invoke(name, outList.size)
                    }
                }
            }
        }
    }

    /* -------------------------------------------------------------
     * Pustaka Folder Management (FolderSearch)
     * ------------------------------------------------------------- */

    fun getLibraryFolders(context: Context): List<LibraryFolder> {
        val db = HiresiaLibraryDatabase.getInstance(context)
        return db.getFolderSearches()
    }

    fun addLibraryFolder(context: Context, pathOrUri: String, friendlyName: String, isSaf: Boolean): LibraryFolder {
        val db = HiresiaLibraryDatabase.getInstance(context)
        val id = db.addOrGetFolderSearch(pathOrUri, friendlyName, isSaf)
        return LibraryFolder(
            id = id,
            pathOrUri = pathOrUri,
            friendlyName = friendlyName,
            isSaf = isSaf,
            trackCount = 0,
            lastScanned = 0L
        )
    }

    fun removeLibraryFolder(context: Context, folderId: Long) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        db.removeFolderSearch(folderId)
    }

    /**
     * Rescans all registered FolderSearch entries recursively and syncs with SQLite database.
     */
    suspend fun rescanLibraryFolders(
        context: Context,
        onProgress: ((folderName: String, currentFile: String, totalCount: Int) -> Unit)? = null
    ): List<AudioTrack> = withContext(Dispatchers.IO) {
        isScanAborted = false
        val db = HiresiaLibraryDatabase.getInstance(context)
        var folders = db.getFolderSearches()

        // Only scan folders explicitly added by the owner
        ensureDefaultFoldersRegistered(context)
        folders = db.getFolderSearches()

        var cumulativeCount = 0

        for (folder in folders) {
            if (isScanAborted) break
            val scannedTracks = mutableListOf<AudioTrack>()

            if (folder.isSaf || folder.pathOrUri.startsWith("content://")) {
                val physicalPath = StoragePathUtils.resolvePhysicalPath(context, Uri.parse(folder.pathOrUri))
                if (physicalPath != null && File(physicalPath).exists() && File(physicalPath).isDirectory) {
                    val dir = File(physicalPath)
                    scanPhysicalDirectoryRecursive(dir, folder.id, scannedTracks) { curFile, count ->
                        onProgress?.invoke(folder.friendlyName, curFile, cumulativeCount + count)
                    }
                } else {
                    try {
                        val treeUri = Uri.parse(folder.pathOrUri)
                        val treeRoot = DocumentFile.fromTreeUri(context, treeUri)
                        if (treeRoot != null && treeRoot.exists()) {
                            scanSafFolderRecursive(context, treeRoot, folder.id, scannedTracks) { curFile, count ->
                                onProgress?.invoke(folder.friendlyName, curFile, cumulativeCount + count)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error scanning SAF folder ${folder.pathOrUri}", e)
                    }
                }
            } else {
                val dir = File(folder.pathOrUri)
                if (dir.exists() && dir.isDirectory) {
                    scanPhysicalDirectoryRecursive(dir, folder.id, scannedTracks) { curFile, count ->
                        onProgress?.invoke(folder.friendlyName, curFile, cumulativeCount + count)
                    }
                }
            }

            cumulativeCount += scannedTracks.size
            // Incremental sync directly in SQLite database
            db.syncFolderSongs(folder.id, scannedTracks)
        }

        db.getAllSongs()
    }

    private fun ensureDefaultFoldersRegistered(context: Context) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        val extStorage = Environment.getExternalStorageDirectory().absolutePath

        // CRITICAL FIX: Owner decides what folders to scan.
        // Purge whole internal storage search root if present.
        db.cleanupRootInternalStorage(extStorage)
    }

    /* -------------------------------------------------------------
     * Main Data Queries (Replacing Old MediaStore & JSON)
     * ------------------------------------------------------------- */

    private const val PREF_MIGRATIONS = "hiresia_library_migrations"
    private const val KEY_FORMAT_REPAIR_V115 = "format_repair_v115_done"

    private fun repairTrackFormatsIfNeeded(context: Context, db: HiresiaLibraryDatabase) {
        val prefs = context.getSharedPreferences(PREF_MIGRATIONS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_FORMAT_REPAIR_V115, false)) return

        try {
            val existing = db.getAllSongs()
            if (existing.isNotEmpty()) {
                val updates = ArrayList<HiresiaLibraryDatabase.SongFormatUpdate>()
                for (track in existing) {
                    val detected = inspectTrackAudioFormat(context, track) ?: continue
                    val needsUpdate = detected.format != track.format ||
                        (detected.sampleRate > 0 && detected.sampleRate != track.sampleRate) ||
                        (detected.bitDepth > 0 && detected.bitDepth != track.bitDepth) ||
                        (detected.channels in 1..8 && detected.channels != track.channels)
                    if (needsUpdate) {
                        updates.add(
                            HiresiaLibraryDatabase.SongFormatUpdate(
                                songId = track.id,
                                format = detected.format,
                                sampleRate = detected.sampleRate,
                                bitDepth = detected.bitDepth,
                                channels = detected.channels
                            )
                        )
                    }
                }
                if (updates.isNotEmpty()) {
                    db.updateSongFormatsBatch(updates)
                }
            }
            prefs.edit().putBoolean(KEY_FORMAT_REPAIR_V115, true).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Format auto-repair pass skipped: ${e.message}")
        }
    }

    suspend fun loadLocalTracks(context: Context): List<AudioTrack> = withContext(Dispatchers.IO) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        db.migrateSafPathsToPhysical(context)
        ensureDefaultFoldersRegistered(context)
        repairTrackFormatsIfNeeded(context, db)
        db.getAllSongs()
    }

    fun removeFolderAndSongs(context: Context, item: FolderItem) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        if (item.folderSearchId > 0L) {
            db.removeFolderSearch(item.folderSearchId)
        }
        db.removeFolderAndSongs(item.path)
    }

    fun searchTracks(context: Context, query: String): List<AudioTrack> {
        val db = HiresiaLibraryDatabase.getInstance(context)
        return db.searchSongs(query)
    }

    fun ensureTrackArtwork(track: AudioTrack): AudioTrack {
        if (track.albumArtUri != null) return track
        val raw = track.rawPath.ifEmpty { track.path }
        val f = File(raw)
        if (!f.exists() || !f.canRead()) return track
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(f.absolutePath)
            val uri = extractAndSaveArtwork(mmr, f.absolutePath, f.parentFile)
            if (uri != null) track.copy(albumArtUri = uri) else track
        } catch (_: Exception) {
            track
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    fun getAlbums(allTracks: List<AudioTrack>): List<Album> {
        return allTracks
            .groupBy { it.album.ifBlank { "Unknown Album" } }
            .map { (albumTitle, tracks) ->
                val first = tracks.first()
                val artUri = tracks.firstNotNullOfOrNull { it.albumArtUri }
                Album(
                    id = first.id,
                    title = albumTitle,
                    artist = first.artist,
                    trackCount = tracks.size,
                    albumArtUri = artUri
                )
            }
            .sortedBy { it.title.lowercase() }
    }

    fun getArtists(allTracks: List<AudioTrack>): List<Artist> {
        return allTracks
            .groupBy { it.artist.ifBlank { "Unknown Artist" } }
            .map { (artistName, tracks) ->
                val albumCount = tracks.map { it.album }.distinct().size
                val artUri = tracks.firstNotNullOfOrNull { it.albumArtUri }
                Artist(
                    id = tracks.first().id,
                    name = artistName,
                    trackCount = tracks.size,
                    albumCount = albumCount,
                    albumArtUri = artUri
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    fun getFolderItems(
        context: Context,
        currentPath: String,
        allTracks: List<AudioTrack>,
        sortOrder: FolderSortOrder = FolderSortOrder.NAME_ASC
    ): List<FolderItem> {
        val db = HiresiaLibraryDatabase.getInstance(context)
        return db.getFolderHierarchyItems(context, currentPath, allTracks, sortOrder)
    }

    /* -------------------------------------------------------------
     * SAF Multi-File & Folder Imports
     * ------------------------------------------------------------- */

    suspend fun importFromUris(context: Context, uris: List<Uri>): List<AudioTrack> = withContext(Dispatchers.IO) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        val defaultFolderId = db.addOrGetFolderSearch("content://imported", "Lagu Impor (SAF)", isSaf = true)

        val imported = mutableListOf<AudioTrack>()
        for (uri in uris) {
            val track = importFromUri(context, uri, folderSearchId = defaultFolderId)
            if (track != null) {
                imported.add(track)
            }
        }
        if (imported.isNotEmpty()) {
            db.syncFolderSongs(defaultFolderId, imported)
        }
        imported
    }

    suspend fun importFromTreeUri(
        context: Context,
        treeUri: Uri,
        onProgress: ((folderName: String, currentFile: String, count: Int) -> Unit)? = null
    ): List<AudioTrack> = withContext(Dispatchers.IO) {
        isScanAborted = false
        try {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            Log.w(TAG, "Tree persistable permission error: ${e.message}")
        }

        val db = HiresiaLibraryDatabase.getInstance(context)
        val existingPaths = db.getFolderSearches().map { it.pathOrUri }.toSet()
        val physicalPath = StoragePathUtils.resolvePhysicalPath(context, treeUri)
        if (physicalPath != null) {
            val dir = File(physicalPath)
            if (dir.exists() && dir.isDirectory) {
                val friendlyName = dir.name.ifBlank { "Folder Musik" }
                val isNewFolder = dir.absolutePath !in existingPaths
                onProgress?.invoke(friendlyName, "Menyiapkan folder...", 0)
                val folder = addLibraryFolder(context, dir.absolutePath, friendlyName, isSaf = false)
                val folderTracks = mutableListOf<AudioTrack>()
                scanPhysicalDirectoryRecursive(dir, folder.id, folderTracks) { curFile, count ->
                    onProgress?.invoke(friendlyName, curFile, count)
                }
                if (isScanAborted) {
                    if (isNewFolder) {
                        db.removeFolderSearch(folder.id)
                    }
                    return@withContext emptyList()
                }
                onProgress?.invoke(friendlyName, "Menyimpan ke pustaka...", folderTracks.size)
                db.syncFolderSongs(folder.id, folderTracks)
                return@withContext folderTracks
            }
        }

        val treeRoot = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
        val friendlyName = treeRoot.name ?: "SAF Folder"
        val isNewSafFolder = treeUri.toString() !in existingPaths
        onProgress?.invoke(friendlyName, "Menyiapkan folder SAF...", 0)
        val folder = addLibraryFolder(context, treeUri.toString(), friendlyName, isSaf = true)

        val folderTracks = mutableListOf<AudioTrack>()
        scanSafFolderRecursive(context, treeRoot, folder.id, folderTracks) { curFile, count ->
            onProgress?.invoke(friendlyName, curFile, count)
        }

        if (isScanAborted) {
            if (isNewSafFolder) {
                db.removeFolderSearch(folder.id)
            }
            return@withContext emptyList()
        }
        onProgress?.invoke(friendlyName, "Menyimpan ke pustaka...", folderTracks.size)
        db.syncFolderSongs(folder.id, folderTracks)
        folderTracks
    }

    fun saveCustomTracks(context: Context, tracks: List<AudioTrack>) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        val defaultFolderId = db.addOrGetFolderSearch("content://imported", "Lagu Impor (SAF)", isSaf = true)
        db.syncFolderSongs(defaultFolderId, tracks)
    }

    fun clearCustomTracks(context: Context) {
        val db = HiresiaLibraryDatabase.getInstance(context)
        val searches = db.getFolderSearches()
        for (s in searches) {
            if (s.isSaf || s.pathOrUri.startsWith("content://")) {
                db.removeFolderSearch(s.id)
            }
        }
    }
}
