package com.hiresia.audioplayer.ui

import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.hiresia.audioplayer.R
import com.hiresia.audioplayer.databinding.ItemTrackBinding
import com.hiresia.audioplayer.model.AudioTrack
import com.hiresia.audioplayer.repository.AudioSettingsRepository
import java.util.Locale

/**
 * Borderless, typography-first audiophile format & source styling.
 * Eliminates boxed/stroked pills in track lists while keeping Hi-Res/DSD immediately legible:
 *  - DSD / Hi-Res Lossless (>=24-bit or >=88.2kHz): subtle warm gold micro-typography ("· FLAC 96/24", "· DSD64")
 *  - Standard Lossless (16-bit 44.1/48kHz): clean neutral label ("· FLAC", "· ALAC")
 *  - Lossy: quiet low-emphasis label ("· MP3", "· AAC")
 *  - Local source badge is hidden (only non-local/streaming exceptions are shown).
 */
object FormatBadgeStyler {
    private val LOSSLESS_FORMATS = setOf(
        "FLAC", "WAV", "ALAC", "DSD", "DSF", "DFF", "AIFF", "AIF", "WV", "WAVPACK", "TTA", "APE", "TAK", "PCM"
    )

    fun isLosslessFormat(format: String, isDsd: Boolean = false): Boolean {
        if (isDsd) return true
        val norm = format.trim().uppercase(Locale.US)
        if (norm in LOSSLESS_FORMATS) return true
        return norm.contains("FLAC") || norm.contains("DSD") || norm.contains("ALAC") ||
            norm.contains("WAV") || norm.contains("AIFF") || norm.contains("LOSSLESS")
    }

    fun isHiResQuality(format: String, sampleRate: Int, bitDepth: Int, isDsd: Boolean = false): Boolean {
        if (isDsd) return true
        return isLosslessFormat(format, false) && (bitDepth >= 24 || sampleRate >= 88200)
    }

    fun formatCompactRate(sampleRate: Int): String {
        if (sampleRate <= 0) return ""
        val khz = sampleRate / 1000.0
        return if (sampleRate % 1000 == 0) {
            "${sampleRate / 1000}"
        } else {
            String.format(Locale.US, "%.1f", khz).removeSuffix(".0")
        }
    }

    fun formatTrackBadgeLabel(track: AudioTrack): String {
        if (track.isDsd) {
            val rate = if (track.dsdRate > 0) track.dsdRate else 64
            return "· DSD$rate"
        }
        val fmt = track.format.ifBlank { "AUDIO" }.uppercase(Locale.US)
        val hiRes = isHiResQuality(fmt, track.sampleRate, track.bitDepth, false)
        if (hiRes) {
            val rate = formatCompactRate(track.sampleRate)
            val bits = if (track.bitDepth > 0) track.bitDepth else 24
            return if (rate.isNotEmpty()) "· $fmt $rate/$bits" else "· $fmt"
        }
        return "· $fmt"
    }

    fun applyBadge(
        view: TextView,
        format: String,
        sampleRate: Int = 44100,
        bitDepth: Int = 16,
        isDsd: Boolean = false
    ) {
        val lossless = isLosslessFormat(format, isDsd)
        val hiRes = isHiResQuality(format, sampleRate, bitDepth, isDsd)
        val palette = AudioSettingsRepository.paletteIndex

        val textColor = when (palette) {
            AudioSettingsRepository.PALETTE_D_OBSIDIAN_GOLD -> when {
                hiRes -> Color.parseColor("#E3C172")
                lossless -> Color.parseColor("#9C9B95")
                else -> Color.parseColor("#737378")
            }
            AudioSettingsRepository.PALETTE_C_AEGEAN -> when {
                hiRes -> Color.parseColor("#9A5C12")
                lossless -> Color.parseColor("#3E658C")
                else -> Color.parseColor("#738394")
            }
            else -> when {
                hiRes -> Color.parseColor("#8F5B14")
                lossless -> Color.parseColor("#3C5E48")
                else -> Color.parseColor("#767E77")
            }
        }

        view.background = null
        view.setPadding(0, 0, 0, 0)
        view.setTextColor(textColor)
        view.typeface = if (hiRes) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.SANS_SERIF
    }

