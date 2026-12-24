package com.hiresia.audioplayer.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.hiresia.audioplayer.R
import com.hiresia.audioplayer.databinding.ItemStreamingCardBinding
import com.hiresia.audioplayer.databinding.ItemStreamingStationBinding
import com.hiresia.audioplayer.model.AudioTrack
import com.hiresia.audioplayer.repository.AudioSettingsRepository
import com.hiresia.audioplayer.streaming.StreamingAlbum
import com.hiresia.audioplayer.streaming.StreamingStation

class StreamingStationAdapter(
    private var stations: List<StreamingStation>,
    private val onPlayClick: (StreamingStation) -> Unit,
    private val onLongClick: ((StreamingStation) -> Unit)? = null
) : RecyclerView.Adapter<StreamingStationAdapter.VH>() {

    private var activeStreamUrl: String = ""

    class VH(val binding: ItemStreamingStationBinding) : RecyclerView.ViewHolder(binding.root)

    fun updateStations(newList: List<StreamingStation>, activeUrl: String = activeStreamUrl) {
        stations = newList
        activeStreamUrl = activeUrl
        notifyDataSetChanged()
    }

    fun setActiveStreamUrl(url: String) {
        if (activeStreamUrl == url) return
        activeStreamUrl = url
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemStreamingStationBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = stations[position]
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val isObsidian = AudioSettingsRepository.isObsidianGold
        val isActive = item.streamUrl == activeStreamUrl

        holder.binding.tvStationName.text = item.name
        holder.binding.tvStationName.setTextColor(if (isActive) scheme.accent else scheme.text)
        holder.binding.tvStationSubtitle.text = item.subtitle
        holder.binding.tvStationSubtitle.setTextColor(scheme.muted)
        holder.binding.tvStationFormat.text = item.formatLabel
        FormatBadgeStyler.applyBadge(
            view = holder.binding.tvStationFormat,
            format = item.formatLabel,
            sampleRate = item.sampleRate,
            bitDepth = item.bitDepth,
            isDsd = item.formatLabel.contains("DSD", ignoreCase = true)
        )

        holder.binding.cardStationRoot.backgroundTintList = ColorStateList.valueOf(
            if (isActive && isObsidian) Color.parseColor("#24221B") else scheme.surface
        )

        val circleBg = if (isActive) scheme.accent else scheme.surface2
        val iconTint = if (isActive) scheme.onAccent else scheme.muted
        holder.binding.layoutStationIcon.backgroundTintList = ColorStateList.valueOf(circleBg)
        holder.binding.ivStationIcon.imageTintList = ColorStateList.valueOf(iconTint)

        holder.binding.btnStationAction.setImageResource(
            if (isActive) R.drawable.ic_pause_black else R.drawable.ic_play_black
        )
        holder.binding.btnStationAction.imageTintList = ColorStateList.valueOf(
            if (isActive) scheme.accent else scheme.text
        )

        holder.binding.cardStationRoot.setOnClickListener { onPlayClick(item) }
        holder.binding.btnStationAction.setOnClickListener { onPlayClick(item) }
        holder.binding.cardStationRoot.setOnLongClickListener {
            onLongClick?.invoke(item)
            onLongClick != null
        }
    }

    override fun getItemCount(): Int = stations.size
}

/**
 * Spotify-style horizontal square cover-art card adapter for Audius Trending tracks.
 */
class StreamingTrackCardAdapter(
    private var tracks: List<AudioTrack>,
    private val onTrackClick: (Int, AudioTrack) -> Unit,
    private val onTrackLongClick: ((Int, AudioTrack) -> Boolean)? = null
) : RecyclerView.Adapter<StreamingTrackCardAdapter.VH>() {

    class VH(val binding: ItemStreamingCardBinding) : RecyclerView.ViewHolder(binding.root)

    fun updateTracks(newList: List<AudioTrack>) {
        tracks = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemStreamingCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val track = tracks[position]
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val placeholder = AudioSettingsRepository.getDefaultCoverResId()

        holder.binding.tvStreamTileTitle.text = track.title
        holder.binding.tvStreamTileTitle.setTextColor(scheme.text)
        holder.binding.tvStreamTileArtist.text = track.artist
        holder.binding.tvStreamTileArtist.setTextColor(scheme.muted)

        val isLosslessTrack = FormatBadgeStyler.isLosslessFormat(track.format, track.isDsd)
        if (isLosslessTrack) {
            holder.binding.tvStreamTileBadge.visibility = View.VISIBLE
            holder.binding.tvStreamTileBadge.text = if (track.isDsd) "DSD" else track.format.uppercase()
            holder.binding.tvStreamTileBadge.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#99101012"))
            holder.binding.tvStreamTileBadge.setTextColor(Color.parseColor("#E8C574"))
        } else {
            holder.binding.tvStreamTileBadge.visibility = View.GONE
        }

        holder.binding.layoutStreamTilePlay.visibility = View.GONE
        holder.binding.cardStreamTileArt.setCardBackgroundColor(scheme.surface)

        if (track.albumArtUri != null) {
            Glide.with(holder.itemView.context)
                .load(track.albumArtUri)
                .override(240, 240)
                .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                .placeholder(placeholder)
                .error(placeholder)
                .into(holder.binding.ivStreamTileCover)
        } else {
            holder.binding.ivStreamTileCover.setImageResource(placeholder)
        }

        holder.binding.cardStreamTileRoot.setOnClickListener { onTrackClick(position, track) }
        holder.binding.cardStreamTileArt.setOnClickListener { onTrackClick(position, track) }
        holder.binding.cardStreamTileRoot.setOnLongClickListener {
            onTrackLongClick?.invoke(position, track) ?: false
        }
        holder.binding.cardStreamTileArt.setOnLongClickListener {
            onTrackLongClick?.invoke(position, track) ?: false
        }
    }

    override fun getItemCount(): Int = tracks.size
}

/**
 * Interactive picker adapter for adding online streaming tracks straight into the playback Queue.
 * Tap a row or its '+' button to enqueue without closing the sheet; long-press for Play Next.
 */
class StreamQueuePickerAdapter(
    private var tracks: List<AudioTrack>,
    private val onAddTrack: (AudioTrack) -> Unit,
    private val onPlayNext: ((AudioTrack) -> Unit)? = null
) : RecyclerView.Adapter<StreamQueuePickerAdapter.VH>() {

    private val addedKeys = HashSet<String>()

    class VH(val binding: com.hiresia.audioplayer.databinding.ItemTrackBinding) : RecyclerView.ViewHolder(binding.root)

    fun updateTracks(newList: List<AudioTrack>) {
        tracks = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = com.hiresia.audioplayer.databinding.ItemTrackBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val track = tracks[position]
        val context = holder.itemView.context
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val key = track.path
        val isAdded = addedKeys.contains(key)

        holder.binding.tvTrackTitle.text = track.title
        holder.binding.tvTrackTitle.setTextColor(if (isAdded) scheme.accent else scheme.text)
        holder.binding.tvTrackArtist.text = track.artist
        holder.binding.tvTrackArtist.setTextColor(scheme.muted)
        FormatBadgeStyler.applySourceBadge(holder.binding.tvSourceBadge, track)
        holder.binding.tvFormatBadge.text = FormatBadgeStyler.formatTrackBadgeLabel(track)
        FormatBadgeStyler.applyBadge(
            view = holder.binding.tvFormatBadge,
            format = track.format,
            sampleRate = track.sampleRate,
            bitDepth = track.bitDepth,
            isDsd = track.isDsd
        )

        val durSec = (track.durationMs / 1000L).toInt()
        holder.binding.tvTrackDuration.text = if (durSec > 0) {
            String.format(java.util.Locale.US, "%d:%02d", durSec / 60, durSec % 60)
        } else ""
        holder.binding.tvTrackDuration.setTextColor(scheme.muted)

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

        if (isAdded) {
            holder.binding.btnTrackMenu.setBackgroundResource(R.drawable.bg_circle_lime)
            holder.binding.btnTrackMenu.backgroundTintList = ColorStateList.valueOf(scheme.accent)
            holder.binding.btnTrackMenu.setImageResource(R.drawable.ic_check_small)
            holder.binding.btnTrackMenu.imageTintList = ColorStateList.valueOf(scheme.onAccent)
        } else {
            holder.binding.btnTrackMenu.setBackgroundResource(R.drawable.ripple_circle)
            holder.binding.btnTrackMenu.backgroundTintList = null
            holder.binding.btnTrackMenu.setImageResource(R.drawable.ic_add_small)
            holder.binding.btnTrackMenu.imageTintList = ColorStateList.valueOf(scheme.text)
        }

        val addAction = {
            addedKeys.add(key)
            onAddTrack(track)
            val pos = holder.adapterPosition
            if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
        }
        holder.itemView.setOnClickListener { addAction() }
        holder.binding.btnTrackMenu.setOnClickListener { addAction() }
        holder.itemView.setOnLongClickListener {
            if (onPlayNext != null) {
                addedKeys.add(key)
                onPlayNext.invoke(track)
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
                true
            } else false
        }
    }

    override fun getItemCount(): Int = tracks.size
}