    fun applySourceBadge(view: TextView, track: AudioTrack, large: Boolean = false) {
        if (!track.isOnlineSource) {
            view.visibility = View.GONE
            view.background = null
            view.text = ""
            return
        }

        view.visibility = View.VISIBLE
        val label = track.getSourceLabel(AudioSettingsRepository.isEnglish)
        view.text = if (large) label.uppercase(Locale.US) else "$label ·"

        val palette = AudioSettingsRepository.paletteIndex
        val textColor = when (palette) {
            AudioSettingsRepository.PALETTE_D_OBSIDIAN_GOLD -> Color.parseColor("#E3C172")
            AudioSettingsRepository.PALETTE_C_AEGEAN -> Color.parseColor("#1664B0")
            else -> Color.parseColor("#1E4D32")
        }

        view.background = null
        view.setPadding(0, 0, 0, 0)
        view.setTextColor(textColor)
    }
}

class TrackAdapter(
    private var tracks: List<AudioTrack>,
    private val onTrackClick: (Int, AudioTrack) -> Unit,
    private val onTrackLongClick: ((Int, AudioTrack) -> Boolean)? = null
) : RecyclerView.Adapter<TrackAdapter.TrackViewHolder>() {

    private var selectedTrackId: Long = -1
    private var cachedSelectableBgResId: Int = 0

    class TrackViewHolder(val binding: ItemTrackBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        if (cachedSelectableBgResId == 0) {
            val outValue = TypedValue()
            if (parent.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                cachedSelectableBgResId = outValue.resourceId
            }
        }
        return TrackViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        val track = tracks[position]
        val context = holder.itemView.context
        val isSelected = track.id == selectedTrackId

        val accentColor = AudioSettingsRepository.getAccentColor(context)
        val isSpacious = AudioSettingsRepository.listDensity == 1
        val vPadding = if (isSpacious) (13 * context.resources.displayMetrics.density).toInt() else (9 * context.resources.displayMetrics.density).toInt()
        if (holder.itemView.paddingTop != vPadding) {
            holder.itemView.setPadding(holder.itemView.paddingLeft, vPadding, holder.itemView.paddingRight, vPadding)
        }

        if (isSelected) {
            holder.binding.tvTrackTitle.setTextColor(accentColor)
            holder.binding.tvTrackTitle.text = track.title
            holder.itemView.setBackgroundColor(ColorUtils.setAlphaComponent(accentColor, 20))
        } else {
            holder.binding.tvTrackTitle.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            holder.binding.tvTrackTitle.text = track.title
            if (cachedSelectableBgResId != 0) {
                holder.itemView.setBackgroundResource(cachedSelectableBgResId)
            } else {
                holder.itemView.background = null
            }
        }

        holder.binding.tvTrackArtist.text = track.artist
        FormatBadgeStyler.applySourceBadge(holder.binding.tvSourceBadge, track)
        holder.binding.tvFormatBadge.text = FormatBadgeStyler.formatTrackBadgeLabel(track)
        FormatBadgeStyler.applyBadge(
            view = holder.binding.tvFormatBadge,
            format = track.format,
            sampleRate = track.sampleRate,
            bitDepth = track.bitDepth,
            isDsd = track.isDsd
        )
        holder.binding.tvTrackDuration.text = formatDuration(track.durationMs)
        holder.binding.tvTrackTitle.isSelected = isSelected

        val placeholder = AudioSettingsRepository.getDefaultCoverResId()
        if (track.albumArtUri != null) {
            Glide.with(context)
                .load(track.albumArtUri)
                .override(128, 128)
                .dontAnimate()
                .placeholder(placeholder)
                .error(placeholder)
                .into(holder.binding.ivTrackArt)
        } else {
            Glide.with(context).clear(holder.binding.ivTrackArt)
            holder.binding.ivTrackArt.setImageResource(placeholder)
        }

        holder.itemView.setOnClickListener {
            onTrackClick(position, track)
        }

        holder.binding.btnTrackMenu.setOnClickListener {
            onTrackLongClick?.invoke(position, track)
        }

        holder.itemView.setOnLongClickListener {
            onTrackLongClick?.invoke(position, track) ?: false
        }
    }

    override fun getItemCount(): Int = tracks.size

    fun getTracks(): List<AudioTrack> = tracks

    fun updateTracks(newTracks: List<AudioTrack>) {
        if (tracks === newTracks || (tracks.size == newTracks.size && tracks == newTracks)) {
            return
        }
        tracks = newTracks
        notifyDataSetChanged()
    }

    fun setSelectedTrackId(id: Long) {
        val prevId = selectedTrackId
        selectedTrackId = id
        val prevIdx = tracks.indexOfFirst { it.id == prevId }
        val newIdx = tracks.indexOfFirst { it.id == id }
        if (prevIdx != -1) notifyItemChanged(prevIdx)
        if (newIdx != -1) notifyItemChanged(newIdx)
    }

    private fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000).toInt()
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