/**
 * Spotify-style album card adapter for Internet Archive Lossless FLAC & OpenSubsonic Server albums.
 * Supports both horizontal carousel mode (fixed 142dp width) and 2-column grid mode (match_parent width).
 */
class StreamingAlbumAdapter(
    private var albums: List<StreamingAlbum>,
    private val isGridMode: Boolean = false,
    private val onAlbumClick: (StreamingAlbum) -> Unit
) : RecyclerView.Adapter<StreamingAlbumAdapter.VH>() {

    class VH(val binding: ItemStreamingCardBinding) : RecyclerView.ViewHolder(binding.root)

    fun updateAlbums(newList: List<StreamingAlbum>) {
        albums = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemStreamingCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        if (isGridMode) {
            val d = parent.context.resources.displayMetrics.density
            val lp = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = (6 * d).toInt()
                setMargins(m, 0, m, (14 * d).toInt())
            }
            binding.root.layoutParams = lp
            binding.cardStreamTileArt.layoutParams.height = (162 * d).toInt()
        }
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val album = albums[position]
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val placeholder = AudioSettingsRepository.getDefaultCoverResId()

        holder.binding.tvStreamTileTitle.text = album.title
        holder.binding.tvStreamTileTitle.setTextColor(scheme.text)
        holder.binding.tvStreamTileArtist.text = album.artist
        holder.binding.tvStreamTileArtist.setTextColor(scheme.muted)

        val showAlbumBadge = album.badge.contains("FLAC", true) ||
            album.badge.contains("HI-RES", true) ||
            album.badge.contains("DSD", true)
        if (showAlbumBadge) {
            holder.binding.tvStreamTileBadge.visibility = View.VISIBLE
            holder.binding.tvStreamTileBadge.text = album.badge
            holder.binding.tvStreamTileBadge.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#99101012"))
            holder.binding.tvStreamTileBadge.setTextColor(Color.parseColor("#E8C574"))
        } else {
            holder.binding.tvStreamTileBadge.visibility = View.GONE
        }

        holder.binding.layoutStreamTilePlay.visibility = View.GONE
        holder.binding.cardStreamTileArt.setCardBackgroundColor(scheme.surface)

        if (!album.coverUrl.isNullOrBlank()) {
            Glide.with(holder.itemView.context)
                .load(album.coverUrl)
                .override(240, 240)
                .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                .placeholder(placeholder)
                .error(placeholder)
                .into(holder.binding.ivStreamTileCover)
        } else {
            holder.binding.ivStreamTileCover.setImageResource(placeholder)
        }

        holder.binding.cardStreamTileRoot.setOnClickListener { onAlbumClick(album) }
        holder.binding.cardStreamTileArt.setOnClickListener { onAlbumClick(album) }
    }

    override fun getItemCount(): Int = albums.size
}

