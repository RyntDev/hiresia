package com.hiresia.audioplayer.ui

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.view.KeyEvent
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import com.hiresia.audioplayer.engine.LiveLyricsManager
import com.hiresia.audioplayer.repository.EffectiveVolumeType
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hiresia.audioplayer.R
import com.hiresia.audioplayer.database.HiresiaLibraryDatabase
import com.hiresia.audioplayer.databinding.ActivityMainBinding
import com.hiresia.audioplayer.databinding.BottomSheetAddQueueBinding
import com.hiresia.audioplayer.databinding.BottomSheetAddStreamQueueBinding
import com.hiresia.audioplayer.databinding.DialogLibraryFoldersBinding
import com.hiresia.audioplayer.databinding.DialogQuickTracksBinding
import com.hiresia.audioplayer.databinding.DialogScanLoadingBinding
import com.hiresia.audioplayer.engine.AudioPlayerController
import com.hiresia.audioplayer.engine.PlaybackState
import com.hiresia.audioplayer.engine.QueueManager
import com.hiresia.audioplayer.engine.RepeatMode
import com.hiresia.audioplayer.model.Album
import com.hiresia.audioplayer.model.Artist
import com.hiresia.audioplayer.model.AudioTrack
import com.hiresia.audioplayer.model.FolderItem
import com.hiresia.audioplayer.model.QueueGroup
import com.hiresia.audioplayer.model.QueueGroupType
import com.hiresia.audioplayer.model.UserPlaylist
import com.hiresia.audioplayer.repository.AppLanguageManager
import com.hiresia.audioplayer.repository.AppLanguageManager.tr
import com.hiresia.audioplayer.repository.AudioSettingsRepository
import com.hiresia.audioplayer.repository.FolderSortOrder
import com.hiresia.audioplayer.repository.MediaRepository
import com.hiresia.audioplayer.repository.StoragePathUtils
import com.hiresia.audioplayer.ui.QueueGroupAdapter
import com.hiresia.audioplayer.usb.UsbAudioDeviceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val streamBinding get() = binding.streamingTab
    private val albumBinding get() = binding.streamAlbumDetail
    private lateinit var trackAdapter: TrackAdapter
    private lateinit var searchAdapter: TrackAdapter
    private lateinit var albumAdapter: AlbumAdapter
    private lateinit var artistAdapter: ArtistAdapter
    private lateinit var folderAdapter: FolderAdapter
    private lateinit var playlistAdapter: PlaylistAdapter
    private lateinit var playlistTrackAdapter: TrackAdapter
    private lateinit var queueGroupAdapter: QueueGroupAdapter
    private lateinit var likedAdapter: LikedTrackAdapter
    private lateinit var recentTrackAdapter: RecentTrackAdapter
    private lateinit var homeRecentCarouselAdapter: HomeRecentCarouselAdapter
    private lateinit var homeAlbumCarouselAdapter: HomeAlbumCarouselAdapter
    private lateinit var homeArtistCarouselAdapter: HomeArtistCarouselAdapter
    private lateinit var liveLyricsAdapter: LiveLyricsAdapter
    private lateinit var streamingStationAdapter: StreamingStationAdapter
    private lateinit var serverTrackAdapter: TrackAdapter
    private lateinit var serverAlbumAdapter: StreamingAlbumAdapter
    private lateinit var exploreYtAdapter: StreamingTrackCardAdapter
    private lateinit var exploreSaavnAdapter: StreamingTrackCardAdapter
    private lateinit var exploreAudiusAdapter: StreamingTrackCardAdapter
    private lateinit var exploreFlacAlbumAdapter: StreamingAlbumAdapter
    private lateinit var exploreRadioAdapter: StreamingStationAdapter
    private lateinit var ytMusicTrackAdapter: TrackAdapter
    private lateinit var flacArchiveGridAdapter: StreamingAlbumAdapter
    private lateinit var audiusTrackAdapter: TrackAdapter
    private lateinit var streamSearchAlbumAdapter: StreamingAlbumAdapter
    private lateinit var streamSearchTrackAdapter: TrackAdapter
    private lateinit var streamSearchRadioAdapter: StreamingStationAdapter
    private lateinit var streamAlbumTrackAdapter: TrackAdapter
    private var currentLyricsTrackId: Long? = null
    private val selectedNewPlaylistTracks = mutableListOf<AudioTrack>()
    private var currentOpenedPlaylist: UserPlaylist? = null
    private var currentOpenedCollectionTitle: String? = null
    private var currentOpenedStreamAlbum: com.hiresia.audioplayer.streaming.StreamingAlbum? = null
    private var currentStreamAlbumTracks = listOf<AudioTrack>()
    private var heroAutoSlideJob: kotlinx.coroutines.Job? = null
    private var streamSearchDebounceJob: kotlinx.coroutines.Job? = null

    private var isUserTrackingSeekBar = false
    private var allTracks = listOf<AudioTrack>()
    private var currentHeroTrack: AudioTrack? = null

    private var displayedTrackId: Long = -1L
    private var displayedTrackMetaKey: String = ""
    private var displayedFormatKey: String = ""
    private var displayedLiked: Boolean? = null
    private var displayedIsPlaying: Boolean? = null
    private var displayedRepeatMode: RepeatMode? = null
    private var displayedOutputDevice: String? = null
    private var displayedSignalBadge: String? = null
    private var displayedPositionSec: Long = -1L
    private var lastAppliedPaletteIndex: Int = -1
    private var lastAppliedThemeMode: Int = -1
    private var lastAppliedLanguage: String = ""
    private var nowPlayingTopBarColor: Int? = null
    private var nowPlayingBottomBarColor: Int? = null

    enum class StreamingSubTab {
        EXPLORE, FLAC_ARCHIVE, RADIO, SERVER, CUSTOM
    }
    private var currentStreamingSubTab = StreamingSubTab.EXPLORE
    private var currentServerTracks = listOf<AudioTrack>()
    private var currentRadioStations = listOf<com.hiresia.audioplayer.streaming.StreamingStation>()
    private var explorePopularTracks = listOf<AudioTrack>()
    private var exploreFlacAlbums = listOf<com.hiresia.audioplayer.streaming.StreamingAlbum>()
    private var flacArchiveAlbums = listOf<com.hiresia.audioplayer.streaming.StreamingAlbum>()
    private var streamSearchTracks = listOf<AudioTrack>()
    private var selectedRadioCategory = "Hi-Res FLAC"
    private var selectedFlacTopic = "Netlabels"
    private var isExploreLoaded = false

    enum class LibraryTab {
        LAGU, ALBUM, ARTIS, FOLDER
    }

    enum class MainNavTab {
        BERANDA, STREAM, ANTREAN, CARI, PUSTAKA
    }

    private var currentNavTab = MainNavTab.BERANDA
    private var currentLibraryTab = LibraryTab.LAGU
    private var currentFolderPath = "ROOT"
    private val folderBackStack = ArrayDeque<String>()
    private var currentFolderSortOrder = FolderSortOrder.NAME_ASC

    private val pickPlaylistCoverLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null && currentOpenedPlaylist != null) {
            val pl = currentOpenedPlaylist!!
            val db = HiresiaLibraryDatabase.getInstance(this)
            db.updatePlaylistCover(pl.id, uri.toString())
            currentOpenedPlaylist = db.getPlaylistById(pl.id)
            currentOpenedPlaylist?.let { refreshPlaylistDetailUi(it) }
            loadPlaylists()
            Toast.makeText(this, "Sampul playlist berhasil diperbarui", Toast.LENGTH_SHORT).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions.entries.all { it.value }
        if (granted) {
            loadMediaLibrary()
        } else {
            Toast.makeText(this, "Izin penyimpanan dibutuhkan untuk membaca file audio", Toast.LENGTH_LONG).show()
            loadMediaLibrary()
        }
    }

    private val openAudioFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            importAudioFolder(treeUri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AudioSettingsRepository.init(this)
        AudioSettingsRepository.applyThemeMode()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        AudioPlayerController.init(this)

        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        binding.layoutMiniPlayer.visibility = View.GONE

        setupBottomNavigation()
        setupAdapters()
        setupHomeInteractions()
        setupStreamingScreen()
        setupQueueInteractions()
        setupLibraryTabs()
        setupSearch()
        setupNowPlayingSheet()
        setupMiniPlayer()
        setupFolderControls()
        observePlaybackState()
        observeUsbDac()
        observeVolume()
        setupBackNavigation()

        checkPermissionsAndLoad()
        handleUsbIntent(intent)
        handleIncomingAudioIntent(intent)
        binding.root.post { maybeShowFirstLaunchAboutPopup() }
    }

    private fun maybeShowFirstLaunchAboutPopup() {
        if (isFinishing || isDestroyed) return
        val versionName = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
        if (AudioSettingsRepository.lastSeenWelcomeVersion == versionName) return
        AudioSettingsRepository.lastSeenWelcomeVersion = versionName

        val title = tr(
            "Selamat Datang di Hiresia v$versionName",
            "Welcome to Hiresia v$versionName"
        )
        val message = tr(
            "Mesin Audio Native Hi-Res Bit-Perfect\n" +
                "Dikembangkan oleh RyntDev · Lisensi MIT\n\n" +
                "• Direct USB DAC (UAC1/UAC2), DSD & DoP 1.1\n" +
                "• 64-Bit Parametric EQ, Crossfeed & ReplayGain\n" +
                "• 100% gratis, offline, dan bebas iklan\n\n" +
                "Suka dengan Hiresia? Anda bisa mendukung pengembangan aplikasi ini kapan saja!",
            "Bit-Perfect Native Hi-Res Audio Engine\n" +
                "Developed by RyntDev · MIT License\n\n" +
                "• Direct USB DAC (UAC1/UAC2), DSD & DoP 1.1\n" +
                "• 64-Bit Parametric EQ, Crossfeed & ReplayGain\n" +
                "• 100% free, offline, and ad-free\n\n" +
                "Enjoying Hiresia? You can support ongoing development anytime!"
        )

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(tr("Pindai Folder", "Scan Folder")) { _, _ ->
                try {
                    openAudioFolderLauncher.launch(null)
                } catch (_: Exception) {}
            }
            .setNeutralButton(tr("Dukung Pengembang 😄", "Support Developer 😄")) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://sociabuzz.com/rynodev/tribe")))
                } catch (_: Exception) {}
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        UsbAudioDeviceManager.setCurrentActivity(this)
        if (UsbAudioDeviceManager.connectedDac.value == null) {
            UsbAudioDeviceManager.scanForAudioDevices()
        }
        val curPalette = AudioSettingsRepository.paletteIndex
        val curTheme = AudioSettingsRepository.themeMode
        val curLang = AudioSettingsRepository.appLanguage
        if (lastAppliedPaletteIndex != curPalette ||
            lastAppliedThemeMode != curTheme ||
            lastAppliedLanguage != curLang
        ) {
            lastAppliedPaletteIndex = curPalette
            lastAppliedThemeMode = curTheme
            lastAppliedLanguage = curLang
            applyDynamicThemeAndAccent()
        } else {
            syncSystemBarColors()
            updateNowPlayingEqUi()
        }
        startHeroAutoSlideTimer()
    }

    override fun onPause() {
        super.onPause()
        heroAutoSlideJob?.cancel()
        UsbAudioDeviceManager.setCurrentActivity(null)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
        handleIncomingAudioIntent(intent)
    }

    /* -------------------------------------------------------------
    * Bottom Navigation (Beranda | Antrean | Cari | Pustaka)
    * ------------------------------------------------------------- */
    private fun setupBottomNavigation() {
        binding.btnNavBeranda.setOnClickListener { switchNavTab(MainNavTab.BERANDA) }
        binding.btnNavStream.setOnClickListener { switchNavTab(MainNavTab.STREAM) }
        binding.btnNavAntrean.setOnClickListener { switchNavTab(MainNavTab.ANTREAN) }
        binding.btnNavCari.setOnClickListener { switchNavTab(MainNavTab.CARI) }
        binding.btnNavPustaka.setOnClickListener { switchNavTab(MainNavTab.PUSTAKA) }
        switchNavTab(MainNavTab.BERANDA, animate = false)
    }

    private fun switchNavTab(tab: MainNavTab, animate: Boolean = true) {
        val targetView = when {
            tab == MainNavTab.BERANDA && (currentOpenedPlaylist != null || currentOpenedCollectionTitle != null) -> binding.viewPlaylistDetail
            tab == MainNavTab.BERANDA -> binding.viewHome
            tab == MainNavTab.STREAM && currentOpenedStreamAlbum != null -> albumBinding.root
            tab == MainNavTab.STREAM -> streamBinding.root
            tab == MainNavTab.ANTREAN -> binding.viewQueue
            tab == MainNavTab.CARI -> binding.viewSearch
            tab == MainNavTab.PUSTAKA -> binding.viewLibrary
            else -> binding.viewHome
        }
        if (animate && tab == currentNavTab && targetView.visibility == View.VISIBLE) {
            return
        }
        currentNavTab = tab

        val allPages = listOf(
            binding.viewHome,
            binding.viewPlaylistDetail,
            binding.viewQueue,
            binding.viewSearch,
            binding.viewLibrary,
            binding.viewDisukai,
            binding.viewTerakhir,
            binding.viewNewPlaylist,
            streamBinding.root,
            albumBinding.root
        )

        for (v in allPages) {
            v.animate().cancel()
            if (v == targetView) {
                if (v.visibility != View.VISIBLE) {
                    if (animate) {
                        v.alpha = 0f
                        v.translationY = 14f
                        v.visibility = View.VISIBLE
                        v.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(150)
                            .setInterpolator(android.view.animation.DecelerateInterpolator())
                            .start()
                    } else {
                        v.visibility = View.VISIBLE
                        v.alpha = 1f
                        v.translationY = 0f
                    }
                } else {
                    v.alpha = 1f
                    v.translationY = 0f
                }
            } else {
                v.visibility = View.GONE
                v.alpha = 1f
                v.translationY = 0f
            }
        }

        // Hide mini player on Antrean tab to match PDF design Page 4 & 5, or if no track loaded
        if (tab == MainNavTab.ANTREAN || AudioPlayerController.playbackState.value.currentTrack == null) {
            binding.layoutMiniPlayer.visibility = View.GONE
        } else {
            binding.layoutMiniPlayer.visibility = View.VISIBLE
        }

        // Slim Docked Bottom Navigation styling (Zero floating pills, stable 5-tab grid)
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val isObsidian = AudioSettingsRepository.isObsidianGold
        val navBarBg = if (isObsidian) android.graphics.Color.parseColor("#121213") else scheme.page
        val activeFg = scheme.accent
        val inactiveFg = if (isObsidian) android.graphics.Color.parseColor("#7D7D82") else scheme.muted

        binding.layoutBottomNavigation.backgroundTintList = ColorStateList.valueOf(navBarBg)

        fun styleNavTab(
            icon: ImageView,
            label: TextView,
            isSelected: Boolean
        ) {
            val fg = if (isSelected) activeFg else inactiveFg
            icon.setColorFilter(fg)
            icon.imageTintList = ColorStateList.valueOf(fg)
            label.setTextColor(fg)
            label.visibility = View.VISIBLE
            label.typeface = if (isSelected) {
                android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.NORMAL)
            } else {
                android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            }
        }

        styleNavTab(binding.ivNavBeranda, binding.tvNavBeranda, tab == MainNavTab.BERANDA)
        styleNavTab(binding.ivNavStream, binding.tvNavStream, tab == MainNavTab.STREAM)
        styleNavTab(binding.ivNavAntrean, binding.tvNavAntrean, tab == MainNavTab.ANTREAN)
        styleNavTab(binding.ivNavCari, binding.tvNavCari, tab == MainNavTab.CARI)
        styleNavTab(binding.ivNavPustaka, binding.tvNavPustaka, tab == MainNavTab.PUSTAKA)

        if (tab == MainNavTab.BERANDA && currentOpenedPlaylist == null) {
            binding.viewHome.post { binding.viewHome.scrollTo(0, 0) }
        } else if (tab == MainNavTab.STREAM) {
            ensureExploreLoaded()
        } else if (tab == MainNavTab.ANTREAN) {
            refreshQueueView()
        } else if (tab == MainNavTab.PUSTAKA) {
            refreshLibraryView()
        }
    }

    private fun applyDynamicThemeAndAccent() {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val accent = scheme.accent
        val csl = android.content.res.ColorStateList.valueOf(accent)

        // Background and window bars matching active palette (or album edges when Now Playing is visible)
        if (AudioSettingsRepository.isObsidianGold) {
            binding.root.setBackgroundResource(R.drawable.bg_obsidian_ambient)
        } else {
            binding.root.setBackgroundColor(scheme.page)
        }
        syncSystemBarColors()
        binding.layoutNowPlayingSheet.setBackgroundColor(scheme.page)

        val surf2Csl = ColorStateList.valueOf(scheme.surface2)
        val textCsl = ColorStateList.valueOf(scheme.text)
        val onAccentCsl = ColorStateList.valueOf(scheme.onAccent)

        binding.btnTambahPlaylistEmpty.backgroundTintList = csl
        binding.btnTambahPlaylistEmpty.setTextColor(scheme.onAccent)
        binding.btnTambahPlaylistGrid.backgroundTintList = csl
        binding.btnTambahPlaylistGrid.setTextColor(scheme.onAccent)
        binding.btnBottomAddQueue.backgroundTintList = csl
        binding.btnBottomAddQueue.setTextColor(scheme.onAccent)
        binding.layoutQueueBottomActions.setBackgroundColor(
            if (AudioSettingsRepository.isObsidianGold) android.graphics.Color.TRANSPARENT else scheme.page
        )
        binding.layoutMiniPlayer.backgroundTintList = ColorStateList.valueOf(
            if (AudioSettingsRepository.isObsidianGold) android.graphics.Color.parseColor("#202023") else scheme.surface
        )
        binding.btnMiniPlayPause.backgroundTintList = null
        binding.btnMiniPlayPause.imageTintList = textCsl
        val npPrimaryFg = ColorStateList.valueOf(scheme.text)
        val npPlayIconFg = ColorStateList.valueOf(scheme.page)
        val npTrackBg = ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(scheme.text, 56))
        binding.btnNowPlayingPlayPause.backgroundTintList = npPrimaryFg
        binding.btnNowPlayingPlayPause.imageTintList = npPlayIconFg
        binding.btnNowPlayingPrev.imageTintList = npPrimaryFg
        binding.btnNowPlayingNext.imageTintList = npPrimaryFg
        binding.sbNowPlaying.progressTintList = npPrimaryFg
        binding.sbNowPlaying.thumbTintList = npPrimaryFg
        binding.sbNowPlaying.progressBackgroundTintList = npTrackBg
        binding.tvLyricsBadge.setTextColor(accent)
        binding.layoutBitPerfectBadge.backgroundTintList = null

        // Tint screen buttons & compound icons uniformly
        binding.btnDisukaiPlay.backgroundTintList = csl
        binding.btnDisukaiPlay.setTextColor(scheme.onAccent)
        TextViewCompat.setCompoundDrawableTintList(binding.btnDisukaiPlay, onAccentCsl)
        binding.btnCreatePlaylistConfirm.backgroundTintList = csl
        binding.btnCreatePlaylistConfirm.setTextColor(scheme.onAccent)
        binding.btnPlaylistPlay.backgroundTintList = csl
        binding.btnPlaylistPlay.setTextColor(scheme.onAccent)
        TextViewCompat.setCompoundDrawableTintList(binding.btnPlaylistPlay, onAccentCsl)
        binding.btnPlaylistShuffle.backgroundTintList = surf2Csl
        binding.btnPlaylistShuffle.setTextColor(scheme.text)
        TextViewCompat.setCompoundDrawableTintList(binding.btnPlaylistShuffle, textCsl)
        binding.btnPlaylistAddTracks.backgroundTintList = surf2Csl
        binding.btnPlaylistAddTracks.setTextColor(scheme.text)
        TextViewCompat.setCompoundDrawableTintList(binding.btnPlaylistAddTracks, textCsl)
        binding.btnDisukaiAddQueue.backgroundTintList = surf2Csl
        binding.btnDisukaiAddQueue.setTextColor(scheme.text)
        TextViewCompat.setCompoundDrawableTintList(binding.btnDisukaiAddQueue, textCsl)
        binding.btnFolderUp.imageTintList = csl
        binding.tvFolderBackLabel.setTextColor(accent)
        binding.tvFolderCurrentName.setTextColor(scheme.muted)
        val mutedCsl = ColorStateList.valueOf(scheme.muted)
        binding.ivNowPlayingVolumeIcon.imageTintList = mutedCsl
        binding.tvNowPlayingVolumeLabel.setTextColor(scheme.muted)
        binding.ivNowPlayingQueueIcon.imageTintList = mutedCsl
        binding.tvNowPlayingQueueText.setTextColor(scheme.muted)
        binding.layoutAudioTelemetryPill.backgroundTintList = null
        binding.btnNowPlayingVolumeRow.backgroundTintList = null
        binding.btnNowPlayingEq.backgroundTintList = null
        binding.btnNowPlayingQueue.backgroundTintList = null
        updateNowPlayingEqUi()
        updateNowPlayingHeartUi(displayedLiked == true)
        updateNowPlayingSignalStyle(AudioPlayerController.playbackState.value)

        // Apply selected language (Bahasa Indonesia / English) to all UI elements
        updateHomeGreeting()
        if (allTracks.isNotEmpty()) {
            val totalMs = allTracks.sumOf { it.durationMs }
            val hours = totalMs / (1000 * 60 * 60)
            binding.tvLibraryStats.text = AppLanguageManager.formatSongsHours(allTracks.size, hours)
        }
        binding.tvPlaylistDetailStats.text = AppLanguageManager.translateString(binding.tvPlaylistDetailStats.text.toString())
        binding.tvDisukaiCount.text = AppLanguageManager.translateString(binding.tvDisukaiCount.text.toString())
        binding.tvNewPlaylistTracksSubtitle.text = AppLanguageManager.translateString(binding.tvNewPlaylistTracksSubtitle.text.toString())
        binding.tvNowPlayingSubHeader.text = tr("Sedang diputar dari", "Playing from")
        binding.tvNowPlayingPlaylistOrigin.text = AppLanguageManager.translateString(binding.tvNowPlayingPlaylistOrigin.text.toString())
        AppLanguageManager.applyLanguageToViewTree(binding.root)

        // Tint library top controls
        binding.btnTambahFolderPill.backgroundTintList = csl
        binding.ivTambahFolderIcon.imageTintList = ColorStateList.valueOf(scheme.onAccent)
        binding.tvTambahFolderText.setTextColor(scheme.onAccent)
        binding.btnLibrarySettings.imageTintList = ColorStateList.valueOf(scheme.text)

        // Tint Beranda (Home) Hero Mix, Lagu Disukai Banner, Sections, Queue & Carousels
        val isObsidian = AudioSettingsRepository.isObsidianGold
        val isAegean = AudioSettingsRepository.paletteIndex == AudioSettingsRepository.PALETTE_C_AEGEAN
        val heroBg = when {
            isObsidian -> android.graphics.Color.parseColor("#22201B")
            isAegean -> android.graphics.Color.parseColor("#14263B")
            else -> android.graphics.Color.parseColor("#1A3222")
        }
        val heroHighlight = when {
            isObsidian -> android.graphics.Color.parseColor("#F3EAC3")
            isAegean -> android.graphics.Color.parseColor("#82C4FF")
            else -> android.graphics.Color.parseColor("#C8EE6B")
        }
        val heroHighlightFg = when {
            isObsidian -> android.graphics.Color.parseColor("#14130F")
            isAegean -> android.graphics.Color.parseColor("#102033")
            else -> android.graphics.Color.parseColor("#142318")
        }
        val heroSubCircle = when {
            isObsidian -> android.graphics.Color.parseColor("#35322A")
            isAegean -> android.graphics.Color.parseColor("#233E5C")
            else -> android.graphics.Color.parseColor("#2D4A35")
        }

        binding.tvHomeGreeting.setTextColor(scheme.muted)
        binding.tvHeaderPlaylist.setTextColor(scheme.text)
        binding.layoutHomeSettingsCircle.backgroundTintList = ColorStateList.valueOf(if (isObsidian) scheme.surface2 else scheme.surface)
        binding.btnHomeSettings.setColorFilter(scheme.text)
        binding.btnHomeSettings.imageTintList = ColorStateList.valueOf(scheme.text)

        binding.cardHomeHeroMix.setCardBackgroundColor(heroBg)
        binding.viewHeroMixScrim.setBackgroundResource(R.drawable.bg_hero_cover_edge_vignette)
        binding.btnHeroMixPlay.backgroundTintList = ColorStateList.valueOf(heroHighlight)
        binding.ivHeroMixPlayIcon.imageTintList = ColorStateList.valueOf(heroHighlightFg)
        binding.tvHeroMixPlayText.setTextColor(heroHighlightFg)
        binding.btnHeroMixShuffle.backgroundTintList = ColorStateList.valueOf(heroSubCircle)
        binding.ivHeroMixShuffleIcon.imageTintList = ColorStateList.valueOf(
            if (isObsidian) android.graphics.Color.parseColor("#F3EAC3") else android.graphics.Color.parseColor("#F6F7E8")
        )
        bindHeroMixTrackUi(currentHeroTrack, animateDirection = 0)

        // Compact Quick Tiles (Unified Obsidian Gold / Light tonal surface — zero clashing coral banners)
        val tileSurface = if (isObsidian) android.graphics.Color.parseColor("#1E1E20") else scheme.surface
        val tileIconBg = if (isObsidian) android.graphics.Color.parseColor("#282722") else scheme.surface2
        val tileAccentIcon = if (isObsidian) android.graphics.Color.parseColor("#E8C574") else scheme.accent

        binding.cardQuickDisukai.backgroundTintList = ColorStateList.valueOf(tileSurface)
        binding.layoutQuickDisukaiIcon.backgroundTintList = ColorStateList.valueOf(tileIconBg)
        binding.ivQuickDisukaiIcon.setColorFilter(tileAccentIcon)
        binding.ivQuickDisukaiIcon.imageTintList = ColorStateList.valueOf(tileAccentIcon)
        binding.tvQuickDisukaiTitle.setTextColor(scheme.text)
        binding.tvQuickDisukaiSub.setTextColor(scheme.muted)

        // Queue "Now Playing" card styling (Subtle tonal warm dark surface, zero blinding solid block)
        val queueNowPlayingBg = if (isObsidian) android.graphics.Color.parseColor("#23221D") else scheme.surface
        binding.cardNowPlayingQueue.backgroundTintList = ColorStateList.valueOf(queueNowPlayingBg)
        binding.tvQueueNowPlayingTitle.setTextColor(scheme.accent)
        binding.tvQueueNowPlayingSubtitle.setTextColor(scheme.muted)
        binding.ivQueueNowPlayingDot.imageTintList = ColorStateList.valueOf(scheme.accent)
        binding.btnHeaderAddQueue.imageTintList = ColorStateList.valueOf(scheme.text)
        binding.tvHeaderNowPlayingQueue.setTextColor(scheme.muted)
        binding.tvHeaderNextQueue.setTextColor(scheme.muted)

        // Section Titles & quiet "Lihat semua" / "+ Baru"
        val seeAllColor = scheme.muted
        binding.tvHomeSectionTerakhir.setTextColor(scheme.text)
        binding.tvSeeAllTerakhir.setTextColor(seeAllColor)
        binding.tvHomeSectionAlbum.setTextColor(scheme.text)
        binding.tvSeeAllAlbum.setTextColor(seeAllColor)
        binding.tvHomeSectionArtis.setTextColor(scheme.text)
        binding.tvSeeAllArtis.setTextColor(seeAllColor)
        binding.tvHomeSectionPlaylist.setTextColor(scheme.text)
        binding.btnHomeNewPlaylist.backgroundTintList = null
        binding.btnHomeNewPlaylist.setTextColor(scheme.accent)
        binding.layoutPlaylistEmpty.backgroundTintList = ColorStateList.valueOf(tileSurface)
        binding.layoutEmptyPlaylistPlusCircle.backgroundTintList = ColorStateList.valueOf(tileIconBg)
        binding.ivEmptyPlaylistPlus.imageTintList = ColorStateList.valueOf(scheme.muted)
        binding.tvEmptyPlaylistTitle.setTextColor(scheme.muted)
        binding.tvEmptyPlaylistSub.setTextColor(scheme.muted)

        // Stream Quick Tile on Home (Cohesive partner to Liked Songs tile)
        binding.cardQuickStreaming.backgroundTintList = ColorStateList.valueOf(tileSurface)
        binding.layoutQuickStreamingIcon.backgroundTintList = ColorStateList.valueOf(tileIconBg)
        binding.ivQuickStreamingIcon.imageTintList = ColorStateList.valueOf(tileAccentIcon)
        binding.tvQuickStreamingTitle.setTextColor(scheme.text)
        binding.tvQuickStreamingSub.visibility = View.VISIBLE
        binding.tvQuickStreamingSub.setTextColor(scheme.muted)

        // Streaming screen styling
        streamBinding.tvStreamingHeaderTitle.setTextColor(scheme.text)
        streamBinding.tvStreamingHeaderSub.visibility = View.GONE
        FormatBadgeStyler.applyBadge(
            view = albumBinding.tvStreamAlbumBadge,
            format = "FLAC",
            sampleRate = 96000,
            bitDepth = 24
        )
        streamBinding.btnBackStreaming.imageTintList = ColorStateList.valueOf(scheme.text)
        streamBinding.btnStreamingAddAction.imageTintList = ColorStateList.valueOf(scheme.text)
        streamBinding.cardServerStatus.backgroundTintList = ColorStateList.valueOf(scheme.surface)
        streamBinding.tvServerStatusTitle.setTextColor(scheme.text)
        streamBinding.tvServerStatusSub.setTextColor(scheme.muted)
        streamBinding.btnConfigureServer.backgroundTintList = csl
        streamBinding.btnConfigureServer.setTextColor(scheme.onAccent)
        streamBinding.btnAddCustomStreamUrl.backgroundTintList = csl
        streamBinding.btnAddCustomStreamUrl.setTextColor(scheme.onAccent)
        streamBinding.btnServerRandom.backgroundTintList = surf2Csl
        streamBinding.btnServerRandom.setTextColor(scheme.text)
        streamBinding.btnServerSearchGo.imageTintList = csl
        streamBinding.btnStreamSearchGo.imageTintList = csl
        streamBinding.tvCustomStreamHint.setTextColor(scheme.muted)
        streamBinding.tvServerEmptyHint.setTextColor(scheme.muted)
        streamBinding.tvExploreYtTitle.setTextColor(scheme.text)
        streamBinding.btnExploreSeeAllYt.setTextColor(seeAllColor)
        streamBinding.tvExploreSaavnTitle.setTextColor(scheme.text)
        streamBinding.btnExploreSeeAllSaavn.setTextColor(seeAllColor)
        streamBinding.tvExploreAudiusTitle.setTextColor(scheme.text)
        streamBinding.tvExploreFlacTitle.setTextColor(scheme.text)
        streamBinding.tvExploreRadioTitle.setTextColor(scheme.text)
        streamBinding.btnExploreSeeAllAudius.setTextColor(seeAllColor)
        streamBinding.btnExploreSeeAllFlac.setTextColor(seeAllColor)
        streamBinding.btnExploreSeeAllRadio.setTextColor(seeAllColor)
        streamBinding.tvSearchFlacAlbumsHeader.setTextColor(scheme.text)
        streamBinding.tvSearchTracksHeader.setTextColor(scheme.text)
        streamBinding.tvSearchRadiosHeader.setTextColor(scheme.text)
        albumBinding.tvStreamAlbumTitle.setTextColor(scheme.text)
        albumBinding.tvStreamAlbumArtist.setTextColor(scheme.muted)
        albumBinding.tvStreamAlbumStats.setTextColor(accent)
        albumBinding.btnStreamAlbumPlay.backgroundTintList = csl
        albumBinding.btnStreamAlbumPlay.setTextColor(scheme.onAccent)
        TextViewCompat.setCompoundDrawableTintList(albumBinding.btnStreamAlbumPlay, onAccentCsl)
        albumBinding.btnStreamAlbumShuffle.backgroundTintList = surf2Csl
        albumBinding.btnStreamAlbumShuffle.setTextColor(scheme.text)
        TextViewCompat.setCompoundDrawableTintList(albumBinding.btnStreamAlbumShuffle, textCsl)

        // Subpage backgrounds matching active palette
        if (isObsidian) {
            binding.viewPlaylistDetail.setBackgroundResource(R.drawable.bg_obsidian_ambient)
            binding.viewDisukai.setBackgroundResource(R.drawable.bg_obsidian_ambient)
            binding.viewTerakhir.setBackgroundResource(R.drawable.bg_obsidian_ambient)
            binding.viewNewPlaylist.setBackgroundResource(R.drawable.bg_obsidian_ambient)
            streamBinding.root.setBackgroundResource(R.drawable.bg_obsidian_ambient)
            albumBinding.root.setBackgroundResource(R.drawable.bg_obsidian_ambient)
        } else {
            binding.viewPlaylistDetail.setBackgroundColor(scheme.page)
            binding.viewDisukai.setBackgroundColor(scheme.page)
            binding.viewTerakhir.setBackgroundColor(scheme.page)
            binding.viewNewPlaylist.setBackgroundColor(scheme.page)
            streamBinding.root.setBackgroundColor(scheme.page)
            albumBinding.root.setBackgroundColor(scheme.page)
        }

        val currentTrack = AudioPlayerController.playbackState.value.currentTrack
        val placeholder = AudioSettingsRepository.getDefaultCoverResId()
        if (currentTrack == null || currentTrack.albumArtUri == null) {
            binding.ivNowPlayingCover.setImageResource(placeholder)
            binding.ivMiniCoverArt.setImageResource(placeholder)
            binding.ivQueueNowPlayingThumb.setImageResource(placeholder)
            applyNowPlayingBackdrop(null)
        }
        binding.ivNewPlaylistCover.setImageResource(placeholder)
        currentOpenedPlaylist?.let { refreshPlaylistDetailUi(it) }

        updateNowPlayingRepeatUi(AudioPlayerController.playbackState.value.repeatMode)
        if (::liveLyricsAdapter.isInitialized) {
            liveLyricsAdapter.notifyDataSetChanged()
        }
        if (::homeRecentCarouselAdapter.isInitialized) {
            homeRecentCarouselAdapter.notifyDataSetChanged()
            homeAlbumCarouselAdapter.notifyDataSetChanged()
            homeArtistCarouselAdapter.notifyDataSetChanged()
        }

        switchNavTab(currentNavTab, animate = false)
        selectLibraryTab(currentLibraryTab)
        if (::streamingStationAdapter.isInitialized) {
            selectStreamingSubTab(currentStreamingSubTab)
            rebuildStreamingSubChips()
            streamingStationAdapter.notifyDataSetChanged()
            exploreRadioAdapter.notifyDataSetChanged()
            exploreAudiusAdapter.notifyDataSetChanged()
            exploreFlacAlbumAdapter.notifyDataSetChanged()
            flacArchiveGridAdapter.notifyDataSetChanged()
            audiusTrackAdapter.notifyDataSetChanged()
            serverTrackAdapter.notifyDataSetChanged()
            serverAlbumAdapter.notifyDataSetChanged()
            streamSearchAlbumAdapter.notifyDataSetChanged()
            streamSearchTrackAdapter.notifyDataSetChanged()
            streamSearchRadioAdapter.notifyDataSetChanged()
            streamAlbumTrackAdapter.notifyDataSetChanged()
        }

        trackAdapter.notifyDataSetChanged()
        playlistTrackAdapter.notifyDataSetChanged()
        searchAdapter.notifyDataSetChanged()
        playlistAdapter.notifyDataSetChanged()
        likedAdapter.notifyDataSetChanged()
        recentTrackAdapter.notifyDataSetChanged()
        albumAdapter.notifyDataSetChanged()
        artistAdapter.notifyDataSetChanged()
    }

    /* -------------------------------------------------------------
     * Home Screen (Page 1) 2x2 Grid & Playlists
     * ------------------------------------------------------------- */
    private fun setupHomeInteractions() {
        updateHomeGreeting()

        binding.btnHomeSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Hero Vinyl Mix Card: Swipe Left/Right for Random Track + Play & Shuffle
        var touchDownX = 0f
        var touchDownY = 0f
        binding.cardHomeHeroMix.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    touchDownX = ev.x
                    touchDownY = ev.y
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = kotlin.math.abs(ev.x - touchDownX)
                    val dy = kotlin.math.abs(ev.y - touchDownY)
                    if (dy > dx && dy > 24f) {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = ev.x - touchDownX
                    val dy = ev.y - touchDownY
                    if (kotlin.math.abs(dx) > 55f && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                        val dir = if (dx < 0f) 1 else -1
                        pickAndShowRandomHeroTrack(animateDirection = dir)
                        startHeroAutoSlideTimer()
                    } else if (kotlin.math.abs(dx) < 18f && kotlin.math.abs(dy) < 18f) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }

        binding.btnHeroMixPlay.setOnClickListener {
            val featured = currentHeroTrack ?: allTracks.randomOrNull()
            if (featured != null) {
                val others = allTracks.filter { it.id != featured.id }.shuffled()
                val queue = ArrayList<AudioTrack>(others.size + 1).apply {
                    add(featured)
                    addAll(others)
                }
                AudioPlayerController.setPlaylist(queue, 0, autoPlay = true, groupName = tr("Campuran", "Mix"))
            } else {
                Toast.makeText(this, tr("Pindai folder musik terlebih dahulu di Pustaka", "Scan a music folder in Library first"), Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnHeroMixShuffle.setOnClickListener {
            if (allTracks.isNotEmpty()) {
                pickAndShowRandomHeroTrack(animateDirection = 1)
                val featured = currentHeroTrack ?: allTracks.first()
                val others = allTracks.filter { it.id != featured.id }.shuffled()
                val queue = ArrayList<AudioTrack>(others.size + 1).apply {
                    add(featured)
                    addAll(others)
                }
                AudioPlayerController.setPlaylist(queue, 0, autoPlay = true, groupName = tr("Campuran Acak", "Shuffle Mix"))
            } else {
                Toast.makeText(this, tr("Pindai folder musik terlebih dahulu di Pustaka", "Scan a music folder in Library first"), Toast.LENGTH_SHORT).show()
            }
        }

        // Quick Access Cards & "Lihat semua" (Disukai, Terakhir, Album, Artis)
        binding.cardQuickDisukai.setOnClickListener {
            openDisukaiScreen()
        }
        binding.cardQuickStreaming.setOnClickListener {
            switchNavTab(MainNavTab.STREAM)
        }
        binding.btnQuickStreamingPlay.setOnClickListener {
            val firstStation = com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations.firstOrNull()
            if (firstStation != null) {
                playStreamingStation(firstStation, com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations)
            } else {
                switchNavTab(MainNavTab.STREAM)
            }
        }
        binding.btnQuickDisukaiPlay.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val liked = HiresiaLibraryDatabase.getInstance(this@MainActivity).getLikedTracks()
                withContext(Dispatchers.Main) {
                    if (liked.isNotEmpty()) {
                        AudioPlayerController.setPlaylist(liked, 0, autoPlay = true, groupName = tr("Disukai", "Liked Songs"))
                    } else {
                        openDisukaiScreen()
                    }
                }
            }
        }

        binding.cardQuickTerakhir.setOnClickListener {
            openTerakhirScreen()
        }

        binding.cardQuickAlbum.setOnClickListener {
            switchNavTab(MainNavTab.PUSTAKA)
            selectLibraryTab(LibraryTab.ALBUM)
        }

        binding.cardQuickArtis.setOnClickListener {
            switchNavTab(MainNavTab.PUSTAKA)
            selectLibraryTab(LibraryTab.ARTIS)
        }

        // Playlist Buttons (Page 1 & Page 3 in PDF)
        binding.btnHomeNewPlaylist.setOnClickListener {
            openNewPlaylistScreen()
        }
        binding.layoutPlaylistEmpty.setOnClickListener {
            openNewPlaylistScreen()
        }
        binding.btnTambahPlaylistEmpty.setOnClickListener {
            openNewPlaylistScreen()
        }
        binding.btnTambahPlaylistGrid.setOnClickListener {
            openNewPlaylistScreen()
        }

        // Disukai screen buttons (Page 5 in PDF)
        binding.btnBackDisukai.setOnClickListener {
            closeDisukaiScreen()
        }
        binding.btnDisukaiPlay.setOnClickListener {
            val list = likedAdapter.getTracks()
            if (list.isNotEmpty()) {
                AudioPlayerController.setPlaylist(list, 0, groupName = tr("Disukai", "Liked Songs"))
            } else {
                Toast.makeText(this, tr("Belum ada lagu disukai", "No liked songs yet"), Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnDisukaiAddQueue.setOnClickListener {
            val list = likedAdapter.getTracks()
            if (list.isNotEmpty()) {
                QueueManager.addCustomTracks(list)
                Toast.makeText(this, tr("${list.size} lagu ditambahkan ke antrean", "${list.size} songs added to queue"), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, tr("Belum ada lagu disukai", "No liked songs yet"), Toast.LENGTH_SHORT).show()
            }
        }

        // Terakhir screen buttons (Page 6 in PDF)
        binding.btnBackTerakhir.setOnClickListener {
            closeTerakhirScreen()
        }
        binding.btnClearTerakhirHistory.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Hapus Riwayat Putar?", "Clear Playback History?"))
                .setMessage(tr("Daftar lagu yang terakhir diputar akan dibersihkan.", "Recently played track history will be cleared."))
                .setPositiveButton(tr("Hapus", "Clear")) { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                        db.clearRecentlyPlayedHistory()
                        withContext(Dispatchers.Main) {
                            loadRecentlyPlayedTracks()
                            Toast.makeText(this@MainActivity, tr("Riwayat berhasil dihapus", "History cleared"), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton(tr("Batal", "Cancel"), null)
                .show()
        }

        // Playlist Baru screen buttons (Page 3 in PDF)
        binding.btnBackNewPlaylist.setOnClickListener {
            closeNewPlaylistScreen()
        }
        binding.rowSelectTracksNewPlaylist.setOnClickListener {
            showSelectTracksDialog { selected ->
                selectedNewPlaylistTracks.clear()
                selectedNewPlaylistTracks.addAll(selected)
                binding.tvNewPlaylistTracksSubtitle.text = tr("${selected.size} lagu dipilih", "${selected.size} songs selected")
            }
        }
        binding.btnCreatePlaylistConfirm.setOnClickListener {
            val name = binding.etNewPlaylistName.text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, tr("Nama playlist tidak boleh kosong", "Playlist name cannot be empty"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                val plId = db.createPlaylist(name)
                for (trItem in selectedNewPlaylistTracks) {
                    db.addTrackToPlaylist(plId, trItem.id)
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, tr("Playlist '$name' berhasil dibuat", "Playlist '$name' created"), Toast.LENGTH_SHORT).show()
                    closeNewPlaylistScreen()
                    loadPlaylists()
                }
            }
        }

        // Playlist Detail Screen Controls
        binding.btnBackPlaylistDetail.setOnClickListener {
            closePlaylistDetail()
        }

        binding.btnPlaylistDetailMenu.setOnClickListener {
            currentOpenedPlaylist?.let { pl -> showPlaylistOptionsMenu(pl) }
        }

        binding.cardPlaylistDetailCover.setOnClickListener {
            pickPlaylistCoverLauncher.launch("image/*")
        }

        binding.tvPlaylistDetailTitle.setOnClickListener {
            currentOpenedPlaylist?.let { pl -> showEditPlaylistNameDialog(pl) }
        }

        binding.btnPlaylistPlay.setOnClickListener {
            playCurrentPlaylist(shuffle = false)
        }

        binding.btnPlaylistShuffle.setOnClickListener {
            playCurrentPlaylist(shuffle = true)
        }

        binding.btnPlaylistAddTracks.setOnClickListener {
            currentOpenedPlaylist?.let { pl -> showAddTracksToPlaylistDialog(pl) }
        }
    }

    /* -------------------------------------------------------------
     * Spotify-Style Hi-Res Streaming Tab (Explore / FLAC Archive / Audius / Radio / Server / URL)
     * ------------------------------------------------------------- */
    private val flacArchiveTopics = listOf(
        "Netlabels" to "",
        "24-bit Hi-Res" to "24bit",
        "Jazz" to "jazz",
        "Classical" to "classical",
        "Ambient" to "ambient",
        "Electronic" to "electronic",
        "Acoustic" to "acoustic",
        "Rock" to "rock"
    )

    private fun setupStreamingScreen() {
        val radioClick: (com.hiresia.audioplayer.streaming.StreamingStation) -> Unit = { station ->
            val customList = com.hiresia.audioplayer.streaming.StreamingRepository.getCustomStreams()
            val curatedList = com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations
            val list = when {
                currentStreamingSubTab == StreamingSubTab.CUSTOM && customList.any { it.id == station.id } -> customList
                currentRadioStations.any { it.id == station.id } -> currentRadioStations
                curatedList.any { it.id == station.id } -> curatedList
                else -> listOf(station)
            }
            playStreamingStation(station, list)
        }
        val customLongClick: (com.hiresia.audioplayer.streaming.StreamingStation) -> Unit = { station ->
            val options = if (station.isCustom) {
                arrayOf(
                    tr("Tambahkan ke Antrean", "Add to Queue"),
                    tr("Putar Berikutnya", "Play Next"),
                    tr("Hapus Stream Kustom", "Remove Custom Stream")
                )
            } else {
                arrayOf(
                    tr("Tambahkan ke Antrean", "Add to Queue"),
                    tr("Putar Berikutnya", "Play Next")
                )
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(station.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            QueueManager.addCustomTracks(listOf(station.toAudioTrack()))
                            Toast.makeText(this, tr("Ditambahkan ke antrean", "Added to queue"), Toast.LENGTH_SHORT).show()
                        }
                        1 -> {
                            QueueManager.insertNextTrack(station.toAudioTrack())
                            Toast.makeText(this, tr("Akan diputar berikutnya", "Playing next"), Toast.LENGTH_SHORT).show()
                        }
                        2 -> if (station.isCustom) {
                            com.hiresia.audioplayer.streaming.StreamingRepository.removeCustomStream(station.id)
                            selectStreamingSubTab(StreamingSubTab.CUSTOM)
                        }
                    }
                }
                .show()
        }

        // Automatically show/hide source chips & Explore rows based on legal/open StreamingModuleRegistry
        val reg = com.hiresia.audioplayer.streaming.StreamingModuleRegistry
        val flacOn = reg.isEnabled(com.hiresia.audioplayer.streaming.StreamProviderId.FLAC_ARCHIVE)
        val radioOn = reg.isEnabled(com.hiresia.audioplayer.streaming.StreamProviderId.RADIO_BROWSER)

        streamBinding.chipStreamFlacArchive.visibility = if (flacOn) View.VISIBLE else View.GONE
        streamBinding.chipStreamRadio.visibility = if (radioOn) View.VISIBLE else View.GONE

        (streamBinding.tvExploreYtTitle.parent as? View)?.visibility = View.GONE
        streamBinding.rvExploreYtMusic.visibility = View.GONE
        (streamBinding.tvExploreSaavnTitle.parent as? View)?.visibility = View.GONE
        streamBinding.rvExploreSaavn.visibility = View.GONE
        (streamBinding.tvExploreAudiusTitle.parent as? View)?.visibility = View.GONE
        streamBinding.rvExploreAudius.visibility = View.GONE

        // 1. Explore Carousels (tap to play, long-press to add to queue / play next)
        exploreYtAdapter = StreamingTrackCardAdapter(
            tracks = emptyList(),
            onTrackClick = { index, _ ->
                if (explorePopularTracks.isNotEmpty()) {
                    AudioPlayerController.setPlaylist(
                        explorePopularTracks,
                        index,
                        autoPlay = true,
                        groupName = tr("Populer Saat Ini", "Popular Now")
                    )
                }
            },
            onTrackLongClick = { _, track ->
                showStreamTrackOptionsDialog(track)
                true
            }
        )
        streamBinding.rvExploreYtMusic.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        streamBinding.rvExploreYtMusic.itemAnimator = null
        streamBinding.rvExploreYtMusic.adapter = exploreYtAdapter

        exploreSaavnAdapter = StreamingTrackCardAdapter(emptyList(), onTrackClick = { _, _ -> })
        streamBinding.rvExploreSaavn.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        streamBinding.rvExploreSaavn.itemAnimator = null
        streamBinding.rvExploreSaavn.adapter = exploreSaavnAdapter

        exploreAudiusAdapter = StreamingTrackCardAdapter(emptyList(), onTrackClick = { _, _ -> })
        streamBinding.rvExploreAudius.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        streamBinding.rvExploreAudius.itemAnimator = null
        streamBinding.rvExploreAudius.adapter = exploreAudiusAdapter

        exploreFlacAlbumAdapter = StreamingAlbumAdapter(emptyList(), isGridMode = false) { album ->
            openStreamAlbumDetail(album)
        }
        streamBinding.rvExploreFlacAlbums.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        streamBinding.rvExploreFlacAlbums.itemAnimator = null
        streamBinding.rvExploreFlacAlbums.adapter = exploreFlacAlbumAdapter

        exploreRadioAdapter = StreamingStationAdapter(
            com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations.take(4),
            onPlayClick = radioClick,
            onLongClick = customLongClick
        )
        streamBinding.rvExploreRadio.layoutManager = LinearLayoutManager(this)
        streamBinding.rvExploreRadio.itemAnimator = null
        streamBinding.rvExploreRadio.adapter = exploreRadioAdapter

        // Unused legacy catalog adapter (kept initialized safely)
        ytMusicTrackAdapter = TrackAdapter(tracks = emptyList(), onTrackClick = { _, _ -> })
        streamBinding.rvYtMusicTracks.layoutManager = LinearLayoutManager(this)
        streamBinding.rvYtMusicTracks.itemAnimator = null
        streamBinding.rvYtMusicTracks.adapter = ytMusicTrackAdapter

        // 2. FLAC Archive 2-column Grid
        flacArchiveGridAdapter = StreamingAlbumAdapter(emptyList(), isGridMode = true) { album ->
            openStreamAlbumDetail(album)
        }
        streamBinding.rvFlacArchiveGrid.layoutManager = GridLayoutManager(this, 2)
        streamBinding.rvFlacArchiveGrid.itemAnimator = null
        streamBinding.rvFlacArchiveGrid.adapter = flacArchiveGridAdapter

        // 3. Unused legacy panel adapter (kept initialized safely)
        audiusTrackAdapter = TrackAdapter(tracks = emptyList(), onTrackClick = { _, _ -> })
        streamBinding.rvAudiusTracks.layoutManager = LinearLayoutManager(this)
        streamBinding.rvAudiusTracks.itemAnimator = null
        streamBinding.rvAudiusTracks.adapter = audiusTrackAdapter

        // 4. Radio FLAC & Custom URL List
        streamingStationAdapter = StreamingStationAdapter(
            stations = com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations,
            onPlayClick = radioClick,
            onLongClick = customLongClick
        )
        streamBinding.rvStreamingStations.layoutManager = LinearLayoutManager(this)
        streamBinding.rvStreamingStations.itemAnimator = null
        streamBinding.rvStreamingStations.adapter = streamingStationAdapter

        // 5. OpenSubsonic Server Albums & Songs
        serverAlbumAdapter = StreamingAlbumAdapter(emptyList(), isGridMode = false) { album ->
            openStreamAlbumDetail(album)
        }
        streamBinding.rvServerAlbums.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        streamBinding.rvServerAlbums.itemAnimator = null
        streamBinding.rvServerAlbums.adapter = serverAlbumAdapter

        serverTrackAdapter = TrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, _ ->
                if (currentServerTracks.isNotEmpty()) {
                    AudioPlayerController.setPlaylist(
                        currentServerTracks,
                        index,
                        autoPlay = true,
                        groupName = tr("Server Streaming", "Server Streaming")
                    )
                }
            },
            onTrackLongClick = { _, track ->
                showStreamTrackOptionsDialog(track)
                true
            }
        )
        streamBinding.rvServerTracks.layoutManager = LinearLayoutManager(this)
        streamBinding.rvServerTracks.itemAnimator = null
        streamBinding.rvServerTracks.adapter = serverTrackAdapter

        // 6. Unified Search Results Adapters
        streamSearchAlbumAdapter = StreamingAlbumAdapter(emptyList(), isGridMode = false) { album ->
            openStreamAlbumDetail(album)
        }
        streamBinding.rvStreamSearchAlbums.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        streamBinding.rvStreamSearchAlbums.itemAnimator = null
        streamBinding.rvStreamSearchAlbums.adapter = streamSearchAlbumAdapter

        streamSearchTrackAdapter = TrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, _ ->
                if (streamSearchTracks.isNotEmpty()) {
                    AudioPlayerController.setPlaylist(
                        streamSearchTracks,
                        index,
                        autoPlay = true,
                        groupName = tr("Hasil Stream", "Stream Search")
                    )
                }
            },
            onTrackLongClick = { _, track ->
                showStreamTrackOptionsDialog(track)
                true
            }
        )
        streamBinding.rvStreamSearchTracks.layoutManager = LinearLayoutManager(this)
        streamBinding.rvStreamSearchTracks.itemAnimator = null
        streamBinding.rvStreamSearchTracks.adapter = streamSearchTrackAdapter

        streamSearchRadioAdapter = StreamingStationAdapter(
            emptyList(),
            onPlayClick = radioClick,
            onLongClick = customLongClick
        )
        streamBinding.rvStreamSearchRadios.layoutManager = LinearLayoutManager(this)
        streamBinding.rvStreamSearchRadios.itemAnimator = null
        streamBinding.rvStreamSearchRadios.adapter = streamSearchRadioAdapter

        // 7. Streaming Album Detail Screen
        streamAlbumTrackAdapter = TrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, _ ->
                if (currentStreamAlbumTracks.isNotEmpty()) {
                    AudioPlayerController.setPlaylist(
                        currentStreamAlbumTracks,
                        index,
                        autoPlay = true,
                        groupName = currentOpenedStreamAlbum?.title ?: "FLAC Album"
                    )
                }
            },
            onTrackLongClick = { _, track ->
                showStreamTrackOptionsDialog(track)
                true
            }
        )
        albumBinding.rvStreamAlbumTracks.layoutManager = LinearLayoutManager(this)
        albumBinding.rvStreamAlbumTracks.itemAnimator = null
        albumBinding.rvStreamAlbumTracks.adapter = streamAlbumTrackAdapter

        albumBinding.btnBackStreamAlbum.setOnClickListener { closeStreamAlbumDetail() }
        albumBinding.btnStreamAlbumPlay.setOnClickListener {
            if (currentStreamAlbumTracks.isNotEmpty()) {
                AudioPlayerController.setPlaylist(
                    currentStreamAlbumTracks,
                    0,
                    autoPlay = true,
                    groupName = currentOpenedStreamAlbum?.title ?: "FLAC Album"
                )
            }
        }
        albumBinding.btnStreamAlbumShuffle.setOnClickListener {
            if (currentStreamAlbumTracks.isNotEmpty()) {
                AudioPlayerController.setPlaylist(
                    currentStreamAlbumTracks.shuffled(),
                    0,
                    autoPlay = true,
                    groupName = currentOpenedStreamAlbum?.title ?: "FLAC Album"
                )
            }
        }
        albumBinding.btnStreamAlbumAddQueue.setOnClickListener {
            if (currentStreamAlbumTracks.isNotEmpty()) {
                val albumTitle = currentOpenedStreamAlbum?.title ?: "FLAC Album"
                QueueManager.addPlaylistGroup(albumTitle, currentStreamAlbumTracks)
                Toast.makeText(
                    this,
                    tr("${currentStreamAlbumTracks.size} lagu ditambahkan ke antrean", "${currentStreamAlbumTracks.size} songs added to queue"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        // Top Actions & Navigation
        streamBinding.btnBackStreaming.setOnClickListener { switchNavTab(MainNavTab.BERANDA) }
        streamBinding.btnStreamingAddAction.setOnClickListener {
            val options = arrayOf(
                tr("+ Tambah URL Stream Hi-Res", "+ Add Hi-Res Stream URL"),
                tr("Hubungkan Server / Folder Google Drive", "Connect Server / Google Drive Folder")
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Tambah Sumber Streaming", "Add Streaming Source"))
                .setItems(options) { _, which ->
                    if (which == 0) showAddCustomStreamDialog() else showConfigureServerDialog()
                }
                .show()
        }

        // Source Sub-Tab Chips
        streamBinding.chipStreamExplore.setOnClickListener {
            streamBinding.etStreamSearch.setText("")
            selectStreamingSubTab(StreamingSubTab.EXPLORE)
        }
        streamBinding.chipStreamFlacArchive.setOnClickListener {
            streamBinding.etStreamSearch.setText("")
            selectStreamingSubTab(StreamingSubTab.FLAC_ARCHIVE)
        }
        streamBinding.chipStreamRadio.setOnClickListener {
            streamBinding.etStreamSearch.setText("")
            selectStreamingSubTab(StreamingSubTab.RADIO)
        }
        streamBinding.chipStreamServer.setOnClickListener {
            streamBinding.etStreamSearch.setText("")
            selectStreamingSubTab(StreamingSubTab.SERVER)
        }
        streamBinding.chipStreamCustom.setOnClickListener {
            streamBinding.etStreamSearch.setText("")
            selectStreamingSubTab(StreamingSubTab.CUSTOM)
        }

        // Explore "See All" shortcuts
        streamBinding.btnExploreSeeAllYt.setOnClickListener { selectStreamingSubTab(StreamingSubTab.FLAC_ARCHIVE) }
        streamBinding.btnExploreSeeAllSaavn.setOnClickListener { selectStreamingSubTab(StreamingSubTab.FLAC_ARCHIVE) }
        streamBinding.btnExploreSeeAllAudius.setOnClickListener { selectStreamingSubTab(StreamingSubTab.FLAC_ARCHIVE) }
        streamBinding.btnExploreSeeAllFlac.setOnClickListener { selectStreamingSubTab(StreamingSubTab.FLAC_ARCHIVE) }
        streamBinding.btnExploreSeeAllRadio.setOnClickListener { selectStreamingSubTab(StreamingSubTab.RADIO) }

        // Unified Stream Search Box (debounced typing + explicit enter/button)
        streamBinding.etStreamSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                streamBinding.btnClearStreamSearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                streamSearchDebounceJob?.cancel()
                if (q.isEmpty()) {
                    selectStreamingSubTab(currentStreamingSubTab)
                } else if (q.length >= 2) {
                    streamSearchDebounceJob = lifecycleScope.launch {
                        delay(650L)
                        performUnifiedStreamSearch(q)
                    }
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        })
        streamBinding.btnClearStreamSearch.setOnClickListener {
            streamBinding.etStreamSearch.setText("")
        }
        streamBinding.btnStreamSearchGo.setOnClickListener {
            val q = streamBinding.etStreamSearch.text?.toString()?.trim() ?: ""
            if (q.isNotEmpty()) {
                streamSearchDebounceJob?.cancel()
                performUnifiedStreamSearch(q)
            }
        }
        streamBinding.etStreamSearch.setOnEditorActionListener { _, _, _ ->
            val q = streamBinding.etStreamSearch.text?.toString()?.trim() ?: ""
            if (q.isNotEmpty()) {
                streamSearchDebounceJob?.cancel()
                performUnifiedStreamSearch(q)
            }
            true
        }

        // Server & Custom URL Buttons
        streamBinding.btnAddCustomStreamUrl.setOnClickListener { showAddCustomStreamDialog() }
        streamBinding.btnConfigureServer.setOnClickListener { showConfigureServerDialog() }
        streamBinding.btnServerSearchGo.setOnClickListener {
            loadServerSongs(streamBinding.etServerSearch.text?.toString()?.trim() ?: "")
        }
        streamBinding.etServerSearch.setOnEditorActionListener { _, _, _ ->
            loadServerSongs(streamBinding.etServerSearch.text?.toString()?.trim() ?: "")
            true
        }
        streamBinding.btnServerRandom.setOnClickListener {
            streamBinding.etServerSearch.setText("")
            loadServerSongs("")
        }

        rebuildStreamingSubChips()
        selectStreamingSubTab(StreamingSubTab.EXPLORE)
    }

    private fun rebuildStreamingSubChips() {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val d = resources.displayMetrics.density
        val padH = (14 * d).toInt()
        val heightPx = (32 * d).toInt()
        val marginEndPx = (8 * d).toInt()

        fun makeChip(label: String, selected: Boolean, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12f
                typeface = android.graphics.Typeface.create(
                    if (selected) "sans-serif-bold" else "sans-serif-medium",
                    if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
                )
                gravity = android.view.Gravity.CENTER
                setPadding(padH, 0, padH, 0)
                setBackgroundResource(if (selected) R.drawable.bg_pill_lime else R.drawable.bg_pill_dark)
                backgroundTintList = ColorStateList.valueOf(if (selected) scheme.accent else scheme.surface2)
                setTextColor(if (selected) scheme.onAccent else scheme.text)
                foreground = ContextCompat.getDrawable(this@MainActivity, R.drawable.ripple_pill)
                isClickable = true
                isFocusable = true
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    heightPx
                ).apply {
                    marginEnd = marginEndPx
                }
                setOnClickListener { onClick() }
            }
        }

        streamBinding.layoutYtMoodChips.removeAllViews()

        // Global Radio Categories (Curated Hi-Res FLAC + Radio Browser CC0)
        streamBinding.layoutRadioCategoryChips.removeAllViews()
        for ((label, spec) in com.hiresia.audioplayer.streaming.RadioBrowserClient.CATEGORIES) {
            streamBinding.layoutRadioCategoryChips.addView(makeChip(label, selectedRadioCategory == label) {
                selectedRadioCategory = label
                rebuildStreamingSubChips()
                loadRadioCategory(spec)
            })
        }

        // FLAC Archive Topics
        streamBinding.layoutFlacTopicChips.removeAllViews()
        for ((label, query) in flacArchiveTopics) {
            streamBinding.layoutFlacTopicChips.addView(makeChip(label, selectedFlacTopic == label) {
                selectedFlacTopic = label
                rebuildStreamingSubChips()
                loadFlacArchiveAlbums(query)
            })
        }
    }

    private fun ensureExploreLoaded() {
        if (isExploreLoaded) return
        isExploreLoaded = true
        streamBinding.pbStreamExploreLoading.visibility = View.VISIBLE
        val reg = com.hiresia.audioplayer.streaming.StreamingModuleRegistry
        lifecycleScope.launch(Dispatchers.IO) {
            val flacRes = if (reg.isEnabled(com.hiresia.audioplayer.streaming.StreamProviderId.FLAC_ARCHIVE)) {
                com.hiresia.audioplayer.streaming.InternetArchiveClient.getFeaturedFlacAlbums(16)
            } else Result.success(emptyList())
            withContext(Dispatchers.Main) {
                streamBinding.pbStreamExploreLoading.visibility = View.GONE
                flacRes.onSuccess { albums ->
                    exploreFlacAlbums = albums
                    exploreFlacAlbumAdapter.updateAlbums(albums)
                    if (flacArchiveAlbums.isEmpty()) {
                        flacArchiveAlbums = albums
                        flacArchiveGridAdapter.updateAlbums(albums)
                    }
                }.onFailure {
                    isExploreLoaded = false
                    Toast.makeText(
                        this@MainActivity,
                        tr("Gagal memuat katalog online. Periksa koneksi internet.", "Failed to load online catalog. Check internet connection."),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun loadRadioCategory(categorySpec: String) {
        val activeUrl = AudioPlayerController.playbackState.value.currentTrack?.path ?: ""
        if (categorySpec == "__CURATED_FLAC__") {
            streamBinding.pbRadioLoading.visibility = View.GONE
            currentRadioStations = com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations
            streamingStationAdapter.updateStations(currentRadioStations, activeUrl)
            return
        }
        streamBinding.pbRadioLoading.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            val res = com.hiresia.audioplayer.streaming.RadioBrowserClient.browseCategory(categorySpec, 25)
            withContext(Dispatchers.Main) {
                streamBinding.pbRadioLoading.visibility = View.GONE
                res.onSuccess { stations ->
                    currentRadioStations = stations
                    streamingStationAdapter.updateStations(stations, activeUrl)
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        tr("Gagal memuat Radio Global: ${err.message}", "Failed to load Global Radio: ${err.message}"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun loadFlacArchiveAlbums(query: String) {
        streamBinding.pbFlacArchiveLoading.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            val res = com.hiresia.audioplayer.streaming.InternetArchiveClient.searchFlacAlbums(query, 24)
            withContext(Dispatchers.Main) {
                streamBinding.pbFlacArchiveLoading.visibility = View.GONE
                res.onSuccess { albums ->
                    flacArchiveAlbums = albums
                    flacArchiveGridAdapter.updateAlbums(albums)
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        tr("Gagal memuat FLAC Archive: ${err.message}", "Failed to load FLAC Archive: ${err.message}"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun performUnifiedStreamSearch(query: String) {
        streamBinding.layoutStreamExplorePanel.visibility = View.GONE
        streamBinding.layoutStreamYtMusicPanel.visibility = View.GONE
        streamBinding.layoutStreamFlacArchivePanel.visibility = View.GONE
        streamBinding.layoutStreamAudiusPanel.visibility = View.GONE
        streamBinding.layoutStreamStationsPanel.visibility = View.GONE
        streamBinding.layoutStreamServerPanel.visibility = View.GONE
        streamBinding.layoutStreamSearchResultsPanel.visibility = View.VISIBLE

        streamBinding.pbStreamSearchLoading.visibility = View.VISIBLE
        streamBinding.tvStreamSearchEmpty.visibility = View.GONE
        streamBinding.tvSearchFlacAlbumsHeader.visibility = View.GONE
        streamBinding.rvStreamSearchAlbums.visibility = View.GONE
        streamBinding.tvSearchTracksHeader.visibility = View.GONE
        streamBinding.rvStreamSearchTracks.visibility = View.GONE
        streamBinding.tvSearchRadiosHeader.visibility = View.GONE
        streamBinding.rvStreamSearchRadios.visibility = View.GONE

        val reg = com.hiresia.audioplayer.streaming.StreamingModuleRegistry
        val cfg = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
        val localMatchingRadios = (com.hiresia.audioplayer.streaming.StreamingRepository.curatedHiResStations +
            com.hiresia.audioplayer.streaming.StreamingRepository.getCustomStreams()).filter {
            it.name.contains(query, true) || it.subtitle.contains(query, true) || it.genre.contains(query, true)
        }

        lifecycleScope.launch(Dispatchers.IO) {
            supervisorScope {
                val modularTracksDef = async { reg.searchAllTracks(query) }
                val flacDef = async {
                    if (reg.isEnabled(com.hiresia.audioplayer.streaming.StreamProviderId.FLAC_ARCHIVE)) {
                        com.hiresia.audioplayer.streaming.InternetArchiveClient.searchFlacAlbums(query, 16)
                    } else Result.success(emptyList())
                }
                val radioDef = async {
                    if (reg.isEnabled(com.hiresia.audioplayer.streaming.StreamProviderId.RADIO_BROWSER)) {
                        com.hiresia.audioplayer.streaming.RadioBrowserClient.searchStations(query, 8)
                    } else Result.success(emptyList())
                }
                val serverDef = if (cfg.isConfigured) {
                    async {
                        when (cfg.serverType) {
                            com.hiresia.audioplayer.streaming.MediaServerType.JELLYFIN ->
                                com.hiresia.audioplayer.streaming.JellyfinClient.getSongs(cfg, query, 20)
                            com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER ->
                                com.hiresia.audioplayer.streaming.OpenFolderStreamClient
                                    .listFolder(cfg.url, cfg.username, cfg.password, query)
                                    .map { it.tracks }
                            else ->
                                com.hiresia.audioplayer.streaming.OpenSubsonicClient.searchSongs(cfg, query, 20)
                                    .map { list -> list.map { it.toAudioTrack() } }
                        }
                    }
                } else null

                val modularTracks = modularTracksDef.await()
                val flacAlbums = flacDef.await().getOrDefault(emptyList())
                val globalRadios = radioDef.await().getOrDefault(emptyList())
                val serverSongs = serverDef?.await()?.getOrDefault(emptyList()) ?: emptyList()

                val combinedRadios = ArrayList<com.hiresia.audioplayer.streaming.StreamingStation>().apply {
                    val seen = HashSet<String>()
                    for (r in localMatchingRadios) {
                        if (seen.add(r.streamUrl.lowercase())) add(r)
                    }
                    for (r in globalRadios) {
                        if (seen.add(r.streamUrl.lowercase())) add(r)
                    }
                }

                // Priority order: Personal Lossless Server -> Enabled Modular Streaming Providers
                val combinedTracks = ArrayList<AudioTrack>(serverSongs.size + modularTracks.size).apply {
                    addAll(serverSongs)
                    addAll(modularTracks)
                }

                withContext(Dispatchers.Main) {
                    if (streamBinding.etStreamSearch.text?.toString()?.trim() != query) return@withContext
                    streamBinding.pbStreamSearchLoading.visibility = View.GONE

                    if (flacAlbums.isNotEmpty()) {
                        streamBinding.tvSearchFlacAlbumsHeader.visibility = View.VISIBLE
                        streamBinding.rvStreamSearchAlbums.visibility = View.VISIBLE
                        streamSearchAlbumAdapter.updateAlbums(flacAlbums)
                    }
                    if (combinedTracks.isNotEmpty()) {
                        streamSearchTracks = combinedTracks
                        streamBinding.tvSearchTracksHeader.visibility = View.VISIBLE
                        streamBinding.rvStreamSearchTracks.visibility = View.VISIBLE
                        streamSearchTrackAdapter.updateTracks(combinedTracks)
                    }
                    if (combinedRadios.isNotEmpty()) {
                        streamBinding.tvSearchRadiosHeader.visibility = View.VISIBLE
                        streamBinding.rvStreamSearchRadios.visibility = View.VISIBLE
                        streamSearchRadioAdapter.updateStations(
                            combinedRadios,
                            AudioPlayerController.playbackState.value.currentTrack?.path ?: ""
                        )
                    }
                    if (flacAlbums.isEmpty() && combinedTracks.isEmpty() && combinedRadios.isEmpty()) {
                        streamBinding.tvStreamSearchEmpty.text = tr(
                            "Tidak ada hasil untuk \"$query\". Coba kata kunci artis, album, atau genre lain.",
                            "No results found for \"$query\". Try another artist, album, or genre."
                        )
                        streamBinding.tvStreamSearchEmpty.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun openStreamAlbumDetail(album: com.hiresia.audioplayer.streaming.StreamingAlbum) {
        currentOpenedStreamAlbum = album
        currentStreamAlbumTracks = emptyList()
        streamAlbumTrackAdapter.updateTracks(emptyList())

        streamBinding.root.visibility = View.GONE
        albumBinding.root.visibility = View.VISIBLE
        albumBinding.root.alpha = 0f
        albumBinding.root.translationY = 18f
        albumBinding.root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(160)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()

        albumBinding.tvStreamAlbumTitle.text = album.title
        albumBinding.tvStreamAlbumArtist.text = album.artist
        albumBinding.tvStreamAlbumBadge.text = album.badge
        albumBinding.tvStreamAlbumStats.text = tr("Memuat lagu album...", "Loading album tracks...")
        albumBinding.pbStreamAlbumLoading.visibility = View.VISIBLE

        val placeholder = AudioSettingsRepository.getDefaultCoverResId()
        if (!album.coverUrl.isNullOrBlank()) {
            Glide.with(this)
                .load(album.coverUrl)
                .placeholder(placeholder)
                .error(placeholder)
                .into(albumBinding.ivStreamAlbumCover)
        } else {
            albumBinding.ivStreamAlbumCover.setImageResource(placeholder)
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val tracksRes = when (album.source) {
                com.hiresia.audioplayer.streaming.StreamingAlbumSource.INTERNET_ARCHIVE ->
                    com.hiresia.audioplayer.streaming.InternetArchiveClient.getAlbumFlacTracks(
                        identifier = album.id,
                        fallbackAlbumTitle = album.title,
                        fallbackArtist = album.artist,
                        coverUrl = album.coverUrl
                    )
                com.hiresia.audioplayer.streaming.StreamingAlbumSource.SUBSONIC -> {
                    val cfg = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
                    com.hiresia.audioplayer.streaming.OpenSubsonicClient.getAlbumSongs(cfg, album.id)
                        .map { list -> list.map { it.toAudioTrack() } }
                }
                com.hiresia.audioplayer.streaming.StreamingAlbumSource.JELLYFIN -> {
                    val cfg = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
                    com.hiresia.audioplayer.streaming.JellyfinClient.getAlbumSongs(cfg, album.id)
                }
                com.hiresia.audioplayer.streaming.StreamingAlbumSource.OPEN_FOLDER -> {
                    val cfg = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
                    com.hiresia.audioplayer.streaming.OpenFolderStreamClient
                        .listFolder(album.id, cfg.username, cfg.password)
                        .map { it.tracks }
                }
            }

            withContext(Dispatchers.Main) {
                if (currentOpenedStreamAlbum?.id != album.id) return@withContext
                albumBinding.pbStreamAlbumLoading.visibility = View.GONE
                tracksRes.onSuccess { list ->
                    currentStreamAlbumTracks = list
                    streamAlbumTrackAdapter.updateTracks(list)
                    albumBinding.tvStreamAlbumStats.text = if (list.isEmpty()) {
                        tr("Tidak ada file audio ditemukan di album ini", "No playable tracks found in this album")
                    } else {
                        AppLanguageManager.formatSongsCount(list.size)
                    }
                }.onFailure { err ->
                    albumBinding.tvStreamAlbumStats.text = tr("Gagal memuat: ${err.message}", "Failed to load: ${err.message}")
                }
            }
        }
    }

    private fun closeStreamAlbumDetail() {
        currentOpenedStreamAlbum = null
        albumBinding.root.visibility = View.GONE
        if (currentNavTab == MainNavTab.STREAM) {
            streamBinding.root.visibility = View.VISIBLE
        }
    }

    private fun selectStreamingSubTab(subTab: StreamingSubTab) {
        currentStreamingSubTab = subTab
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val selBg = ColorStateList.valueOf(scheme.accent)
        val normBg = ColorStateList.valueOf(scheme.surface2)

        fun styleChip(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_pill_lime else R.drawable.bg_pill_dark)
            tv.backgroundTintList = if (selected) selBg else normBg
            tv.setTextColor(if (selected) scheme.onAccent else scheme.text)
        }

        styleChip(streamBinding.chipStreamExplore, subTab == StreamingSubTab.EXPLORE)
        styleChip(streamBinding.chipStreamFlacArchive, subTab == StreamingSubTab.FLAC_ARCHIVE)
        styleChip(streamBinding.chipStreamRadio, subTab == StreamingSubTab.RADIO)
        styleChip(streamBinding.chipStreamServer, subTab == StreamingSubTab.SERVER)
        styleChip(streamBinding.chipStreamCustom, subTab == StreamingSubTab.CUSTOM)

        streamBinding.layoutStreamSearchResultsPanel.visibility = View.GONE
        streamBinding.layoutStreamExplorePanel.visibility = if (subTab == StreamingSubTab.EXPLORE) View.VISIBLE else View.GONE
        streamBinding.layoutStreamYtMusicPanel.visibility = View.GONE
        streamBinding.layoutStreamFlacArchivePanel.visibility = if (subTab == StreamingSubTab.FLAC_ARCHIVE) View.VISIBLE else View.GONE
        streamBinding.layoutStreamAudiusPanel.visibility = View.GONE
        streamBinding.layoutStreamStationsPanel.visibility = if (subTab == StreamingSubTab.RADIO || subTab == StreamingSubTab.CUSTOM) View.VISIBLE else View.GONE
        streamBinding.layoutStreamServerPanel.visibility = if (subTab == StreamingSubTab.SERVER) View.VISIBLE else View.GONE

        val activeUrl = AudioPlayerController.playbackState.value.currentTrack?.path ?: ""
        when (subTab) {
            StreamingSubTab.EXPLORE -> {
                exploreRadioAdapter.setActiveStreamUrl(activeUrl)
                ensureExploreLoaded()
            }
            StreamingSubTab.FLAC_ARCHIVE -> {
                if (flacArchiveAlbums.isEmpty()) {
                    val query = flacArchiveTopics.firstOrNull { it.first == selectedFlacTopic }?.second ?: ""
                    loadFlacArchiveAlbums(query)
                }
            }
            StreamingSubTab.RADIO -> {
                streamBinding.scrollRadioCategoryChips.visibility = View.VISIBLE
                streamBinding.layoutCustomStreamHeader.visibility = View.GONE
                val spec = com.hiresia.audioplayer.streaming.RadioBrowserClient.CATEGORIES
                    .firstOrNull { it.first == selectedRadioCategory }?.second ?: "__CURATED_FLAC__"
                if (currentRadioStations.isEmpty() || spec == "__CURATED_FLAC__") {
                    loadRadioCategory(spec)
                } else {
                    streamingStationAdapter.updateStations(currentRadioStations, activeUrl)
                }
            }
            StreamingSubTab.CUSTOM -> {
                streamBinding.scrollRadioCategoryChips.visibility = View.GONE
                streamBinding.pbRadioLoading.visibility = View.GONE
                streamBinding.layoutCustomStreamHeader.visibility = View.VISIBLE
                streamingStationAdapter.updateStations(
                    com.hiresia.audioplayer.streaming.StreamingRepository.getCustomStreams(),
                    activeUrl
                )
            }
            StreamingSubTab.SERVER -> {
                refreshServerStatusUi()
            }
        }
    }

    private fun playStreamingStation(
        station: com.hiresia.audioplayer.streaming.StreamingStation,
        stationList: List<com.hiresia.audioplayer.streaming.StreamingStation>
    ) {
        val current = AudioPlayerController.playbackState.value
        if (current.currentTrack?.path == station.streamUrl) {
            AudioPlayerController.togglePlayPause()
            return
        }
        val tracks = stationList.map { it.toAudioTrack() }
        val startIdx = stationList.indexOfFirst { it.id == station.id }.coerceAtLeast(0)
        AudioPlayerController.setPlaylist(
            tracks = tracks,
            startIndex = startIdx,
            autoPlay = true,
            groupName = tr("Hi-Res Streaming", "Hi-Res Streaming")
        )
        streamingStationAdapter.setActiveStreamUrl(station.streamUrl)
        exploreRadioAdapter.setActiveStreamUrl(station.streamUrl)
        streamSearchRadioAdapter.setActiveStreamUrl(station.streamUrl)
        Toast.makeText(
            this,
            tr("Memutar ${station.name} (${station.formatLabel})", "Streaming ${station.name} (${station.formatLabel})"),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showAddCustomStreamDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply {
            hint = tr("Nama stasiun / lagu (opsional)", "Station / track name (optional)")
            setSingleLine()
        }
        val etUrl = EditText(this).apply {
            hint = "https://... (.flac / .wav / .dsf / Ogg-FLAC)"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        container.addView(etName)
        container.addView(etUrl)

        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Tambah URL Stream Hi-Res", "Add Hi-Res Stream URL"))
            .setView(container)
            .setPositiveButton(tr("Simpan & Putar", "Save & Play")) { _, _ ->
                val rawUrl = etUrl.text?.toString()?.trim() ?: ""
                if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) {
                    Toast.makeText(this, tr("URL harus diawali http:// atau https://", "URL must start with http:// or https://"), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                // Auto-convert Google Drive single file link to direct streaming URL
                val gdFileId = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.extractGoogleDriveFileId(rawUrl)
                val effectiveUrl = if (gdFileId != null) {
                    com.hiresia.audioplayer.streaming.OpenFolderStreamClient.buildGoogleDriveDownloadUrl(gdFileId)
                } else rawUrl
                val item = com.hiresia.audioplayer.streaming.StreamingRepository.addCustomStream(
                    etName.text?.toString() ?: "",
                    effectiveUrl
                )
                selectStreamingSubTab(StreamingSubTab.CUSTOM)
                playStreamingStation(item, com.hiresia.audioplayer.streaming.StreamingRepository.getCustomStreams())
            }
            .setNegativeButton(tr("Batal", "Cancel"), null)
            .show()
    }

    private fun refreshServerStatusUi() {
        val cfg = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
        if (cfg.isConfigured) {
            streamBinding.tvServerStatusTitle.text = cfg.serverName.ifBlank { cfg.url.lineSequence().firstOrNull() ?: cfg.url }
            streamBinding.tvServerStatusSub.text = if (cfg.serverType == com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER) {
                val urls = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.parseMultipleUrls(cfg.url)
                val isGdrive = urls.any { it.contains("drive.google.com", true) || it.contains("drive.usercontent.google.com", true) }
                val label = if (isGdrive) "Google Drive" else "Folder URL"
                if (urls.size > 1) {
                    tr("$label · ${urls.size} link aktif", "$label · ${urls.size} active links")
                } else {
                    "$label · ${urls.firstOrNull() ?: cfg.url}"
                }
            } else {
                "${cfg.username} · ${cfg.url}"
            }
            streamBinding.btnConfigureServer.text = tr("Ubah", "Edit")
            streamBinding.layoutServerControls.visibility = View.VISIBLE
            if (currentServerTracks.isEmpty()) {
                loadServerSongs("")
            } else {
                streamBinding.tvServerEmptyHint.visibility = View.GONE
                streamBinding.rvServerTracks.visibility = View.VISIBLE
            }
        } else {
            streamBinding.tvServerStatusTitle.text = tr("Server / Folder Belum Terhubung", "No Server / Folder Connected")
            streamBinding.tvServerStatusSub.text = "Google Drive Folder · Navidrome · Jellyfin · Open Folder URL"
            streamBinding.btnConfigureServer.text = tr("Hubungkan", "Connect")
            streamBinding.layoutServerControls.visibility = View.GONE
            streamBinding.rvServerAlbums.visibility = View.GONE
            streamBinding.rvServerTracks.visibility = View.GONE
            streamBinding.tvServerEmptyHint.visibility = View.VISIBLE
        }
    }

    private fun showConfigureServerDialog() {
        val existing = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
        val d = resources.displayMetrics.density
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val pad = (20 * d).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val radioGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
        }
        val rbOpenFolder = android.widget.RadioButton(this).apply {
            id = View.generateViewId()
            text = tr("Google Drive / Folder URL Terbuka", "Google Drive / Open Folder URL")
        }
        val rbSubsonic = android.widget.RadioButton(this).apply {
            id = View.generateViewId()
            text = "OpenSubsonic / Navidrome"
        }
        val rbJellyfin = android.widget.RadioButton(this).apply {
            id = View.generateViewId()
            text = "Jellyfin"
        }
        radioGroup.addView(rbOpenFolder)
        radioGroup.addView(rbSubsonic)
        radioGroup.addView(rbJellyfin)

        when (existing.serverType) {
            com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER -> radioGroup.check(rbOpenFolder.id)
            com.hiresia.audioplayer.streaming.MediaServerType.JELLYFIN -> radioGroup.check(rbJellyfin.id)
            else -> if (!existing.isConfigured) radioGroup.check(rbOpenFolder.id) else radioGroup.check(rbSubsonic.id)
        }

        val tvHint = TextView(this).apply {
            textSize = 12f
            setTextColor(scheme.muted)
            setPadding(0, (6 * d).toInt(), 0, (10 * d).toInt())
            text = tr(
                "Tambahkan 1 atau beberapa link folder/file Google Drive ('Siapa saja yang memiliki link') atau Folder URL terbuka.",
                "Add 1 or multiple Google Drive folder/file links ('Anyone with the link') or open Folder URLs."
            )
        }

        // Dynamic multi-field Google Drive / Open Folder link builder
        val driveFieldsWrapper = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val linksListContainer = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        data class LinkRowHolder(val row: android.widget.LinearLayout, val tvNum: TextView, val edit: EditText)
        val linkRows = mutableListOf<LinkRowHolder>()

        fun renumberLinkRows() {
            linkRows.forEachIndexed { idx, item ->
                item.tvNum.text = "${idx + 1}"
                item.edit.hint = tr("Link Google Drive / Folder #${idx + 1}", "Google Drive / Folder link #${idx + 1}")
            }
        }

        lateinit var addLinkRow: (String, Boolean) -> LinkRowHolder
        addLinkRow = { initialUrl: String, focus: Boolean ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_search_pill)
                backgroundTintList = ColorStateList.valueOf(scheme.surface2)
                setPadding((10 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    (46 * d).toInt()
                ).apply {
                    bottomMargin = (8 * d).toInt()
                }
            }

            val tvNum = TextView(this).apply {
                textSize = 11.5f
                fontFeatureSettings = "tnum"
                typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.NORMAL)
                setTextColor(scheme.muted)
                gravity = android.view.Gravity.CENTER
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (20 * d).toInt(),
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (4 * d).toInt()
                }
            }

            val etLink = EditText(this).apply {
                background = null
                setText(initialUrl)
                setTextColor(scheme.text)
                setHintTextColor(scheme.muted)
                textSize = 13f
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    1f
                )
            }

            val holder = LinkRowHolder(row, tvNum, etLink)

            val btnRowPaste = TextView(this).apply {
                text = tr("Tempel", "Paste")
                textSize = 11.5f
                typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.NORMAL)
                setTextColor(scheme.accent)
                setBackgroundResource(R.drawable.ripple_pill)
                gravity = android.view.Gravity.CENTER
                setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
                setOnClickListener {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim().orEmpty()
                    val pasted = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.parseMultipleUrls(clipText)
                    if (pasted.isEmpty()) {
                        Toast.makeText(
                            this@MainActivity,
                            tr("Clipboard tidak berisi link http/https", "Clipboard has no valid http/https link"),
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                    etLink.setText(pasted.first())
                    etLink.setSelection(etLink.text?.length ?: 0)
                    if (pasted.size > 1) {
                        val existingSet = linkRows.map { it.edit.text?.toString()?.trim().orEmpty() }.toMutableSet()
                        for (extraUrl in pasted.drop(1)) {
                            if (existingSet.add(extraUrl)) {
                                addLinkRow(extraUrl, false)
                            }
                        }
                    }
                }
            }

            val btnRowRemove = android.widget.ImageButton(this).apply {
                setImageResource(R.drawable.ic_close_white)
                setBackgroundResource(R.drawable.ripple_circle)
                imageTintList = ColorStateList.valueOf(scheme.muted)
                alpha = 0.72f
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val p = (8 * d).toInt()
                setPadding(p, p, p, p)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (32 * d).toInt(),
                    (32 * d).toInt()
                )
                contentDescription = tr("Hapus kolom", "Remove field")
                setOnClickListener {
                    if (linkRows.size > 1) {
                        linkRows.remove(holder)
                        linksListContainer.removeView(row)
                        renumberLinkRows()
                    } else {
                        etLink.setText("")
                    }
                }
            }

            row.addView(tvNum)
            row.addView(etLink)
            row.addView(btnRowPaste)
            row.addView(btnRowRemove)
            linksListContainer.addView(row)
            linkRows.add(holder)
            renumberLinkRows()
            if (focus) {
                etLink.requestFocus()
            }
            holder
        }

        // Seed columns from saved links (1 column per saved URL), or start with 1 empty column
        val initialDriveUrls = if (existing.serverType == com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER) {
            com.hiresia.audioplayer.streaming.OpenFolderStreamClient.parseMultipleUrls(existing.url)
        } else {
            emptyList()
        }
        if (initialDriveUrls.isNotEmpty()) {
            initialDriveUrls.forEach { addLinkRow(it, false) }
        } else {
            addLinkRow("", false)
        }

        val actionsRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * d).toInt()
                bottomMargin = (6 * d).toInt()
            }
        }

        val btnAddField = TextView(this).apply {
            text = tr("+ Tambah Kolom", "+ Add Field")
            textSize = 12.5f
            typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.NORMAL)
            setTextColor(scheme.text)
            setBackgroundResource(R.drawable.bg_pill_dark)
            backgroundTintList = ColorStateList.valueOf(scheme.surface2)
            foreground = ContextCompat.getDrawable(this@MainActivity, R.drawable.ripple_pill)
            gravity = android.view.Gravity.CENTER
            setPadding((14 * d).toInt(), (9 * d).toInt(), (14 * d).toInt(), (9 * d).toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = (6 * d).toInt()
            }
            setOnClickListener {
                addLinkRow("", true)
            }
        }

        val btnPasteNewRow = TextView(this).apply {
            text = tr("+ Dari Clipboard", "+ From Clipboard")
            textSize = 12.5f
            typeface = android.graphics.Typeface.create("sans-serif-bold", android.graphics.Typeface.NORMAL)
            setTextColor(scheme.onAccent)
            setBackgroundResource(R.drawable.bg_pill_lime)
            backgroundTintList = ColorStateList.valueOf(scheme.accent)
            foreground = ContextCompat.getDrawable(this@MainActivity, R.drawable.ripple_pill)
            gravity = android.view.Gravity.CENTER
            setPadding((14 * d).toInt(), (9 * d).toInt(), (14 * d).toInt(), (9 * d).toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = (6 * d).toInt()
            }
            setOnClickListener {
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim().orEmpty()
                val newUrls = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.parseMultipleUrls(clipText)
                if (newUrls.isEmpty()) {
                    Toast.makeText(
                        this@MainActivity,
                        tr("Clipboard tidak berisi link http/https", "Clipboard has no valid http/https link"),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                val existingSet = linkRows.map { it.edit.text?.toString()?.trim().orEmpty() }.filter { it.isNotEmpty() }.toMutableSet()
                var addedCount = 0
                for (u in newUrls) {
                    if (!existingSet.add(u)) continue
                    val emptyRow = linkRows.firstOrNull { it.edit.text?.toString()?.trim().isNullOrEmpty() }
                    if (emptyRow != null) {
                        emptyRow.edit.setText(u)
                        emptyRow.edit.setSelection(u.length)
                    } else {
                        addLinkRow(u, false)
                    }
                    addedCount++
                }
                Toast.makeText(
                    this@MainActivity,
                    if (addedCount > 0) tr("Ditambahkan $addedCount link (Total ${existingSet.size})", "Added $addedCount link(s) (Total ${existingSet.size})")
                    else tr("Link sudah ada di daftar", "Link already in the list"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        actionsRow.addView(btnAddField)
        actionsRow.addView(btnPasteNewRow)
        driveFieldsWrapper.addView(tvHint)
        driveFieldsWrapper.addView(linksListContainer)
        driveFieldsWrapper.addView(actionsRow)

        // Single-URL & Auth fields for Navidrome/Subsonic and Jellyfin
        val etUrl = EditText(this).apply {
            setText(if (existing.serverType != com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER) existing.url else "")
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val etUser = EditText(this).apply {
            hint = tr("Nama pengguna", "Username")
            setText(existing.username)
            setSingleLine()
        }
        val etPass = EditText(this).apply {
            hint = tr("Kata sandi", "Password")
            setText(existing.password)
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        fun updateFieldsForChecked(checkedId: Int) {
            when (checkedId) {
                rbOpenFolder.id -> {
                    driveFieldsWrapper.visibility = View.VISIBLE
                    etUrl.visibility = View.GONE
                    etUser.visibility = View.GONE
                    etPass.visibility = View.GONE
                }
                rbJellyfin.id -> {
                    driveFieldsWrapper.visibility = View.GONE
                    etUrl.visibility = View.VISIBLE
                    etUrl.hint = "URL Jellyfin (e.g. http://192.168.1.10:8096)"
                    etUser.visibility = View.VISIBLE
                    etPass.visibility = View.VISIBLE
                }
                else -> {
                    driveFieldsWrapper.visibility = View.GONE
                    etUrl.visibility = View.VISIBLE
                    etUrl.hint = "URL Server (e.g. http://192.168.1.10:4533)"
                    etUser.visibility = View.VISIBLE
                    etPass.visibility = View.VISIBLE
                }
            }
        }
        updateFieldsForChecked(radioGroup.checkedRadioButtonId)
        radioGroup.setOnCheckedChangeListener { _, checkedId -> updateFieldsForChecked(checkedId) }

        container.addView(radioGroup)
        container.addView(driveFieldsWrapper)
        container.addView(etUrl)
        container.addView(etUser)
        container.addView(etPass)

        val dialogScroll = android.widget.ScrollView(this).apply {
            addView(container)
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(tr("Hubungkan Server / Folder", "Connect Server / Folder"))
            .setView(dialogScroll)
            .setPositiveButton(tr("Hubungkan", "Connect")) { _, _ ->
                val url = etUrl.text?.toString()?.trim() ?: ""
                val user = etUser.text?.toString()?.trim() ?: ""
                val pass = etPass.text?.toString() ?: ""
                val checkedId = radioGroup.checkedRadioButtonId
                if (checkedId == rbOpenFolder.id) {
                    val combinedRaw = linkRows.mapNotNull { it.edit.text?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                        .joinToString("\n")
                    val parsedUrls = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.parseMultipleUrls(combinedRaw)
                    if (parsedUrls.isEmpty()) {
                        Toast.makeText(this, tr("Minimal 1 URL folder/file yang diawali http:// atau https://", "Enter at least 1 http:// or https:// folder/file URL"), Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    val normalizedUrls = parsedUrls.joinToString("\n")
                    streamBinding.pbServerLoading.visibility = View.VISIBLE
                    lifecycleScope.launch(Dispatchers.IO) {
                        val listRes = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.listFolder(normalizedUrls, forceRefresh = true)
                        withContext(Dispatchers.Main) {
                            streamBinding.pbServerLoading.visibility = View.GONE
                            listRes.onSuccess { listing ->
                                if (listing.tracks.isEmpty() && listing.subFolders.isEmpty()) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        tr(
                                            "Tidak ada file audio ditemukan. Pastikan folder berisi file FLAC/MP3/WAV/M4A dan aksesnya terbuka (Siapa saja yang memiliki link).",
                                            "No audio files found. Make sure the folder contains FLAC/MP3/WAV/M4A files and is set to 'Anyone with the link'."
                                        ),
                                        Toast.LENGTH_LONG
                                    ).show()
                                    return@onSuccess
                                }
                                val saved = com.hiresia.audioplayer.streaming.SubsonicServerConfig(
                                    url = normalizedUrls,
                                    serverName = listing.folderName,
                                    serverType = com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER
                                )
                                com.hiresia.audioplayer.streaming.StreamingRepository.saveSubsonicConfig(saved)
                                currentServerTracks = listing.tracks
                                serverTrackAdapter.updateTracks(listing.tracks)
                                updateServerAlbumsLayoutMode(foldersOnly = listing.tracks.isEmpty() && listing.subFolders.isNotEmpty())
                                serverAlbumAdapter.updateAlbums(listing.subFolders)
                                streamBinding.rvServerAlbums.visibility = if (listing.subFolders.isNotEmpty()) View.VISIBLE else View.GONE
                                streamBinding.rvServerTracks.visibility = if (listing.tracks.isNotEmpty()) View.VISIBLE else View.GONE
                                streamBinding.tvServerEmptyHint.visibility = View.GONE
                                selectStreamingSubTab(StreamingSubTab.SERVER)
                                val summary = when {
                                    listing.tracks.isNotEmpty() && listing.subFolders.isNotEmpty() ->
                                        tr("Terhubung: ${listing.tracks.size} lagu & ${listing.subFolders.size} folder", "Connected: ${listing.tracks.size} songs & ${listing.subFolders.size} folders")
                                    listing.tracks.isNotEmpty() ->
                                        tr("Terhubung: ${listing.tracks.size} lagu siap diputar", "Connected: ${listing.tracks.size} songs ready")
                                    else ->
                                        tr("Terhubung: ${listing.subFolders.size} subfolder ditemukan", "Connected: ${listing.subFolders.size} subfolders found")
                                }
                                Toast.makeText(this@MainActivity, summary, Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(
                                    this@MainActivity,
                                    tr("Gagal membuka folder: ${err.message}", "Failed to open folder: ${err.message}"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    return@setPositiveButton
                }

                val isJellyfin = checkedId == rbJellyfin.id
                if (url.isBlank() || user.isBlank()) {
                    Toast.makeText(this, tr("URL dan username wajib diisi", "Server URL and username are required"), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                streamBinding.pbServerLoading.visibility = View.VISIBLE
                lifecycleScope.launch(Dispatchers.IO) {
                    if (isJellyfin) {
                        val authRes = com.hiresia.audioplayer.streaming.JellyfinClient.authenticate(url, user, pass)
                        withContext(Dispatchers.Main) {
                            streamBinding.pbServerLoading.visibility = View.GONE
                            authRes.onSuccess { auth ->
                                val saved = com.hiresia.audioplayer.streaming.SubsonicServerConfig(
                                    url = url,
                                    username = user,
                                    password = pass,
                                    serverName = auth.serverName,
                                    serverType = com.hiresia.audioplayer.streaming.MediaServerType.JELLYFIN,
                                    accessToken = auth.accessToken,
                                    userId = auth.userId
                                )
                                com.hiresia.audioplayer.streaming.StreamingRepository.saveSubsonicConfig(saved)
                                currentServerTracks = emptyList()
                                selectStreamingSubTab(StreamingSubTab.SERVER)
                                Toast.makeText(
                                    this@MainActivity,
                                    tr("Terhubung ke ${auth.serverName}", "Connected to ${auth.serverName}"),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure { err ->
                                Toast.makeText(
                                    this@MainActivity,
                                    tr("Gagal terhubung Jellyfin: ${err.message}", "Jellyfin connection failed: ${err.message}"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    } else {
                        val candidate = com.hiresia.audioplayer.streaming.SubsonicServerConfig(
                            url = url,
                            username = user,
                            password = pass,
                            serverType = com.hiresia.audioplayer.streaming.MediaServerType.OPENSUBSONIC
                        )
                        val pingRes = com.hiresia.audioplayer.streaming.OpenSubsonicClient.ping(candidate)
                        withContext(Dispatchers.Main) {
                            streamBinding.pbServerLoading.visibility = View.GONE
                            pingRes.onSuccess { info ->
                                val saved = candidate.copy(serverName = info.ifBlank { "OpenSubsonic" })
                                com.hiresia.audioplayer.streaming.StreamingRepository.saveSubsonicConfig(saved)
                                currentServerTracks = emptyList()
                                selectStreamingSubTab(StreamingSubTab.SERVER)
                                Toast.makeText(
                                    this@MainActivity,
                                    tr("Terhubung ke $info", "Connected to $info"),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure { err ->
                                Toast.makeText(
                                    this@MainActivity,
                                    tr("Gagal terhubung: ${err.message}", "Connection failed: ${err.message}"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(tr("Batal", "Cancel"), null)

        if (existing.isConfigured) {
            builder.setNeutralButton(tr("Putuskan", "Disconnect")) { _, _ ->
                com.hiresia.audioplayer.streaming.StreamingRepository.clearSubsonicConfig()
                currentServerTracks = emptyList()
                serverTrackAdapter.updateTracks(emptyList())
                serverAlbumAdapter.updateAlbums(emptyList())
                refreshServerStatusUi()
            }
        }
        builder.show()
    }

    private fun updateServerAlbumsLayoutMode(foldersOnly: Boolean) {
        val d = resources.displayMetrics.density
        if (foldersOnly) {
            if (streamBinding.rvServerAlbums.layoutManager !is GridLayoutManager) {
                streamBinding.rvServerAlbums.layoutManager = GridLayoutManager(this, 2)
                serverAlbumAdapter = StreamingAlbumAdapter(emptyList(), isGridMode = true) { album ->
                    openStreamAlbumDetail(album)
                }
                streamBinding.rvServerAlbums.adapter = serverAlbumAdapter
                val pad = (14 * d).toInt()
                streamBinding.rvServerAlbums.setPadding(pad, 0, pad, 0)
            }
        } else {
            val cur = streamBinding.rvServerAlbums.layoutManager
            if (cur is GridLayoutManager || cur == null) {
                streamBinding.rvServerAlbums.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
                serverAlbumAdapter = StreamingAlbumAdapter(emptyList(), isGridMode = false) { album ->
                    openStreamAlbumDetail(album)
                }
                streamBinding.rvServerAlbums.adapter = serverAlbumAdapter
                streamBinding.rvServerAlbums.setPadding((20 * d).toInt(), 0, (8 * d).toInt(), 0)
            }
        }
    }

    private fun loadServerSongs(query: String) {
        val cfg = com.hiresia.audioplayer.streaming.StreamingRepository.getSubsonicConfig()
        if (!cfg.isConfigured) return
        streamBinding.pbServerLoading.visibility = View.VISIBLE
        streamBinding.tvServerEmptyHint.visibility = View.GONE
        if (cfg.serverType == com.hiresia.audioplayer.streaming.MediaServerType.OPEN_FOLDER) {
            lifecycleScope.launch(Dispatchers.IO) {
                val res = com.hiresia.audioplayer.streaming.OpenFolderStreamClient.listFolder(
                    folderUrl = cfg.url,
                    username = cfg.username,
                    password = cfg.password,
                    queryFilter = query
                )
                withContext(Dispatchers.Main) {
                    streamBinding.pbServerLoading.visibility = View.GONE
                    res.onSuccess { listing ->
                        currentServerTracks = listing.tracks
                        serverTrackAdapter.updateTracks(listing.tracks)
                        updateServerAlbumsLayoutMode(foldersOnly = listing.tracks.isEmpty() && listing.subFolders.isNotEmpty())
                        serverAlbumAdapter.updateAlbums(listing.subFolders)
                        streamBinding.rvServerAlbums.visibility = if (listing.subFolders.isNotEmpty()) View.VISIBLE else View.GONE
                        if (listing.tracks.isEmpty() && listing.subFolders.isEmpty()) {
                            streamBinding.rvServerTracks.visibility = View.GONE
                            streamBinding.tvServerEmptyHint.text = tr("Tidak ada file audio ditemukan di folder ini.", "No audio files found in this folder.")
                            streamBinding.tvServerEmptyHint.visibility = View.VISIBLE
                        } else {
                            streamBinding.tvServerEmptyHint.visibility = View.GONE
                            streamBinding.rvServerTracks.visibility = if (listing.tracks.isNotEmpty()) View.VISIBLE else View.GONE
                        }
                    }.onFailure { err ->
                        streamBinding.rvServerTracks.visibility = View.GONE
                        streamBinding.tvServerEmptyHint.text = tr("Gagal membuka folder: ${err.message}", "Failed to open folder: ${err.message}")
                        streamBinding.tvServerEmptyHint.visibility = View.VISIBLE
                    }
                }
            }
            return
        }
        val isJellyfin = cfg.serverType == com.hiresia.audioplayer.streaming.MediaServerType.JELLYFIN
        lifecycleScope.launch(Dispatchers.IO) {
            supervisorScope {
                val songsDef = async {
                    if (isJellyfin) {
                        com.hiresia.audioplayer.streaming.JellyfinClient.getSongs(cfg, query, 40)
                    } else if (query.isBlank()) {
                        com.hiresia.audioplayer.streaming.OpenSubsonicClient.getRandomSongs(cfg, 40)
                            .map { list -> list.map { it.toAudioTrack() } }
                    } else {
                        com.hiresia.audioplayer.streaming.OpenSubsonicClient.searchSongs(cfg, query, 40)
                            .map { list -> list.map { it.toAudioTrack() } }
                    }
                }
                val albumsDef = if (query.isBlank()) {
                    async {
                        if (isJellyfin) {
                            com.hiresia.audioplayer.streaming.JellyfinClient.getAlbums(cfg, 16)
                        } else {
                            com.hiresia.audioplayer.streaming.OpenSubsonicClient.getAlbums(cfg, "newest", 16)
                                .map { list ->
                                    list.map {
                                        com.hiresia.audioplayer.streaming.StreamingAlbum(
                                            id = it.id,
                                            title = it.title,
                                            artist = it.artist,
                                            coverUrl = it.coverArtUrl,
                                            badge = "SERVER RAW",
                                            source = com.hiresia.audioplayer.streaming.StreamingAlbumSource.SUBSONIC
                                        )
                                    }
                                }
                        }
                    }
                } else null

                val res = songsDef.await()
                val mappedAlbums = albumsDef?.await()?.getOrDefault(emptyList()) ?: emptyList()

                withContext(Dispatchers.Main) {
                    streamBinding.pbServerLoading.visibility = View.GONE
                    if (mappedAlbums.isNotEmpty()) {
                        updateServerAlbumsLayoutMode(foldersOnly = false)
                        serverAlbumAdapter.updateAlbums(mappedAlbums)
                        streamBinding.rvServerAlbums.visibility = View.VISIBLE
                    } else if (query.isNotBlank()) {
                        streamBinding.rvServerAlbums.visibility = View.GONE
                    }

                    res.onSuccess { tracks ->
                        currentServerTracks = tracks
                        serverTrackAdapter.updateTracks(currentServerTracks)
                        if (currentServerTracks.isEmpty()) {
                            streamBinding.rvServerTracks.visibility = View.GONE
                            streamBinding.tvServerEmptyHint.text = tr("Tidak ada lagu ditemukan di server.", "No songs found on server.")
                            streamBinding.tvServerEmptyHint.visibility = View.VISIBLE
                        } else {
                            streamBinding.tvServerEmptyHint.visibility = View.GONE
                            streamBinding.rvServerTracks.visibility = View.VISIBLE
                        }
                    }.onFailure { err ->
                        streamBinding.rvServerTracks.visibility = View.GONE
                        streamBinding.tvServerEmptyHint.text = tr("Gagal memuat dari server: ${err.message}", "Failed to load from server: ${err.message}")
                        streamBinding.tvServerEmptyHint.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /* -------------------------------------------------------------
     * Library Screen (Page 2) Filters & Tabs
     * ------------------------------------------------------------- */
    private fun setupLibraryTabs() {
        binding.btnLibrarySettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnTambahFolderPill.setOnClickListener {
            openAudioFolderLauncher.launch(null)
        }

        binding.chipTabLagu.setOnClickListener { selectLibraryTab(LibraryTab.LAGU) }
        binding.chipTabAlbum.setOnClickListener { selectLibraryTab(LibraryTab.ALBUM) }
        binding.chipTabArtis.setOnClickListener { selectLibraryTab(LibraryTab.ARTIS) }
        binding.chipTabFolder.setOnClickListener { selectLibraryTab(LibraryTab.FOLDER) }
    }

    private fun selectLibraryTab(tab: LibraryTab) {
        currentLibraryTab = tab
        val scheme = AudioSettingsRepository.getCurrentScheme()

        val pillLime = ContextCompat.getDrawable(this, R.drawable.bg_pill_lime)
        val pillDark = ContextCompat.getDrawable(this, R.drawable.bg_pill_dark)
        val selBg = ColorStateList.valueOf(scheme.accent)
        val unselBg = ColorStateList.valueOf(scheme.surface2)
        val selText = scheme.onAccent
        val unselText = scheme.text

        binding.chipTabLagu.background = if (tab == LibraryTab.LAGU) pillLime else pillDark
        binding.chipTabLagu.backgroundTintList = if (tab == LibraryTab.LAGU) selBg else unselBg
        binding.chipTabLagu.setTextColor(if (tab == LibraryTab.LAGU) selText else unselText)

        binding.chipTabAlbum.background = if (tab == LibraryTab.ALBUM) pillLime else pillDark
        binding.chipTabAlbum.backgroundTintList = if (tab == LibraryTab.ALBUM) selBg else unselBg
        binding.chipTabAlbum.setTextColor(if (tab == LibraryTab.ALBUM) selText else unselText)

        binding.chipTabArtis.background = if (tab == LibraryTab.ARTIS) pillLime else pillDark
        binding.chipTabArtis.backgroundTintList = if (tab == LibraryTab.ARTIS) selBg else unselBg
        binding.chipTabArtis.setTextColor(if (tab == LibraryTab.ARTIS) selText else unselText)

        binding.chipTabFolder.background = if (tab == LibraryTab.FOLDER) pillLime else pillDark
        binding.chipTabFolder.backgroundTintList = if (tab == LibraryTab.FOLDER) selBg else unselBg
        binding.chipTabFolder.setTextColor(if (tab == LibraryTab.FOLDER) selText else unselText)

        binding.layoutFolderNavHeader.visibility = if (tab == LibraryTab.FOLDER && currentFolderPath != "ROOT" && currentFolderPath.isNotEmpty()) View.VISIBLE else View.GONE

        refreshLibraryView()
    }

    private fun refreshLibraryView() {
        when (currentLibraryTab) {
            LibraryTab.LAGU -> {
                if (binding.rvTracks.adapter !== trackAdapter) {
                    binding.rvTracks.layoutManager = LinearLayoutManager(this)
                    binding.rvTracks.adapter = trackAdapter
                }
                val q = binding.etLibrarySearch.text?.toString()?.trim() ?: ""
                val filtered = if (q.isEmpty()) allTracks else allTracks.filter {
                    it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true)
                }
                trackAdapter.updateTracks(filtered)
            }
            LibraryTab.ALBUM -> {
                if (binding.rvTracks.adapter !== albumAdapter) {
                    binding.rvTracks.layoutManager = GridLayoutManager(this, 2)
                    binding.rvTracks.adapter = albumAdapter
                }
                val albums = MediaRepository.getAlbums(allTracks)
                albumAdapter.updateAlbums(albums)
            }
            LibraryTab.ARTIS -> {
                if (binding.rvTracks.adapter !== artistAdapter) {
                    binding.rvTracks.layoutManager = LinearLayoutManager(this)
                    binding.rvTracks.adapter = artistAdapter
                }
                val artists = MediaRepository.getArtists(allTracks)
                artistAdapter.updateArtists(artists)
            }
            LibraryTab.FOLDER -> {
                if (binding.rvTracks.adapter !== folderAdapter) {
                    binding.rvTracks.layoutManager = LinearLayoutManager(this)
                    binding.rvTracks.adapter = folderAdapter
                }
                loadFolderItems()
            }
        }
    }

    /* -------------------------------------------------------------
     * Adapters Setup
     * ------------------------------------------------------------- */
    private fun setupAdapters() {
        trackAdapter = TrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, track ->
                val allList = if (allTracks.isNotEmpty()) allTracks else trackAdapter.getTracks()
                val remaining = allList.filter { it.id != track.id }.shuffled()
                val randomizedQueue = ArrayList<AudioTrack>(remaining.size + 1).apply {
                    add(track)
                    addAll(remaining)
                }
                AudioPlayerController.setPlaylist(randomizedQueue, 0, autoPlay = true, groupName = "Pustaka")
                trackAdapter.setSelectedTrackId(track.id)
            },
            onTrackLongClick = { index, track ->
                showTrackOptionsDialog(index, track)
                true
            }
        )
        binding.rvTracks.setHasFixedSize(true)
        binding.rvTracks.itemAnimator = null
        binding.rvTracks.setItemViewCacheSize(24)

        searchAdapter = TrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, track ->
                val allList = if (allTracks.isNotEmpty()) allTracks else searchAdapter.getTracks()
                val remaining = allList.filter { it.id != track.id }.shuffled()
                val randomizedQueue = ArrayList<AudioTrack>(remaining.size + 1).apply {
                    add(track)
                    addAll(remaining)
                }
                AudioPlayerController.setPlaylist(randomizedQueue, 0, autoPlay = true, groupName = "Pencarian")
                searchAdapter.setSelectedTrackId(track.id)
            },
            onTrackLongClick = { index, track ->
                showTrackOptionsDialog(index, track)
                true
            }
        )
        binding.rvSearchResults.layoutManager = LinearLayoutManager(this)
        binding.rvSearchResults.setHasFixedSize(true)
        binding.rvSearchResults.itemAnimator = null
        binding.rvSearchResults.setItemViewCacheSize(20)
        binding.rvSearchResults.adapter = searchAdapter

        liveLyricsAdapter = LiveLyricsAdapter { lyric ->
            AudioPlayerController.seekTo(lyric.timeMs)
        }
        binding.rvLiveLyrics.layoutManager = LinearLayoutManager(this)
        binding.rvLiveLyrics.adapter = liveLyricsAdapter

        albumAdapter = AlbumAdapter(emptyList()) { album ->
            selectLibraryTab(LibraryTab.LAGU)
            val albumTracks = allTracks.filter { it.album.equals(album.title, ignoreCase = true) }
            trackAdapter.updateTracks(albumTracks)
            if (albumTracks.isNotEmpty()) {
                AudioPlayerController.setPlaylist(albumTracks, 0)
            }
        }

        artistAdapter = ArtistAdapter(emptyList()) { artist ->
            selectLibraryTab(LibraryTab.LAGU)
            val artistTracks = allTracks.filter { it.artist.equals(artist.name, ignoreCase = true) }
            trackAdapter.updateTracks(artistTracks)
            if (artistTracks.isNotEmpty()) {
                AudioPlayerController.setPlaylist(artistTracks, 0)
            }
        }

        folderAdapter = FolderAdapter(
            items = emptyList(),
            onItemClick = { item ->
                if (item.isDirectory) {
                    navigateIntoFolder(item.path)
                } else if (item.audioTrack != null) {
                    val folderTracks = folderAdapter.getItems().mapNotNull { it.audioTrack }
                    val idx = folderTracks.indexOfFirst { it.path == item.audioTrack.path }
                    if (idx != -1 && folderTracks.isNotEmpty()) {
                        AudioPlayerController.setPlaylist(folderTracks, idx)
                    } else {
                        val allIdx = allTracks.indexOfFirst { it.path == item.audioTrack.path }
                        AudioPlayerController.setPlaylist(allTracks, if (allIdx != -1) allIdx else 0)
                    }
                }
            },
            onActionClick = { item ->
                showFolderItemOptionsMenu(item)
            },
            onItemLongClick = { item ->
                showFolderItemOptionsMenu(item)
                true
            }
        )

        playlistAdapter = PlaylistAdapter(
            playlists = emptyList(),
            onPlaylistClick = { playlist ->
                openPlaylistDetail(playlist)
            },
            onPlaylistLongClick = { playlist ->
                showPlaylistOptionsMenu(playlist)
                true
            }
        )
        binding.rvPlaylists.layoutManager = GridLayoutManager(this, 2)
        binding.rvPlaylists.adapter = playlistAdapter

        playlistTrackAdapter = TrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, track ->
                val list = playlistTrackAdapter.getTracks()
                val plName = currentOpenedPlaylist?.name ?: currentOpenedCollectionTitle ?: "Playlist"
                val plId = currentOpenedPlaylist?.id
                AudioPlayerController.setPlaylist(list, index, groupName = plName, playlistId = plId)
                playlistTrackAdapter.setSelectedTrackId(track.id)
            },
            onTrackLongClick = { index, track ->
                if (currentOpenedPlaylist != null) {
                    showPlaylistTrackOptionsMenu(index, track)
                } else {
                    showTrackOptionsDialog(index, track)
                }
                true
            }
        )
        binding.rvPlaylistTracks.layoutManager = LinearLayoutManager(this)
        binding.rvPlaylistTracks.adapter = playlistTrackAdapter

        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = trackAdapter

        likedAdapter = LikedTrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, track ->
                val list = likedAdapter.getTracks()
                AudioPlayerController.setPlaylist(list, index, groupName = tr("Disukai", "Liked Songs"))
            },
            onLikeClick = { track ->
                val newLiked = !track.isLiked
                lifecycleScope.launch(Dispatchers.IO) {
                    val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                    db.setTrackLiked(track.id, newLiked)
                    allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
                    val liked = db.getLikedTracks()
                    withContext(Dispatchers.Main) {
                        likedAdapter.updateTracks(liked)
                        binding.tvDisukaiCount.text = AppLanguageManager.formatSongsCount(liked.size)
                        binding.layoutDisukaiEmpty.visibility = if (liked.isEmpty()) View.VISIBLE else View.GONE
                        binding.rvDisukaiTracks.visibility = if (liked.isEmpty()) View.GONE else View.VISIBLE
                        refreshLibraryView()
                    }
                }
            },
            onTrackLongClick = { index, track ->
                showTrackOptionsDialog(index, track)
            }
        )
        binding.rvDisukaiTracks.layoutManager = LinearLayoutManager(this)
        binding.rvDisukaiTracks.adapter = likedAdapter

        recentTrackAdapter = RecentTrackAdapter(
            tracks = emptyList(),
            onTrackClick = { index, track ->
                val list = recentTrackAdapter.getTracks()
                AudioPlayerController.setPlaylist(list, index, groupName = tr("Terakhir", "Recent"))
            },
            onTrackLongClick = { index, track ->
                showTrackOptionsDialog(index, track)
            }
        )
        binding.rvTerakhirTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTerakhirTracks.adapter = recentTrackAdapter

        // Home Page 1 Horizontal Carousels (Terakhir diputar, Album, Artis)
        homeRecentCarouselAdapter = HomeRecentCarouselAdapter(emptyList()) { _, track ->
            val allList = if (allTracks.isNotEmpty()) allTracks else listOf(track)
            val remaining = allList.filter { it.id != track.id }
            val queue = ArrayList<AudioTrack>(remaining.size + 1).apply {
                add(track)
                addAll(remaining)
            }
            AudioPlayerController.setPlaylist(queue, 0, autoPlay = true, groupName = tr("Terakhir diputar", "Recently Played"))
        }
        binding.rvHomeRecent.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvHomeRecent.adapter = homeRecentCarouselAdapter

        homeAlbumCarouselAdapter = HomeAlbumCarouselAdapter(emptyList()) { album ->
            val albumTracks = allTracks.filter { it.album.equals(album.title, ignoreCase = true) }
            openCollectionDetail(
                title = album.title,
                subtitlePrefix = album.artist.ifBlank { tr("Album", "Album") },
                coverUri = album.albumArtUri,
                tracks = albumTracks
            )
        }
        binding.rvHomeAlbums.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvHomeAlbums.adapter = homeAlbumCarouselAdapter

        homeArtistCarouselAdapter = HomeArtistCarouselAdapter(emptyList()) { artist ->
            val artistTracks = allTracks.filter { it.artist.equals(artist.name, ignoreCase = true) }
            val dispName = if (artist.name.equals("Unknown Artist", true)) tr("Tidak diketahui", "Unknown") else artist.name
            openCollectionDetail(
                title = dispName,
                subtitlePrefix = AppLanguageManager.formatAlbumsCount(artist.albumCount),
                coverUri = artist.albumArtUri,
                tracks = artistTracks
            )
        }
        binding.rvHomeArtists.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvHomeArtists.adapter = homeArtistCarouselAdapter
    }

    private fun startHeroAutoSlideTimer() {
        heroAutoSlideJob?.cancel()
        heroAutoSlideJob = lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(7000L)
                if (currentNavTab == MainNavTab.BERANDA &&
                    binding.viewHome.visibility == View.VISIBLE &&
                    binding.layoutNowPlayingSheet.visibility != View.VISIBLE &&
                    allTracks.size > 1
                ) {
                    val randomDir = if ((0..1).random() == 0) 1 else -1
                    pickAndShowRandomHeroTrack(animateDirection = randomDir)
                }
            }
        }
    }

    private fun updateHomeGreeting() {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when (hour) {
            in 4..10 -> tr("Selamat pagi", "Good morning")
            in 11..14 -> tr("Selamat siang", "Good afternoon")
            in 15..17 -> tr("Selamat sore", "Good evening")
            else -> tr("Selamat malam", "Good evening")
        }
        binding.tvHomeGreeting.text = greeting
    }

    private fun pickAndShowRandomHeroTrack(animateDirection: Int = 1) {
        if (allTracks.isEmpty()) {
            bindHeroMixTrackUi(null, animateDirection = 0)
            return
        }
        val candidates = if (allTracks.size > 1 && currentHeroTrack != null) {
            allTracks.filter { it.id != currentHeroTrack?.id }
        } else {
            allTracks
        }
        val chosen = candidates.randomOrNull() ?: allTracks.firstOrNull()
        currentHeroTrack = chosen
        bindHeroMixTrackUi(chosen, animateDirection)
        if (chosen != null && chosen.albumArtUri == null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val hydrated = MediaRepository.ensureTrackArtwork(chosen)
                if (hydrated.albumArtUri != null) {
                    withContext(Dispatchers.Main) {
                        if (currentHeroTrack?.id == hydrated.id) {
                            currentHeroTrack = hydrated
                            bindHeroMixTrackUi(hydrated, animateDirection = 0)
                        }
                    }
                }
            }
        }
    }

    private fun bindHeroMixTrackUi(track: AudioTrack?, animateDirection: Int = 0) {
        val placeholderRes = AudioSettingsRepository.getDefaultCoverResId()
        val applyContent = {
            if (track != null) {
                binding.tvHeroMixTitle.text = track.title
                val artistClean = if (track.artist.equals("Unknown Artist", true) || track.artist.isBlank()) tr("Tidak diketahui", "Unknown") else track.artist
                val albumClean = if (track.album.equals("Unknown Album", true) || track.album.isBlank()) "" else " · ${track.album}"
                binding.tvHeroMixArtists.text = "$artistClean$albumClean"

                if (track.albumArtUri != null) {
                    Glide.with(this)
                        .load(track.albumArtUri)
                        .centerCrop()
                        .placeholder(placeholderRes)
                        .error(placeholderRes)
                        .into(binding.ivHeroMixBgCover)
                } else {
                    Glide.with(this)
                        .load(placeholderRes)
                        .centerCrop()
                        .into(binding.ivHeroMixBgCover)
                }
            } else {
                binding.tvHeroMixTitle.text = tr("Belum Ada Lagu", "No Songs Yet")
                binding.tvHeroMixArtists.text = tr("Pindai folder musik di Pustaka untuk memulai", "Scan a music folder in Library to get started")
                Glide.with(this)
                    .load(placeholderRes)
                    .centerCrop()
                    .into(binding.ivHeroMixBgCover)
            }
        }

        if (animateDirection != 0) {
            val slideDistance = 72f * resources.displayMetrics.density
            val slideOutX = if (animateDirection > 0) -slideDistance else slideDistance
            val slideInX = if (animateDirection > 0) slideDistance else -slideDistance
            binding.layoutHeroMixInner.animate().cancel()
            binding.layoutHeroMixInner.animate()
                .alpha(0.15f)
                .translationX(slideOutX)
                .setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    applyContent()
                    binding.layoutHeroMixInner.translationX = slideInX
                    binding.layoutHeroMixInner.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(240)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }
                .start()
        } else {
            applyContent()
        }
    }

    private fun refreshHomeCarousels() {
        updateHomeGreeting()
        lifecycleScope.launch(Dispatchers.IO) {
            if (allTracks.isNotEmpty() && allTracks.take(40).any { it.albumArtUri == null }) {
                allTracks = allTracks.mapIndexed { idx, tr ->
                    if (idx < 40 && tr.albumArtUri == null) MediaRepository.ensureTrackArtwork(tr) else tr
                }
            }
            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
            val rawRecents = db.getRecentlyPlayedTracks(500).ifEmpty { allTracks }
            val recents = rawRecents.mapIndexed { idx, tr ->
                if (idx < 30 && tr.albumArtUri == null) MediaRepository.ensureTrackArtwork(tr) else tr
            }
            val albums = MediaRepository.getAlbums(allTracks)
            val artists = MediaRepository.getArtists(allTracks)
            val likedCount = db.getLikedTracks().size

            if (currentHeroTrack == null && allTracks.isNotEmpty()) {
                currentHeroTrack = MediaRepository.ensureTrackArtwork(allTracks.random())
            } else if (currentHeroTrack != null && currentHeroTrack?.albumArtUri == null) {
                currentHeroTrack = MediaRepository.ensureTrackArtwork(currentHeroTrack!!)
            }

            withContext(Dispatchers.Main) {
                binding.tvQuickDisukaiSub.text = AppLanguageManager.formatSongsCount(likedCount)
                bindHeroMixTrackUi(currentHeroTrack, animateDirection = 0)
                homeRecentCarouselAdapter.updateTracks(recents)
                homeAlbumCarouselAdapter.updateAlbums(albums)
                homeArtistCarouselAdapter.updateArtists(artists)
            }
        }
    }

    /* -------------------------------------------------------------
     * Folder Hierarchy Browsing Controls (Single-Press Back Stack)
     * ------------------------------------------------------------- */
    private fun navigateIntoFolder(targetPath: String) {
        if (targetPath.isBlank() || targetPath == currentFolderPath) return
        folderBackStack.addLast(currentFolderPath)
        currentFolderPath = targetPath
        loadFolderItems()
    }

    private fun navigateFolderUp(): Boolean {
        if (currentFolderPath == "ROOT" || currentFolderPath.isEmpty()) {
            folderBackStack.clear()
            return false
        }
        currentFolderPath = if (folderBackStack.isNotEmpty()) {
            folderBackStack.removeLast()
        } else {
            "ROOT"
        }
        loadFolderItems()
        return true
    }

    private fun setupFolderControls() {
        val backAction: (View) -> Unit = {
            if (!navigateFolderUp()) {
                Toast.makeText(this, "Sudah berada di folder teratas", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnFolderUp.setOnClickListener(backAction)
        binding.btnFolderBackRow.setOnClickListener(backAction)
    }

    private fun loadFolderItems() {
        val inSubfolder = (currentFolderPath != "ROOT" && currentFolderPath.isNotEmpty())
        binding.layoutFolderNavHeader.visibility = if (inSubfolder) View.VISIBLE else View.GONE
        binding.tvFolderCurrentName.text = if (inSubfolder) {
            File(currentFolderPath).name.ifBlank { currentFolderPath }
        } else ""
        lifecycleScope.launch(Dispatchers.IO) {
            val items = MediaRepository.getFolderItems(
                this@MainActivity,
                currentFolderPath,
                allTracks,
                currentFolderSortOrder
            )
            withContext(Dispatchers.Main) {
                folderAdapter.updateItems(items)
            }
        }
    }

    /* -------------------------------------------------------------
     * Queue (Antrean) Screen Interactions (Page 4, 5, 6 in PDF)
     * ------------------------------------------------------------- */
    private fun setupQueueInteractions() {
        queueGroupAdapter = QueueGroupAdapter(
            groups = emptyList(),
            onTrackClick = { group, trackIndex, track ->
                QueueManager.playTrackInGroup(group.id, trackIndex)
            },
            onRemoveTrack = { group, trackIndex, track ->
                QueueManager.removeTrack(group.id, trackIndex)
            },
            onGroupMenuClick = { group, anchor ->
                val popup = PopupMenu(this, anchor)
                val removeLabel = tr("Hapus grup", "Remove group")
                popup.menu.add(removeLabel)
                popup.setOnMenuItemClickListener { item ->
                    if (item.title == removeLabel) {
                        QueueManager.removeGroup(group.id)
                        Toast.makeText(this, tr("Grup '${group.name}' dihapus dari antrean", "Group '${group.name}' removed from queue"), Toast.LENGTH_SHORT).show()
                        true
                    } else false
                }
                popup.show()
            },
            onAddSongToGroupClick = { _ ->
                val options = arrayOf(
                    tr("Lagu Lokal dari Pustaka", "Local Songs from Library"),
                    tr("Cari & Tambah Stream Online", "Search & Add Online Stream")
                )
                MaterialAlertDialogBuilder(this)
                    .setTitle(tr("Tambah Lagu ke Antrean", "Add Songs to Queue"))
                    .setItems(options) { _, which ->
                        if (which == 0) {
                            showSelectTracksDialog { selectedTracks ->
                                QueueManager.addCustomTracks(selectedTracks)
                                refreshQueueView()
                                Toast.makeText(this, tr("${selectedTracks.size} lagu ditambahkan ke antrean", "${selectedTracks.size} songs added to queue"), Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            showAddStreamToQueueBottomSheet()
                        }
                    }
                    .show()
            },
            onToggleExpand = { group ->
                QueueManager.toggleGroupExpanded(group.id)
            }
        )

        binding.rvQueueGroups.layoutManager = LinearLayoutManager(this)
        binding.rvQueueGroups.itemAnimator = null
        binding.rvQueueGroups.setItemViewCacheSize(8)
        binding.rvQueueGroups.adapter = queueGroupAdapter
        queueGroupAdapter.attachToRecyclerView(binding.rvQueueGroups, binding.scrollQueueContent)

        binding.btnBackQueue.setOnClickListener {
            switchNavTab(MainNavTab.BERANDA)
        }

        binding.btnClearAllQueue.setOnClickListener {
            if (QueueManager.groups.value.isEmpty()) {
                Toast.makeText(this, "Antrean sudah kosong", Toast.LENGTH_SHORT).show()
            } else {
                QueueManager.clearQueue()
                Toast.makeText(this, "Antrean telah dikosongkan", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnHeaderAddQueue.setOnClickListener {
            showAddQueueBottomSheet()
        }

        binding.btnBottomAddQueue.setOnClickListener {
            showAddQueueBottomSheet()
        }

        binding.cardNowPlayingQueue.setOnClickListener {
            showNowPlayingSheet()
        }

        // Live observation of queue groups and playing track
        lifecycleScope.launch {
            QueueManager.groups.collect {
                if (currentNavTab == MainNavTab.ANTREAN && !queueGroupAdapter.isDragging) {
                    refreshQueueView()
                }
            }
        }
        lifecycleScope.launch {
            QueueManager.currentTrack.collect {
                if (currentNavTab == MainNavTab.ANTREAN && !queueGroupAdapter.isDragging) {
                    refreshQueueView()
                }
            }
        }
    }

    private var lastQueueNowPlayingTrackId: Long = -1L
    private var lastQueueNowPlayingOrigin: String = ""

    private fun refreshQueueView() {
        val groups = QueueManager.groups.value
        val currentTrack = QueueManager.currentTrack.value ?: AudioPlayerController.playbackState.value.currentTrack

        val isEmpty = groups.isEmpty() && currentTrack == null

        if (isEmpty) {
            lastQueueNowPlayingTrackId = -1L
            binding.layoutQueueEmpty.visibility = View.VISIBLE
            binding.scrollQueueContent.visibility = View.GONE
        } else {
            binding.layoutQueueEmpty.visibility = View.GONE
            binding.scrollQueueContent.visibility = View.VISIBLE

            // Current playing card (only rebind cover & marquee when track or origin actually changes)
            if (currentTrack != null) {
                binding.tvHeaderNowPlayingQueue.visibility = View.VISIBLE
                binding.cardNowPlayingQueue.visibility = View.VISIBLE
                if (lastQueueNowPlayingTrackId != currentTrack.id || lastQueueNowPlayingOrigin != currentTrack.originGroupName) {
                    lastQueueNowPlayingTrackId = currentTrack.id
                    lastQueueNowPlayingOrigin = currentTrack.originGroupName
                    binding.tvQueueNowPlayingTitle.text = currentTrack.title
                    binding.tvQueueNowPlayingTitle.restartMarquee()
                    val originStr = if (currentTrack.originGroupName.isNotEmpty()) {
                        val dispOrigin = AppLanguageManager.translateString(currentTrack.originGroupName)
                        tr(" · dari $dispOrigin", " · from $dispOrigin")
                    } else ""
                    binding.tvQueueNowPlayingSubtitle.text = "${currentTrack.artist}$originStr"

                    val placeholder = AudioSettingsRepository.getDefaultCoverResId()
                    if (currentTrack.albumArtUri != null) {
                        Glide.with(this)
                            .load(currentTrack.albumArtUri)
                            .override(128, 128)
                            .dontAnimate()
                            .placeholder(placeholder)
                            .error(placeholder)
                            .into(binding.ivQueueNowPlayingThumb)
                    } else {
                        binding.ivQueueNowPlayingThumb.setImageResource(placeholder)
                    }
                }
            } else {
                lastQueueNowPlayingTrackId = -1L
                binding.tvHeaderNowPlayingQueue.visibility = View.GONE
                binding.cardNowPlayingQueue.visibility = View.GONE
            }

            // Next section and groups
            binding.tvHeaderNextQueue.visibility = if (groups.isNotEmpty()) View.VISIBLE else View.GONE
            if (binding.rvQueueGroups.childCount == 0 && groups.isNotEmpty()) {
                binding.rvQueueGroups.post {
                    if (!queueGroupAdapter.isDragging) {
                        queueGroupAdapter.updateGroups(QueueManager.groups.value)
                    }
                }
            } else {
                queueGroupAdapter.updateGroups(groups)
            }
        }
    }

    private fun showAddQueueBottomSheet() {
        val dialog = BottomSheetDialog(this, R.style.Theme_Hiresia)
        val sheetBinding = BottomSheetAddQueueBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        val scheme = AudioSettingsRepository.getCurrentScheme()
        val cslAccent = ColorStateList.valueOf(scheme.accent)
        val cslOnAccent = ColorStateList.valueOf(scheme.onAccent)

        sheetBinding.root.backgroundTintList = ColorStateList.valueOf(scheme.surface)
        sheetBinding.tvSheetTitle.setTextColor(scheme.text)
        sheetBinding.tvLabelAddSongs.setTextColor(scheme.text)
        sheetBinding.tvLabelAddPlaylist.setTextColor(scheme.text)
        sheetBinding.tvLabelAddStream.setTextColor(scheme.text)
        sheetBinding.tvSubAddSongs.setTextColor(scheme.muted)
        sheetBinding.tvSubAddPlaylist.setTextColor(scheme.muted)
        sheetBinding.tvSubAddStream.setTextColor(scheme.muted)
        sheetBinding.viewDividerAddQueue.setBackgroundColor(scheme.line)
        sheetBinding.viewDividerAddQueue2.setBackgroundColor(scheme.line)

        // Circle background matches active palette (Aegean Blue #1664B0 on Aegean)
        sheetBinding.layoutIconAddSongs.backgroundTintList = cslAccent
        sheetBinding.layoutIconAddPlaylist.backgroundTintList = cslAccent
        sheetBinding.layoutIconAddStream.backgroundTintList = cslAccent

        // Logo lambang di menu tambah antrean: HARUS TERANG (scheme.onAccent #F6F7E8)
        sheetBinding.ivIconAddSongs.imageTintList = cslOnAccent
        sheetBinding.ivIconAddPlaylist.imageTintList = cslOnAccent
        sheetBinding.ivIconAddStream.imageTintList = cslOnAccent

        sheetBinding.btnOptionAddSongs.setOnClickListener {
            dialog.dismiss()
            showSelectTracksDialog { selectedTracks ->
                QueueManager.addCustomTracks(selectedTracks)
                refreshQueueView()
                binding.scrollQueueContent.post {
                    binding.scrollQueueContent.fullScroll(View.FOCUS_DOWN)
                }
                Toast.makeText(this, tr("${selectedTracks.size} lagu ditambahkan ke antrean", "${selectedTracks.size} songs added to queue"), Toast.LENGTH_SHORT).show()
            }
        }

        sheetBinding.btnOptionAddPlaylist.setOnClickListener {
            dialog.dismiss()
            showSelectPlaylistDialog { playlist, tracks ->
                QueueManager.addPlaylistGroup(playlist.name, tracks, playlist.id)
                refreshQueueView()
                binding.scrollQueueContent.post {
                    binding.scrollQueueContent.fullScroll(View.FOCUS_DOWN)
                }
                Toast.makeText(this, tr("Playlist '${playlist.name}' ditambahkan ke antrean", "Playlist '${playlist.name}' added to queue"), Toast.LENGTH_SHORT).show()
            }
        }

        sheetBinding.btnOptionAddStream.setOnClickListener {
            dialog.dismiss()
            showAddStreamToQueueBottomSheet()
        }

        AppLanguageManager.applyLanguageToViewTree(sheetBinding.root)
        dialog.show()
    }

    private fun showStreamTrackOptionsDialog(track: AudioTrack) {
        val options = arrayOf(
            tr("Tambahkan ke Antrean", "Add to Queue"),
            tr("Putar Berikutnya", "Play Next"),
            tr("Detail Format Audio", "Audio Format Details")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(track.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        QueueManager.addCustomTracks(listOf(track))
                        if (currentNavTab == MainNavTab.ANTREAN) refreshQueueView()
                        Toast.makeText(this, tr("Ditambahkan ke antrean", "Added to queue"), Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        QueueManager.insertNextTrack(track)
                        if (currentNavTab == MainNavTab.ANTREAN) refreshQueueView()
                        Toast.makeText(this, tr("Akan diputar berikutnya", "Playing next"), Toast.LENGTH_SHORT).show()
                    }
                    2 -> showTechnicalDetailsDialog(track)
                }
            }
            .show()
    }

    private fun showAddStreamToQueueBottomSheet() {
        val dialog = BottomSheetDialog(this, R.style.Theme_Hiresia)
        val sheetBinding = BottomSheetAddStreamQueueBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED

        val scheme = AudioSettingsRepository.getCurrentScheme()
        sheetBinding.rootAddStreamQueue.backgroundTintList = ColorStateList.valueOf(scheme.surface)
        sheetBinding.tvQueueStreamTitle.setTextColor(scheme.text)
        sheetBinding.btnQueueStreamDone.backgroundTintList = ColorStateList.valueOf(scheme.accent)
        sheetBinding.btnQueueStreamDone.setTextColor(scheme.onAccent)
        sheetBinding.layoutQueueStreamSearchBar.backgroundTintList = ColorStateList.valueOf(scheme.surface2)
        sheetBinding.ivQueueStreamSearchIcon.imageTintList = ColorStateList.valueOf(scheme.muted)
        sheetBinding.etQueueStreamSearch.setTextColor(scheme.text)
        sheetBinding.etQueueStreamSearch.setHintTextColor(scheme.muted)
        sheetBinding.btnQueueStreamSearchGo.imageTintList = ColorStateList.valueOf(scheme.accent)
        sheetBinding.btnClearQueueStreamSearch.imageTintList = ColorStateList.valueOf(scheme.muted)
        sheetBinding.tvQueueStreamHint.setTextColor(scheme.muted)
        sheetBinding.pbQueueStreamLoading.indeterminateTintList = ColorStateList.valueOf(scheme.accent)

        val pickerAdapter = StreamQueuePickerAdapter(
            tracks = emptyList(),
            onAddTrack = { track ->
                QueueManager.addCustomTracks(listOf(track))
                refreshQueueView()
                Toast.makeText(
                    this,
                    tr("Ditambahkan ke antrean: ${track.title}", "Added to queue: ${track.title}"),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onPlayNext = { track ->
                QueueManager.insertNextTrack(track)
                refreshQueueView()
                Toast.makeText(
                    this,
                    tr("Akan diputar berikutnya: ${track.title}", "Playing next: ${track.title}"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
        sheetBinding.rvQueueStreamResults.layoutManager = LinearLayoutManager(this)
        sheetBinding.rvQueueStreamResults.itemAnimator = null
        sheetBinding.rvQueueStreamResults.adapter = pickerAdapter

        var searchJob: kotlinx.coroutines.Job? = null

        fun loadInitialRecommendations() {
            val cached = ArrayList<AudioTrack>().apply {
                addAll(currentServerTracks.take(10))
                addAll(explorePopularTracks.take(12))
            }
            if (cached.isNotEmpty()) {
                sheetBinding.pbQueueStreamLoading.visibility = View.GONE
                sheetBinding.tvQueueStreamHint.text = tr(
                    "Rekomendasi stream — ketuk + untuk tambah, tekan lama untuk Putar Berikutnya",
                    "Recommended streams — tap + to queue, long-press for Play Next"
                )
                pickerAdapter.updateTracks(cached)
                return
            }
            sheetBinding.pbQueueStreamLoading.visibility = View.VISIBLE
            sheetBinding.tvQueueStreamHint.text = tr("Memuat rekomendasi stream...", "Loading stream recommendations...")
            searchJob?.cancel()
            searchJob = lifecycleScope.launch(Dispatchers.IO) {
                val list = com.hiresia.audioplayer.streaming.StreamingModuleRegistry.getQuickFeaturedTracks(8)
                withContext(Dispatchers.Main) {
                    if (!dialog.isShowing) return@withContext
                    sheetBinding.pbQueueStreamLoading.visibility = View.GONE
                    if (list.isEmpty()) {
                        sheetBinding.tvQueueStreamHint.text = tr(
                            "Ketik judul lagu atau artis untuk mencari stream online",
                            "Type a song title or artist to search online streams"
                        )
                    } else {
                        sheetBinding.tvQueueStreamHint.text = tr(
                            "Rekomendasi stream — ketuk + untuk tambah, tekan lama untuk Putar Berikutnya",
                            "Recommended streams — tap + to queue, long-press for Play Next"
                        )
                    }
                    pickerAdapter.updateTracks(list)
                }
            }
        }

        fun runSearch(query: String) {
            val clean = query.trim()
            if (clean.isEmpty()) {
                loadInitialRecommendations()
                return
            }
            sheetBinding.pbQueueStreamLoading.visibility = View.VISIBLE
            sheetBinding.tvQueueStreamHint.text = tr("Mencari \"$clean\"...", "Searching \"$clean\"...")
            searchJob?.cancel()
            searchJob = lifecycleScope.launch(Dispatchers.IO) {
                val results = com.hiresia.audioplayer.streaming.StreamingModuleRegistry.searchAllTracks(clean, perProviderLimit = 10)
                withContext(Dispatchers.Main) {
                    if (!dialog.isShowing) return@withContext
                    if (sheetBinding.etQueueStreamSearch.text?.toString()?.trim() != clean) return@withContext
                    sheetBinding.pbQueueStreamLoading.visibility = View.GONE
                    pickerAdapter.updateTracks(results)
                    sheetBinding.tvQueueStreamHint.text = if (results.isEmpty()) {
                        tr("Tidak ada hasil stream untuk \"$clean\"", "No stream results for \"$clean\"")
                    } else {
                        tr(
                            "${results.size} lagu ditemukan — ketuk + untuk tambah ke antrean",
                            "${results.size} songs found — tap + to add to queue"
                        )
                    }
                }
            }
        }

        sheetBinding.etQueueStreamSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                sheetBinding.btnClearQueueStreamSearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                searchJob?.cancel()
                if (q.isEmpty()) {
                    loadInitialRecommendations()
                } else if (q.length >= 2) {
                    searchJob = lifecycleScope.launch {
                        delay(500L)
                        runSearch(q)
                    }
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        })

        sheetBinding.btnClearQueueStreamSearch.setOnClickListener {
            sheetBinding.etQueueStreamSearch.setText("")
        }
        sheetBinding.btnQueueStreamSearchGo.setOnClickListener {
            runSearch(sheetBinding.etQueueStreamSearch.text?.toString() ?: "")
        }
        sheetBinding.etQueueStreamSearch.setOnEditorActionListener { _, _, _ ->
            runSearch(sheetBinding.etQueueStreamSearch.text?.toString() ?: "")
            true
        }
        sheetBinding.btnQueueStreamDone.setOnClickListener {
            dialog.dismiss()
        }
        dialog.setOnDismissListener {
            searchJob?.cancel()
            refreshQueueView()
        }

        AppLanguageManager.applyLanguageToViewTree(sheetBinding.root)
        loadInitialRecommendations()
        dialog.show()
    }

    private fun showSelectTracksDialog(onSelected: (List<AudioTrack>) -> Unit) {
        if (allTracks.isEmpty()) {
            Toast.makeText(this, tr("Tidak ada lagu di pustaka", "No songs in library"), Toast.LENGTH_SHORT).show()
            return
        }

        val titles = allTracks.map { "${it.title} - ${it.artist}" }.toTypedArray()
        val checkedItems = BooleanArray(titles.size) { false }

        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Pilih Lagu untuk Antrean", "Select Songs for Queue"))
            .setMultiChoiceItems(titles, checkedItems) { _, which, isChecked ->
                checkedItems[which] = isChecked
            }
            .setPositiveButton(tr("Tambahkan", "Add")) { _, _ ->
                val chosen = allTracks.filterIndexed { idx, _ -> checkedItems[idx] }
                if (chosen.isNotEmpty()) {
                    onSelected(chosen)
                }
            }
            .setNegativeButton(tr("Batal", "Cancel"), null)
            .show()
    }

    private fun showSelectPlaylistDialog(onSelected: (UserPlaylist, List<AudioTrack>) -> Unit) {
        val db = HiresiaLibraryDatabase.getInstance(this)
        val playlists = db.getAllPlaylists()
        if (playlists.isEmpty()) {
            Toast.makeText(this, tr("Belum ada playlist yang dibuat", "No playlists created yet"), Toast.LENGTH_SHORT).show()
            return
        }

        val names = playlists.map { "${it.name} (${AppLanguageManager.formatSongsCount(it.trackCount)})" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Pilih Grup Playlist", "Select Playlist Group"))
            .setItems(names) { _, which ->
                val chosenPlaylist = playlists[which]
                val tracks = db.getPlaylistTracks(chosenPlaylist.id)
                if (tracks.isEmpty()) {
                    Toast.makeText(this, tr("Playlist '${chosenPlaylist.name}' masih kosong", "Playlist '${chosenPlaylist.name}' is empty"), Toast.LENGTH_SHORT).show()
                } else {
                    onSelected(chosenPlaylist, tracks)
                }
            }
            .setNegativeButton(tr("Batal", "Cancel"), null)
            .show()
    }

    /* -------------------------------------------------------------
     * Real-Time Search (Page 2 & Page 3)
     * ------------------------------------------------------------- */
    private fun setupSearch() {
        // Library Search Box
        binding.etLibrarySearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                binding.btnClearLibrarySearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                if (currentLibraryTab == LibraryTab.LAGU) {
                    val filtered = if (q.isEmpty()) allTracks else allTracks.filter {
                        it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true)
                    }
                    trackAdapter.updateTracks(filtered)
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        })

        binding.btnClearLibrarySearch.setOnClickListener {
            binding.etLibrarySearch.setText("")
        }

        // Global Search Tab Box
        binding.etGlobalSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                binding.btnClearGlobalSearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                if (q.isNotEmpty()) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val results = MediaRepository.searchTracks(this@MainActivity, q)
                        withContext(Dispatchers.Main) {
                            searchAdapter.updateTracks(results)
                        }
                    }
                } else {
                    searchAdapter.updateTracks(emptyList())
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        })

        binding.btnClearGlobalSearch.setOnClickListener {
            binding.etGlobalSearch.setText("")
        }
    }

    private fun syncSystemBarColors() {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val topIdleBar = if (AudioSettingsRepository.isObsidianGold) {
            android.graphics.Color.parseColor("#2E2E30")
        } else {
            scheme.page
        }
        if (::binding.isInitialized && binding.layoutNowPlayingSheet.visibility == View.VISIBLE) {
            window.statusBarColor = nowPlayingTopBarColor ?: topIdleBar
            window.navigationBarColor = nowPlayingBottomBarColor ?: scheme.page
        } else {
            window.statusBarColor = topIdleBar
            window.navigationBarColor = scheme.page
        }
    }

    private fun applyNowPlayingBackdrop(bitmap: Bitmap?) {
        lifecycleScope.launch {
            AlbumArtBlurHelper.applyBlurredBackground(
                this@MainActivity,
                bitmap,
                binding.ivNowPlayingBlurredBg,
                binding.viewNowPlayingGradientOverlay
            ) { topColor, bottomColor ->
                nowPlayingTopBarColor = topColor
                nowPlayingBottomBarColor = bottomColor
                syncSystemBarColors()
            }
        }
    }

    private fun showNowPlayingSheet() {
        val sheet = binding.layoutNowPlayingSheet
        if (sheet.visibility == View.VISIBLE) return
        val curState = AudioPlayerController.playbackState.value
        binding.sbNowPlaying.max = curState.totalDurationMs.toInt()
        binding.sbNowPlaying.progress = curState.currentPositionMs.toInt()
        binding.tvNowPlayingPosition.text = formatDuration(curState.currentPositionMs)
        animateNowPlayingCoverScale(curState.isPlaying, immediate = true)
        binding.tvNowPlayingVolumeLabel.text = formatCompactNowPlayingVolumeLabel()
        updateNowPlayingEqUi()
        updateNowPlayingSignalStyle(curState)
        sheet.animate().cancel()
        val h = if (sheet.height > 0) sheet.height.toFloat() else resources.displayMetrics.heightPixels.toFloat()
        sheet.translationY = h
        sheet.alpha = 1f
        sheet.visibility = View.VISIBLE
        syncSystemBarColors()
        sheet.animate()
            .translationY(0f)
            .setDuration(260)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
            .start()
        binding.tvNowPlayingTitle.restartMarquee()
    }

    private fun hideNowPlayingSheet() {
        val sheet = binding.layoutNowPlayingSheet
        if (sheet.visibility != View.VISIBLE) return
        sheet.animate().cancel()
        val h = if (sheet.height > 0) sheet.height.toFloat() else resources.displayMetrics.heightPixels.toFloat()
        val pageBg = AudioSettingsRepository.getCurrentScheme().page
        window.statusBarColor = pageBg
        window.navigationBarColor = pageBg
        sheet.animate()
            .translationY(h)
            .setDuration(220)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
            .withEndAction {
                sheet.visibility = View.GONE
                sheet.translationY = 0f
                syncSystemBarColors()
            }
            .start()
    }

    /* -------------------------------------------------------------
     * Floating Mini Player (Connected to Now Playing Screen)
     * ------------------------------------------------------------- */
    private fun setupMiniPlayer() {
        binding.layoutMiniPlayer.setOnClickListener {
            showNowPlayingSheet()
        }

        binding.layoutMiniBadge.setOnClickListener {
            AudioOutputBottomSheet.show(this)
        }

        binding.btnMiniPlayPause.setOnClickListener {
            AudioPlayerController.togglePlayPause()
            val isPlaying = AudioPlayerController.playbackState.value.isPlaying
            binding.btnMiniPlayPause.setImageResource(
                if (isPlaying) R.drawable.ic_pause_black else R.drawable.ic_play_black
            )
        }
    }

    /* -------------------------------------------------------------
     * Now Playing Screen (Page 3)
     * ------------------------------------------------------------- */
    private fun setupNowPlayingSheet() {
        binding.btnCollapseNowPlaying.setOnClickListener {
            hideNowPlayingSheet()
        }

        // Tapping the Audio Stream Telemetry Pill opens the Realtime Audio Output Pipeline Inspector
        binding.layoutAudioTelemetryPill.setOnClickListener {
            AudioOutputBottomSheet.show(this)
        }
        binding.tvAudioSourceInfo.setOnClickListener {
            AudioOutputBottomSheet.show(this)
        }
        binding.layoutBitPerfectBadge.setOnClickListener {
            AudioOutputBottomSheet.show(this)
        }
        binding.tvAudioOutputInfo.setOnClickListener {
            AudioOutputBottomSheet.show(this)
        }

        binding.ivNowPlayingCover.setOnClickListener {
            binding.layoutLiveLyricsContainer.visibility = View.VISIBLE
            val lyrics = liveLyricsAdapter.getLyrics()
            val pos = AudioPlayerController.playbackState.value.currentPositionMs
            val activeIdx = lyrics.indexOfLast { it.timeMs <= pos }
            if (activeIdx >= 0) {
                liveLyricsAdapter.setActiveIndex(activeIdx)
                binding.rvLiveLyrics.post {
                    val layoutMgr = binding.rvLiveLyrics.layoutManager as? LinearLayoutManager
                    val rvH = binding.rvLiveLyrics.height
                    val offset = if (rvH > 0) (rvH / 2) - 40 else 80
                    layoutMgr?.scrollToPositionWithOffset(activeIdx, offset)
                }
            }
        }

        binding.btnHeaderLyricsClose.setOnClickListener {
            binding.layoutLiveLyricsContainer.visibility = View.GONE
        }

        binding.btnNowPlayingPlayPause.setOnClickListener {
            AudioPlayerController.togglePlayPause()
            val isPlaying = AudioPlayerController.playbackState.value.isPlaying
            binding.btnNowPlayingPlayPause.setImageResource(
                if (isPlaying) R.drawable.ic_pause_black else R.drawable.ic_play_black
            )
            animateNowPlayingCoverScale(isPlaying, immediate = false)
        }

        binding.btnNowPlayingPrev.setOnClickListener {
            AudioPlayerController.previous()
        }

        binding.btnNowPlayingNext.setOnClickListener {
            AudioPlayerController.next()
        }

        binding.btnNowPlayingHeart.setOnClickListener {
            val cur = AudioPlayerController.playbackState.value.currentTrack ?: return@setOnClickListener
            if (cur.id < 0L) {
                Toast.makeText(
                    this@MainActivity,
                    tr("Lagu streaming tidak disimpan ke daftar lokal", "Streaming tracks are not saved to local favorites"),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val newLiked = !cur.isLiked
            cur.isLiked = newLiked
            lifecycleScope.launch(Dispatchers.IO) {
                val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                db.setTrackLiked(cur.id, newLiked)
                allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
                withContext(Dispatchers.Main) {
                    updateNowPlayingHeartUi(newLiked)
                    binding.tvQuickDisukaiSub.text = AppLanguageManager.formatSongsCount(allTracks.count { it.isLiked })
                    refreshLibraryView()
                    val msg = if (newLiked) "Ditambahkan ke Disukai" else "Dihapus dari Disukai"
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnNowPlayingMenu.setOnClickListener {
            showNowPlayingOptionsMenu()
        }

        binding.btnNowPlayingRepeat.setOnClickListener {
            val newMode = AudioPlayerController.cycleRepeatMode()
            updateNowPlayingRepeatUi(newMode)
        }

        binding.btnNowPlayingQueue.setOnClickListener {
            hideNowPlayingSheet()
            switchNavTab(MainNavTab.ANTREAN)
        }

        binding.sbNowPlaying.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvNowPlayingPosition.text = formatDuration(progress.toLong())
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserTrackingSeekBar = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserTrackingSeekBar = false
                seekBar?.let { AudioPlayerController.seekTo(it.progress.toLong()) }
            }
        })

        // DAC Volume quick pill
        binding.btnNowPlayingVolumeRow.setOnClickListener {
            audiophileVolumeController.showDialog(autoDismiss = false)
        }

        // Equalizer shortcut
        binding.btnNowPlayingEq.setOnClickListener {
            startActivity(Intent(this, EqualizerActivity::class.java))
        }
    }

    private val audiophileVolumeController by lazy {
        AudiophileVolumeController(this) {
            binding.tvNowPlayingVolumeLabel.text = formatCompactNowPlayingVolumeLabel()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (AudioSettingsRepository.isBlockUsbHidEnabled && UsbAudioDeviceManager.connectedDac.value != null) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_HEADSETHOOK,
                KeyEvent.KEYCODE_ASSIST,
                KeyEvent.KEYCODE_VOICE_ASSIST,
                KeyEvent.KEYCODE_SEARCH -> return true
            }
        }
        if (audiophileVolumeController.handleDispatchKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (audiophileVolumeController.handleKeyDown(keyCode)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (audiophileVolumeController.handleKeyUp(keyCode)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    /* -------------------------------------------------------------
     * Reactive StateFlow Observers
     * ------------------------------------------------------------- */
    private fun observePlaybackState() {
        lifecycleScope.launch {
            AudioPlayerController.playbackState.collectLatest { state ->
                updatePlaybackUi(state)
            }
        }
        lifecycleScope.launch {
            AudioPlayerController.volumeFraction.collectLatest {
                binding.tvNowPlayingVolumeLabel.text = formatCompactNowPlayingVolumeLabel()
            }
        }
        lifecycleScope.launch {
            AudioPlayerController.routeNoticeEvent.collect { rawNotice ->
                Toast.makeText(
                    this@MainActivity,
                    AppLanguageManager.translateString(rawNotice),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun updatePlaybackUi(state: PlaybackState) {
        val track = state.currentTrack
        if (track == null) {
            displayedTrackId = -1L
            displayedTrackMetaKey = ""
            displayedFormatKey = ""
            displayedLiked = null
            displayedIsPlaying = null
            displayedRepeatMode = null
            displayedOutputDevice = null
            displayedSignalBadge = null
            binding.layoutMiniPlayer.visibility = View.GONE
            if (::streamingStationAdapter.isInitialized) {
                streamingStationAdapter.setActiveStreamUrl("")
            }
            return
        }

        // 1. Static & Live Metadata Update (ONLY WHEN TRACK OR LIVE STREAM METADATA CHANGES)
        val metaKey = "${track.id}|${track.title}|${track.artist}|${track.albumArtUri}"
        if (displayedTrackId != track.id || displayedTrackMetaKey != metaKey) {
            val trackChanged = displayedTrackId != track.id
            displayedTrackId = track.id
            displayedTrackMetaKey = metaKey

            val sourceLabel = track.getSourceLabel(AudioSettingsRepository.isEnglish)

            // Mini Player Track info
            if (binding.tvMiniTrackTitle.text.toString() != track.title) {
                binding.tvMiniTrackTitle.text = track.title
            }
            binding.tvMiniTrackTitle.restartMarquee()
            binding.tvMiniTrackArtist.text = if (track.isOnlineSource) "$sourceLabel · ${track.artist}" else track.artist
            binding.layoutMiniBadge.visibility = View.GONE

            val miniPlaceholder = AudioSettingsRepository.getDefaultCoverResId()
            if (track.albumArtUri != null) {
                Glide.with(this).load(track.albumArtUri)
                    .placeholder(miniPlaceholder)
                    .error(miniPlaceholder)
                    .into(binding.ivMiniCoverArt)
            } else {
                Glide.with(this).clear(binding.ivMiniCoverArt)
                binding.ivMiniCoverArt.setImageResource(miniPlaceholder)
            }

            // Now Playing Sheet Track info
            FormatBadgeStyler.applySourceBadge(binding.tvNowPlayingSourceBadge, track, large = true)
            if (binding.tvNowPlayingTitle.text.toString() != track.title) {
                binding.tvNowPlayingTitle.text = track.title
            }
            binding.tvNowPlayingTitle.restartMarquee()
            binding.tvNowPlayingArtist.text = track.artist
            binding.tvNowPlayingDuration.text = if (state.isLiveStream) "LIVE" else formatDuration(state.totalDurationMs)
            binding.sbNowPlaying.isEnabled = !state.isLiveStream

            binding.tvNowPlayingSubHeader.text = tr("Sedang diputar dari", "Playing from")
            val rawOrigin = if (track.originGroupName.isNotBlank()) track.originGroupName else (currentOpenedPlaylist?.name ?: tr("Pustaka", "Library"))
            binding.tvNowPlayingPlaylistOrigin.text = AppLanguageManager.translateString(rawOrigin)

            val coverPlaceholder = AudioSettingsRepository.getDefaultCoverResId()
            if (track.albumArtUri != null) {
                Glide.with(this)
                    .asBitmap()
                    .load(track.albumArtUri)
                    .placeholder(coverPlaceholder)
                    .error(coverPlaceholder)
                    .into(object : CustomTarget<Bitmap>() {
                        override fun onResourceReady(
                            resource: Bitmap,
                            transition: Transition<in Bitmap>?
                        ) {
                            binding.ivNowPlayingCover.setImageBitmap(resource)
                            applyNowPlayingBackdrop(resource)
                        }

                        override fun onLoadCleared(placeholder: Drawable?) {
                            binding.ivNowPlayingCover.setImageDrawable(placeholder)
                        }

                        override fun onLoadFailed(errorDrawable: Drawable?) {
                            binding.ivNowPlayingCover.setImageResource(coverPlaceholder)
                            applyNowPlayingBackdrop(null)
                        }
                    })
            } else {
                Glide.with(this).clear(binding.ivNowPlayingCover)
                binding.ivNowPlayingCover.setImageResource(coverPlaceholder)
                applyNowPlayingBackdrop(null)
            }

            // Force sync of icons on track change
            if (trackChanged) {
                displayedLiked = null
                displayedIsPlaying = null
                displayedPositionSec = -1L
                displayedFormatKey = ""
                binding.tvNowPlayingVolumeLabel.text = formatCompactNowPlayingVolumeLabel()
                if (track.id > 0L) {
                    refreshHomeCarousels()
                }
                if (::streamingStationAdapter.isInitialized) {
                    streamingStationAdapter.setActiveStreamUrl(track.path)
                    exploreRadioAdapter.setActiveStreamUrl(track.path)
                    streamSearchRadioAdapter.setActiveStreamUrl(track.path)
                }
            }
        }

        // Dynamic Format, Duration & Stream Buffering Indicator (updates automatically when decoder detects real rate/bit-depth/duration)
        val formatKey = "${track.format}|${track.sampleRate}|${track.bitDepth}|${state.totalDurationMs}|${state.isLiveStream}|${state.isBufferingStream}|${state.outputDeviceName}"
        if (displayedFormatKey != formatKey) {
            displayedFormatKey = formatKey
            binding.tvAudioSourceInfo.text = if (state.isLiveStream) {
                "LIVE · ${track.technicalFormatString}"
            } else {
                track.technicalFormatString
            }
            binding.tvAudioOutputInfo.text = if (state.isBufferingStream) {
                tr("Menghubungkan stream...", "Buffering stream...")
            } else {
                state.outputDeviceName
            }
            binding.tvNowPlayingDuration.text = if (state.isLiveStream) "LIVE" else formatDuration(state.totalDurationMs)
            binding.sbNowPlaying.isEnabled = !state.isLiveStream
        }

        // Visibility of Mini Player
        if (currentNavTab != MainNavTab.ANTREAN) {
            if (binding.layoutMiniPlayer.visibility != View.VISIBLE) {
                binding.layoutMiniPlayer.visibility = View.VISIBLE
            }
        } else {
            if (binding.layoutMiniPlayer.visibility != View.GONE) {
                binding.layoutMiniPlayer.visibility = View.GONE
            }
        }

        // 2. Play/Pause State (ONLY WHEN PLAYING STATE CHANGES)
        if (displayedIsPlaying != state.isPlaying) {
            displayedIsPlaying = state.isPlaying
            val playPauseIcon = if (state.isPlaying) R.drawable.ic_pause_black else R.drawable.ic_play_black
            binding.btnMiniPlayPause.setImageResource(playPauseIcon)
            binding.btnNowPlayingPlayPause.setImageResource(playPauseIcon)
            animateNowPlayingCoverScale(
                isPlaying = state.isPlaying,
                immediate = binding.layoutNowPlayingSheet.visibility != View.VISIBLE
            )
            if (state.isPlaying) {
                binding.tvNowPlayingTitle.restartMarquee()
                binding.tvMiniTrackTitle.restartMarquee()
            }
        }

        // 3. Liked Status (ONLY WHEN LIKED CHANGES)
        if (displayedLiked != track.isLiked) {
            displayedLiked = track.isLiked
            updateNowPlayingHeartUi(track.isLiked)
        }

        // 4. Repeat Mode (ONLY WHEN REPEAT MODE CHANGES)
        if (displayedRepeatMode != state.repeatMode) {
            displayedRepeatMode = state.repeatMode
            updateNowPlayingRepeatUi(state.repeatMode)
        }

        // 5. Output Device & Honest Signal Status Badge (ONLY WHEN CHANGED)
        if (displayedOutputDevice != state.outputDeviceName || displayedSignalBadge != state.signalStatusBadge) {
            displayedOutputDevice = state.outputDeviceName
            displayedSignalBadge = state.signalStatusBadge
            if (!state.isBufferingStream) {
                binding.tvAudioOutputInfo.text = state.outputDeviceName
            }
            updateNowPlayingSignalStyle(state)
        }

        // 6. SeekBar & Position Tick (throttled text update 1x/sec; skip hidden sheet work)
        val sheetVisible = binding.layoutNowPlayingSheet.visibility == View.VISIBLE
        if (!isUserTrackingSeekBar) {
            if (sheetVisible) {
                val maxDur = state.totalDurationMs.toInt()
                if (binding.sbNowPlaying.max != maxDur) {
                    binding.sbNowPlaying.max = maxDur
                }
                binding.sbNowPlaying.progress = state.currentPositionMs.toInt()
            }
            val posSec = state.currentPositionMs / 1000L
            if (displayedPositionSec != posSec) {
                displayedPositionSec = posSec
                binding.tvNowPlayingPosition.text = formatDuration(state.currentPositionMs)
            }
        }

        // 7. Spotify Live Lyrics Syncing
        if (currentLyricsTrackId != track.id) {
            currentLyricsTrackId = track.id
            val immediateLyrics = LiveLyricsManager.loadLyrics(this@MainActivity, track) { loadedTrackId, newLyrics ->
                runOnUiThread {
                    if (currentLyricsTrackId == loadedTrackId) {
                        liveLyricsAdapter.setLyrics(newLyrics)
                        val curPos = AudioPlayerController.playbackState.value.currentPositionMs
                        val active = newLyrics.indexOfLast { it.timeMs <= curPos }
                        if (active >= 0) {
                            liveLyricsAdapter.setActiveIndex(active)
                            val layoutMgr = binding.rvLiveLyrics.layoutManager as? LinearLayoutManager
                            val rvH = binding.rvLiveLyrics.height
                            val offset = if (rvH > 0) (rvH / 2) - 40 else 80
                            layoutMgr?.scrollToPositionWithOffset(active, offset)
                        }
                    }
                }
            }
            liveLyricsAdapter.setLyrics(immediateLyrics)
        }
        if (sheetVisible && binding.layoutLiveLyricsContainer.visibility == View.VISIBLE) {
            val lyrics = liveLyricsAdapter.getLyrics()
            if (lyrics.isNotEmpty()) {
                val activeIdx = lyrics.indexOfLast { it.timeMs <= state.currentPositionMs }
                if (activeIdx >= 0 && liveLyricsAdapter.setActiveIndex(activeIdx)) {
                    val layoutMgr = binding.rvLiveLyrics.layoutManager as? LinearLayoutManager
                    val rvH = binding.rvLiveLyrics.height
                    val offset = if (rvH > 0) (rvH / 2) - 40 else 80
                    layoutMgr?.scrollToPositionWithOffset(activeIdx, offset)
                }
            }
        }
    }

    private fun observeUsbDac() {
        lifecycleScope.launch {
            UsbAudioDeviceManager.connectedDac.collectLatest { dac ->
                if (dac != null) {
                    Toast.makeText(this@MainActivity, "USB DAC Terhubung: ${dac.name}", Toast.LENGTH_SHORT).show()
                }
                AudioPlayerController.syncVolumeToNative()
                binding.tvNowPlayingVolumeLabel.text = formatCompactNowPlayingVolumeLabel()
                val isUsb = (dac != null)
                val scheme = AudioSettingsRepository.getCurrentScheme()
                val volTint = if (isUsb) scheme.accent else scheme.muted
                binding.ivNowPlayingVolumeIcon.imageTintList = ColorStateList.valueOf(volTint)
                binding.tvNowPlayingVolumeLabel.setTextColor(volTint)
                binding.btnNowPlayingVolume.setColorFilter(volTint)
            }
        }
    }

    private fun observeVolume() {
        lifecycleScope.launch {
            AudioPlayerController.volumeFraction.collectLatest {
                binding.tvNowPlayingVolumeLabel.text = formatCompactNowPlayingVolumeLabel()
            }
        }
    }

    /* -------------------------------------------------------------
     * Back Press Navigation
     * ------------------------------------------------------------- */
    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // If now playing sheet is open, close it first
                if (binding.layoutNowPlayingSheet.visibility == View.VISIBLE) {
                    hideNowPlayingSheet()
                    return
                }

                // If streaming album detail is open, close it back to Streaming tab
                if (albumBinding.root.visibility == View.VISIBLE) {
                    closeStreamAlbumDetail()
                    return
                }

                // If streaming screen is open, return to Beranda
                if (streamBinding.root.visibility == View.VISIBLE) {
                    if (streamBinding.etStreamSearch.text?.isNotEmpty() == true) {
                        streamBinding.etStreamSearch.setText("")
                        return
                    }
                    switchNavTab(MainNavTab.BERANDA)
                    return
                }

                // If new playlist screen is open, close it
                if (binding.viewNewPlaylist.visibility == View.VISIBLE) {
                    closeNewPlaylistScreen()
                    return
                }

                // If disukai screen is open, close it
                if (binding.viewDisukai.visibility == View.VISIBLE) {
                    closeDisukaiScreen()
                    return
                }

                // If terakhir screen is open, close it
                if (binding.viewTerakhir.visibility == View.VISIBLE) {
                    closeTerakhirScreen()
                    return
                }

                // If playlist detail is open, close it first
                if (binding.viewPlaylistDetail.visibility == View.VISIBLE) {
                    closePlaylistDetail()
                    return
                }

                // If inside a folder hierarchy, pop 1 visited folder level cleanly
                if (currentNavTab == MainNavTab.PUSTAKA && currentLibraryTab == LibraryTab.FOLDER && currentFolderPath != "ROOT") {
                    if (navigateFolderUp()) return
                }

                // If not on Home tab, return to Home tab
                if (currentNavTab != MainNavTab.BERANDA) {
                    switchNavTab(MainNavTab.BERANDA)
                    return
                }

                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    /* -------------------------------------------------------------
     * Media Library Loader & Database Queries
     * ------------------------------------------------------------- */
    private fun checkPermissionsAndLoad() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private fun loadMediaLibrary() {
        lifecycleScope.launch(Dispatchers.IO) {
            allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
            withContext(Dispatchers.Main) {
                val count = allTracks.size
                val totalMs = allTracks.sumOf { it.durationMs }
                val hours = totalMs / (1000 * 60 * 60)
                binding.tvLibraryStats.text = AppLanguageManager.formatSongsHours(count, hours)

                loadPlaylists()
                refreshHomeCarousels()
                refreshLibraryView()
            }
        }
    }

    private fun importAudioFolder(treeUri: Uri) {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val dlgBinding = DialogScanLoadingBinding.inflate(layoutInflater)
        dlgBinding.rootScanLoadingDialog.setBackgroundColor(scheme.surface)
        dlgBinding.tvScanLoadingTitle.setTextColor(scheme.text)
        dlgBinding.tvScanLoadingTitle.text = tr("Memindai Folder Musik...", "Scanning Music Folder...")
        dlgBinding.tvScanLoadingCount.setTextColor(scheme.accent)
        dlgBinding.tvScanLoadingCount.text = tr("0 lagu ditemukan", "0 songs found")
        dlgBinding.tvScanLoadingFile.setTextColor(scheme.muted)
        dlgBinding.tvScanLoadingFile.text = tr("Menyiapkan akses folder...", "Preparing folder access...")
        dlgBinding.pbScanSpinner.indeterminateTintList = ColorStateList.valueOf(scheme.accent)
        dlgBinding.pbScanBar.indeterminateTintList = ColorStateList.valueOf(scheme.accent)
        dlgBinding.btnCancelScanLoading.backgroundTintList = ColorStateList.valueOf(scheme.surface2)
        dlgBinding.btnCancelScanLoading.setTextColor(scheme.text)
        dlgBinding.btnCancelScanLoading.text = tr("Batalkan", "Cancel")

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dlgBinding.root)
            .setCancelable(false)
            .create()

        dlgBinding.btnCancelScanLoading.setOnClickListener {
            MediaRepository.abortScan()
            dlgBinding.btnCancelScanLoading.isEnabled = false
            dlgBinding.tvScanLoadingFile.text = tr("Menghentikan pemindaian...", "Stopping scan...")
        }
        dialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            var lastUiUpdate = 0L
            var importedCount = 0
            try {
                val imported = MediaRepository.importFromTreeUri(this@MainActivity, treeUri) { folderName, curFile, count ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUiUpdate >= 80L) {
                        lastUiUpdate = now
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && dialog.isShowing) {
                                dlgBinding.tvScanLoadingTitle.text = tr("Memindai: $folderName", "Scanning: $folderName")
                                dlgBinding.tvScanLoadingCount.text = tr("$count lagu ditemukan", "$count songs found")
                                dlgBinding.tvScanLoadingFile.text = curFile
                            }
                        }
                    }
                }
                importedCount = imported.size
                allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
            } finally {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed && dialog.isShowing) {
                        dialog.dismiss()
                    }
                    val msg = if (MediaRepository.isScanAborted) {
                        tr("Pemindaian folder dibatalkan", "Folder scan cancelled")
                    } else {
                        tr("Berhasil memindai $importedCount lagu dari folder", "Scanned $importedCount songs from folder")
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    loadMediaLibrary()
                }
            }
        }
    }

    /* -------------------------------------------------------------
     * Playlist CRUD & Detail Operations (Page 1 & 2 & 3 in PDF)
     * ------------------------------------------------------------- */
    private fun loadPlaylists() {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
            val playlists = db.getAllPlaylists()
            withContext(Dispatchers.Main) {
                if (playlists.isEmpty()) {
                    binding.layoutPlaylistEmpty.visibility = View.VISIBLE
                    binding.layoutPlaylistContent.visibility = View.GONE
                } else {
                    binding.layoutPlaylistEmpty.visibility = View.GONE
                    binding.layoutPlaylistContent.visibility = View.VISIBLE
                    playlistAdapter.updatePlaylists(playlists)
                }

                currentOpenedPlaylist?.let { cur ->
                    val updated = playlists.find { it.id == cur.id }
                    if (updated != null) {
                        currentOpenedPlaylist = updated
                        refreshPlaylistDetailUi(updated)
                    }
                }
            }
        }
    }

    private fun showCreatePlaylistDialog(trackToAdd: AudioTrack? = null) {
        val input = EditText(this).apply {
            hint = "Nama Playlist"
            setSingleLine()
            setPadding(48, 36, 48, 36)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Tambah Playlist")
            .setView(input)
            .setPositiveButton("Buat") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                        val id = db.createPlaylist(name)
                        if (trackToAdd != null) {
                            db.addTrackToPlaylist(id, trackToAdd.id)
                        }
                        val created = db.getPlaylistById(id)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@MainActivity, "Playlist '$name' dibuat", Toast.LENGTH_SHORT).show()
                            loadPlaylists()
                            if (created != null && trackToAdd == null) {
                                openPlaylistDetail(created)
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun openPlaylistDetail(playlist: UserPlaylist) {
        currentOpenedPlaylist = playlist
        currentOpenedCollectionTitle = null
        binding.btnPlaylistDetailMenu.visibility = View.VISIBLE
        binding.btnPlaylistAddTracks.visibility = View.VISIBLE
        binding.cardPlaylistDetailCover.isClickable = true
        binding.tvPlaylistDetailTitle.isClickable = true

        binding.viewHome.animate()
            .alpha(0f)
            .setDuration(120)
            .withEndAction {
                binding.viewHome.visibility = View.GONE
                binding.viewHome.alpha = 1f
                binding.viewPlaylistDetail.alpha = 0f
                binding.viewPlaylistDetail.translationY = 20f
                binding.viewPlaylistDetail.visibility = View.VISIBLE
                binding.viewPlaylistDetail.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(200)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .start()
            }
            .start()
        binding.viewQueue.visibility = View.GONE
        binding.viewSearch.visibility = View.GONE
        binding.viewLibrary.visibility = View.GONE
        refreshPlaylistDetailUi(playlist)
    }

    private fun openCollectionDetail(
        title: String,
        subtitlePrefix: String,
        coverUri: Uri?,
        tracks: List<AudioTrack>
    ) {
        currentOpenedPlaylist = null
        currentOpenedCollectionTitle = title
        binding.btnPlaylistDetailMenu.visibility = View.GONE
        binding.btnPlaylistAddTracks.visibility = View.GONE
        binding.cardPlaylistDetailCover.isClickable = false
        binding.tvPlaylistDetailTitle.isClickable = false

        binding.tvPlaylistDetailTitle.text = title
        val totalMinutes = tracks.sumOf { it.durationMs } / (1000 * 60)
        val prefixTranslated = AppLanguageManager.translateString(subtitlePrefix)
        binding.tvPlaylistDetailStats.text = "$prefixTranslated · ${AppLanguageManager.formatSongsMinutes(tracks.size, totalMinutes)}"

        val placeholder = AudioSettingsRepository.getDefaultCoverResId()
        val effectiveCover = coverUri ?: tracks.firstNotNullOfOrNull { it.albumArtUri }
        if (effectiveCover != null) {
            Glide.with(this)
                .load(effectiveCover)
                .placeholder(placeholder)
                .error(placeholder)
                .into(binding.ivPlaylistDetailCover)
        } else {
            Glide.with(this).clear(binding.ivPlaylistDetailCover)
            binding.ivPlaylistDetailCover.setImageResource(placeholder)
        }
        playlistTrackAdapter.updateTracks(tracks)

        binding.viewHome.animate()
            .alpha(0f)
            .setDuration(120)
            .withEndAction {
                binding.viewHome.visibility = View.GONE
                binding.viewHome.alpha = 1f
                binding.viewPlaylistDetail.alpha = 0f
                binding.viewPlaylistDetail.translationY = 20f
                binding.viewPlaylistDetail.visibility = View.VISIBLE
                binding.viewPlaylistDetail.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(200)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .start()
            }
            .start()
        binding.viewQueue.visibility = View.GONE
        binding.viewSearch.visibility = View.GONE
        binding.viewLibrary.visibility = View.GONE
    }

    private fun closePlaylistDetail() {
        binding.viewPlaylistDetail.animate()
            .alpha(0f)
            .setDuration(120)
            .withEndAction {
                binding.viewPlaylistDetail.visibility = View.GONE
                binding.viewPlaylistDetail.alpha = 1f
                binding.viewHome.alpha = 0f
                binding.viewHome.translationY = 20f
                binding.viewHome.visibility = View.VISIBLE
                binding.viewHome.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(200)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .start()
            }
            .start()
        currentOpenedPlaylist = null
        currentOpenedCollectionTitle = null
        loadPlaylists()
    }

    private fun refreshPlaylistDetailUi(playlist: UserPlaylist) {
        binding.tvPlaylistDetailTitle.text = playlist.name

        val placeholder = AudioSettingsRepository.getDefaultCoverResId()
        binding.ivPlaylistDetailCover.setImageResource(placeholder)
        if (playlist.coverUri.isNotEmpty()) {
            val file = File(playlist.coverUri)
            if (file.exists() || playlist.coverUri.startsWith("content://") || playlist.coverUri.startsWith("http")) {
                Glide.with(this)
                    .load(if (file.exists()) file else playlist.coverUri)
                    .placeholder(placeholder)
                    .error(placeholder)
                    .into(binding.ivPlaylistDetailCover)
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
            val tracks = db.getPlaylistTracks(playlist.id)
            val totalMinutes = tracks.sumOf { it.durationMs } / (1000 * 60)
            withContext(Dispatchers.Main) {
                binding.tvPlaylistDetailStats.text = AppLanguageManager.formatSongsMinutes(tracks.size, totalMinutes)
                if (playlist.coverUri.isEmpty()) {
                    val firstTrackWithArt = tracks.firstOrNull { it.albumArtUri != null }
                    if (firstTrackWithArt?.albumArtUri != null) {
                        Glide.with(this@MainActivity)
                            .load(firstTrackWithArt.albumArtUri)
                            .placeholder(placeholder)
                            .error(placeholder)
                            .into(binding.ivPlaylistDetailCover)
                    } else {
                        Glide.with(this@MainActivity).clear(binding.ivPlaylistDetailCover)
                        binding.ivPlaylistDetailCover.setImageResource(placeholder)
                    }
                }
                playlistTrackAdapter.updateTracks(tracks)
            }
        }
    }

    private fun showEditPlaylistNameDialog(playlist: UserPlaylist) {
        val input = EditText(this).apply {
            setText(playlist.name)
            setSingleLine()
            setPadding(48, 36, 48, 36)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Ubah Nama Playlist", "Rename Playlist"))
            .setView(input)
            .setPositiveButton(tr("Simpan", "Save")) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                        db.updatePlaylistName(playlist.id, newName)
                        val updated = db.getPlaylistById(playlist.id)
                        withContext(Dispatchers.Main) {
                            currentOpenedPlaylist = updated
                            updated?.let { refreshPlaylistDetailUi(it) }
                            loadPlaylists()
                        }
                    }
                }
            }
            .setNegativeButton(tr("Batal", "Cancel"), null)
            .show()
    }

    private fun showPlaylistOptionsMenu(playlist: UserPlaylist) {
        val options = arrayOf(
            tr("Ubah Nama Playlist", "Rename Playlist"),
            tr("Ganti Foto Sampul / Logo", "Change Cover Image"),
            tr("Tambah Lagu ke Playlist", "Add Songs to Playlist"),
            tr("Hapus Playlist", "Delete Playlist")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(playlist.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showEditPlaylistNameDialog(playlist)
                    1 -> {
                        currentOpenedPlaylist = playlist
                        pickPlaylistCoverLauncher.launch("image/*")
                    }
                    2 -> showAddTracksToPlaylistDialog(playlist)
                    3 -> {
                        MaterialAlertDialogBuilder(this)
                            .setTitle(tr("Hapus Playlist?", "Delete Playlist?"))
                            .setMessage(tr("Apakah kamu yakin ingin menghapus playlist '${playlist.name}'?", "Are you sure you want to delete playlist '${playlist.name}'?"))
                            .setPositiveButton(tr("Hapus", "Delete")) { _, _ ->
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                                    db.deletePlaylist(playlist.id)
                                    withContext(Dispatchers.Main) {
                                        if (currentOpenedPlaylist?.id == playlist.id) {
                                            closePlaylistDetail()
                                        }
                                        loadPlaylists()
                                        Toast.makeText(this@MainActivity, tr("Playlist dihapus", "Playlist deleted"), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .setNegativeButton(tr("Batal", "Cancel"), null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showAddTracksToPlaylistDialog(playlist: UserPlaylist) {
        if (allTracks.isEmpty()) {
            Toast.makeText(this, tr("Tidak ada lagu di pustaka", "No songs in library"), Toast.LENGTH_SHORT).show()
            return
        }
        val currentTrackIds = playlist.trackIds.toSet()
        val availableTracks = allTracks.filter { !currentTrackIds.contains(it.id) }
        if (availableTracks.isEmpty()) {
            Toast.makeText(this, tr("Semua lagu sudah ada di playlist ini", "All songs are already in this playlist"), Toast.LENGTH_SHORT).show()
            return
        }
        val titles = availableTracks.map { "${it.title} - ${it.artist}" }.toTypedArray()
        val checked = BooleanArray(titles.size)

        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Tambah Lagu ke ${playlist.name}", "Add Songs to ${playlist.name}"))
            .setMultiChoiceItems(titles, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(tr("Tambahkan", "Add")) { _, _ ->
                val selectedTracks = availableTracks.filterIndexed { index, _ -> checked[index] }
                if (selectedTracks.isNotEmpty()) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                        for (trItem in selectedTracks) {
                            db.addTrackToPlaylist(playlist.id, trItem.id)
                        }
                        val updated = db.getPlaylistById(playlist.id)
                        withContext(Dispatchers.Main) {
                            currentOpenedPlaylist = updated
                            updated?.let { refreshPlaylistDetailUi(it) }
                            loadPlaylists()
                            Toast.makeText(this@MainActivity, tr("${selectedTracks.size} lagu ditambahkan", "${selectedTracks.size} songs added"), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(tr("Batal", "Cancel"), null)
            .show()
    }

    private fun showPlaylistTrackOptionsMenu(index: Int, track: AudioTrack) {
        val pl = currentOpenedPlaylist ?: return
        val isLiked = track.isLiked
        val likeOption = if (isLiked) tr("Hapus dari Disukai", "Remove from Liked Songs") else tr("Sukai Lagu", "Like Song")
        val options = arrayOf(
            tr("Hapus dari Playlist", "Remove from Playlist"),
            likeOption,
            tr("Tambahkan ke Antrean", "Add to Queue"),
            tr("Putar Berikutnya", "Play Next"),
            tr("Detail Format Audio", "Audio Format Details")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(track.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                            db.removeTrackFromPlaylist(pl.id, track.id)
                            val updated = db.getPlaylistById(pl.id)
                            withContext(Dispatchers.Main) {
                                currentOpenedPlaylist = updated
                                updated?.let { refreshPlaylistDetailUi(it) }
                                loadPlaylists()
                                Toast.makeText(this@MainActivity, tr("Dihapus dari playlist", "Removed from playlist"), Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    1 -> {
                        val newLiked = !isLiked
                        lifecycleScope.launch(Dispatchers.IO) {
                            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                            db.setTrackLiked(track.id, newLiked)
                            allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
                            withContext(Dispatchers.Main) {
                                refreshLibraryView()
                                val msg = if (newLiked) tr("Ditambahkan ke Disukai", "Added to Liked Songs") else tr("Dihapus dari Disukai", "Removed from Liked Songs")
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    2 -> {
                        AudioPlayerController.addToQueue(track)
                        Toast.makeText(this, tr("Ditambahkan ke antrean", "Added to queue"), Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        AudioPlayerController.playNext(track)
                        Toast.makeText(this, tr("Akan diputar berikutnya", "Playing next"), Toast.LENGTH_SHORT).show()
                    }
                    4 -> showTechnicalDetailsDialog(track)
                }
            }
            .show()
    }

    private fun playCurrentPlaylist(shuffle: Boolean) {
        val tracks = playlistTrackAdapter.getTracks()
        if (tracks.isNotEmpty()) {
            val list = if (shuffle) tracks.shuffled() else tracks
            val plName = currentOpenedPlaylist?.name ?: currentOpenedCollectionTitle ?: "Playlist"
            val plId = currentOpenedPlaylist?.id
            AudioPlayerController.setPlaylist(list, 0, groupName = plName, playlistId = plId)
            Toast.makeText(this, tr("Memutar: $plName", "Playing: $plName"), Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, tr("Daftar lagu masih kosong", "Song list is empty"), Toast.LENGTH_SHORT).show()
        }
    }

    /* -------------------------------------------------------------
     * Disukai Screen (Page 5 in PDF)
     * ------------------------------------------------------------- */
    private fun openDisukaiScreen() {
        binding.viewHome.visibility = View.GONE
        binding.viewPlaylistDetail.visibility = View.GONE
        binding.viewQueue.visibility = View.GONE
        binding.viewLibrary.visibility = View.GONE
        binding.viewSearch.visibility = View.GONE
        binding.viewTerakhir.visibility = View.GONE
        binding.viewNewPlaylist.visibility = View.GONE
        binding.viewDisukai.visibility = View.VISIBLE

        loadLikedTracks()
    }

    private fun closeDisukaiScreen() {
        binding.viewDisukai.visibility = View.GONE
        binding.viewHome.visibility = View.VISIBLE
    }

    private fun loadLikedTracks() {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
            val liked = db.getLikedTracks()
            withContext(Dispatchers.Main) {
                likedAdapter.updateTracks(liked)
                binding.tvDisukaiCount.text = AppLanguageManager.formatSongsCount(liked.size)
                if (liked.isEmpty()) {
                    binding.layoutDisukaiEmpty.visibility = View.VISIBLE
                    binding.rvDisukaiTracks.visibility = View.GONE
                } else {
                    binding.layoutDisukaiEmpty.visibility = View.GONE
                    binding.rvDisukaiTracks.visibility = View.VISIBLE
                }
            }
        }
    }

    /* -------------------------------------------------------------
     * Terakhir Screen (Page 6 in PDF)
     * ------------------------------------------------------------- */
    private fun openTerakhirScreen() {
        binding.viewHome.visibility = View.GONE
        binding.viewPlaylistDetail.visibility = View.GONE
        binding.viewQueue.visibility = View.GONE
        binding.viewLibrary.visibility = View.GONE
        binding.viewSearch.visibility = View.GONE
        binding.viewDisukai.visibility = View.GONE
        binding.viewNewPlaylist.visibility = View.GONE
        binding.viewTerakhir.visibility = View.VISIBLE

        loadRecentlyPlayedTracks()
    }

    private fun closeTerakhirScreen() {
        binding.viewTerakhir.visibility = View.GONE
        binding.viewHome.visibility = View.VISIBLE
    }

    private fun loadRecentlyPlayedTracks() {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
            val recents = db.getRecentlyPlayedTracks(100)
            withContext(Dispatchers.Main) {
                recentTrackAdapter.updateTracks(recents)
                if (recents.isEmpty()) {
                    binding.layoutTerakhirEmpty.visibility = View.VISIBLE
                    binding.rvTerakhirTracks.visibility = View.GONE
                } else {
                    binding.layoutTerakhirEmpty.visibility = View.GONE
                    binding.rvTerakhirTracks.visibility = View.VISIBLE
                }
            }
        }
    }

    /* -------------------------------------------------------------
     * Playlist Baru Screen (Page 3 in PDF)
     * ------------------------------------------------------------- */
    private fun openNewPlaylistScreen() {
        binding.viewHome.visibility = View.GONE
        binding.viewPlaylistDetail.visibility = View.GONE
        binding.viewQueue.visibility = View.GONE
        binding.viewLibrary.visibility = View.GONE
        binding.viewSearch.visibility = View.GONE
        binding.viewDisukai.visibility = View.GONE
        binding.viewTerakhir.visibility = View.GONE
        binding.viewNewPlaylist.visibility = View.VISIBLE

        binding.etNewPlaylistName.setText("")
        selectedNewPlaylistTracks.clear()
        binding.tvNewPlaylistTracksSubtitle.text = tr("Belum ada lagu dipilih", "No songs selected")
        binding.ivNewPlaylistCover.setImageResource(AudioSettingsRepository.getDefaultCoverResId())
    }

    private fun closeNewPlaylistScreen() {
        binding.viewNewPlaylist.visibility = View.GONE
        binding.viewHome.visibility = View.VISIBLE
    }

    /* -------------------------------------------------------------
     * Now Playing Options & Repeat UI
     * ------------------------------------------------------------- */
    private fun showNowPlayingOptionsMenu() {
        val cur = AudioPlayerController.playbackState.value.currentTrack
        val isLiked = cur?.isLiked == true
        val likeOption = if (isLiked) tr("Hapus dari Disukai", "Remove from Liked Songs") else tr("Sukai Lagu", "Like Song")
        val options = arrayOf(
            likeOption,
            tr("Pengaturan Equalizer", "Equalizer Settings"),
            tr("Output Pipeline & Bit-Perfect", "Output Pipeline & Bit-Perfect"),
            tr("Detail Format Audio", "Audio Format Details")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(cur?.title ?: tr("Sedang Diputar", "Now Playing"))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> binding.btnNowPlayingHeart.performClick()
                    1 -> startActivity(Intent(this, EqualizerActivity::class.java))
                    2 -> AudioOutputBottomSheet.show(this)
                    3 -> cur?.let { showTechnicalDetailsDialog(it) }
                }
            }
            .show()
    }

    private fun animateNowPlayingCoverScale(isPlaying: Boolean, immediate: Boolean) {
        val card = binding.cardNowPlayingCover
        val targetScale = if (isPlaying) 1.0f else 0.91f
        val density = resources.displayMetrics.density
        val targetElevation = if (isPlaying) 16f * density else 5f * density
        card.animate().cancel()
        if (immediate) {
            card.scaleX = targetScale
            card.scaleY = targetScale
            card.cardElevation = targetElevation
        } else {
            card.cardElevation = targetElevation
            card.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(if (isPlaying) 320L else 240L)
                .setInterpolator(
                    if (isPlaying) android.view.animation.OvershootInterpolator(0.85f)
                    else android.view.animation.DecelerateInterpolator(1.6f)
                )
                .start()
        }
    }

    private fun updateNowPlayingHeartUi(isLiked: Boolean) {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        binding.btnNowPlayingHeart.setImageResource(
            if (isLiked) R.drawable.ic_card_heart else R.drawable.ic_heart_outline
        )
        binding.btnNowPlayingHeart.imageTintList = ColorStateList.valueOf(
            if (isLiked) scheme.accent else scheme.muted
        )
    }

    private fun updateNowPlayingEqUi() {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val active = AudioSettingsRepository.isGraphicEqEnabled
        val color = if (active) scheme.accent else scheme.muted
        binding.ivNowPlayingEqIcon.imageTintList = ColorStateList.valueOf(color)
        binding.tvNowPlayingEqText.setTextColor(color)
        binding.tvNowPlayingEqText.text = if (active) {
            AppLanguageManager.translateString(AudioSettingsRepository.activeEqPresetName)
        } else {
            "EQ"
        }
    }

    private fun updateNowPlayingSignalStyle(state: PlaybackState) {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        val cleanStatus = state.signalStatusBadge.removePrefix("✓ ").trim()
        binding.tvBitPerfectStatus.text = cleanStatus
        if (state.isActuallyBitPerfect) {
            val bpColor = if (AudioSettingsRepository.isObsidianGold) {
                android.graphics.Color.parseColor("#E8C574")
            } else {
                scheme.accent
            }
            binding.ivBitPerfectIcon.imageTintList = ColorStateList.valueOf(bpColor)
            binding.tvBitPerfectStatus.setTextColor(bpColor)
        } else {
            val dotColor = androidx.core.graphics.ColorUtils.setAlphaComponent(scheme.muted, 190)
            val labelColor = androidx.core.graphics.ColorUtils.setAlphaComponent(scheme.text, 215)
            binding.ivBitPerfectIcon.imageTintList = ColorStateList.valueOf(dotColor)
            binding.tvBitPerfectStatus.setTextColor(labelColor)
        }
    }

    private fun formatCompactNowPlayingVolumeLabel(): String {
        val raw = AudioPlayerController.getNowPlayingVolumeLabel()
        if (raw.contains("Locked", ignoreCase = true)) {
            return "0 dB"
        }
        val dbMatch = Regex("""(-?\d+(?:\.\d+)?\s*dB)""").find(raw)
        if (dbMatch != null && !raw.contains("0 dB DSP", ignoreCase = true)) {
            return dbMatch.groupValues[1].replace("-0.0 dB", "0 dB").replace("0.0 dB", "0 dB")
        }
        val pctMatch = Regex("""(\d+%)""").find(raw)
        if (pctMatch != null) {
            return pctMatch.groupValues[1]
        }
        val pct = (AudioPlayerController.volumeFraction.value * 100f).toInt().coerceIn(0, 100)
        return "$pct%"
    }

    private fun updateNowPlayingRepeatUi(mode: RepeatMode) {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        binding.btnNowPlayingRepeat.backgroundTintList = null
        when (mode) {
            RepeatMode.ONE -> {
                binding.ivNowPlayingRepeatIcon.imageTintList = ColorStateList.valueOf(scheme.accent)
                binding.tvNowPlayingRepeatText.setTextColor(scheme.accent)
                binding.tvNowPlayingRepeatText.text = tr("Ulangi 1", "Repeat 1")
            }
            RepeatMode.ALL -> {
                binding.ivNowPlayingRepeatIcon.imageTintList = ColorStateList.valueOf(scheme.accent)
                binding.tvNowPlayingRepeatText.setTextColor(scheme.accent)
                binding.tvNowPlayingRepeatText.text = tr("Ulangi", "Repeat")
            }
            RepeatMode.OFF -> {
                binding.ivNowPlayingRepeatIcon.imageTintList = ColorStateList.valueOf(scheme.muted)
                binding.tvNowPlayingRepeatText.setTextColor(scheme.muted)
                binding.tvNowPlayingRepeatText.text = tr("Ulangi", "Repeat")
            }
        }
    }

    /* -------------------------------------------------------------
     * Track & Folder Options Menus (Page 2 Interactions)
     * ------------------------------------------------------------- */
    private fun showTrackOptionsDialog(index: Int, track: AudioTrack) {
        val isLiked = track.isLiked
        val likeOption = if (isLiked) tr("Hapus dari Disukai", "Remove from Liked Songs") else tr("Sukai Lagu (Disukai)", "Like Song (Liked Songs)")
        val options = arrayOf(
            likeOption,
            tr("Tambahkan ke Playlist", "Add to Playlist"),
            tr("Tambahkan ke Antrean", "Add to Queue"),
            tr("Putar Berikutnya", "Play Next"),
            tr("Detail Format Audio", "Audio Format Details")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(track.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val newLiked = !isLiked
                        lifecycleScope.launch(Dispatchers.IO) {
                            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
                            db.setTrackLiked(track.id, newLiked)
                            allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
                            withContext(Dispatchers.Main) {
                                refreshLibraryView()
                                val msg = if (newLiked) tr("Ditambahkan ke Disukai", "Added to Liked Songs") else tr("Dihapus dari Disukai", "Removed from Liked Songs")
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    1 -> showAddToPlaylistDialog(track)
                    2 -> {
                        AudioPlayerController.addToQueue(track)
                        Toast.makeText(this, tr("Ditambahkan ke antrean", "Added to queue"), Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        AudioPlayerController.playNext(track)
                        Toast.makeText(this, tr("Akan diputar berikutnya", "Playing next"), Toast.LENGTH_SHORT).show()
                    }
                    4 -> showTechnicalDetailsDialog(track)
                }
            }
            .show()
    }

    private fun showAddToPlaylistDialog(track: AudioTrack) {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = HiresiaLibraryDatabase.getInstance(this@MainActivity)
            val playlists = db.getAllPlaylists()
            withContext(Dispatchers.Main) {
                val items = mutableListOf(tr("+ Buat Playlist Baru", "+ Create New Playlist"))
                items.addAll(playlists.map { it.name })

                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(tr("Tambahkan ke Playlist", "Add to Playlist"))
                    .setItems(items.toTypedArray()) { _, which ->
                        if (which == 0) {
                            showCreatePlaylistDialog(trackToAdd = track)
                        } else {
                            val selected = playlists[which - 1]
                            lifecycleScope.launch(Dispatchers.IO) {
                                db.addTrackToPlaylist(selected.id, track.id)
                                withContext(Dispatchers.Main) {
                                    loadPlaylists()
                                    Toast.makeText(this@MainActivity, tr("Ditambahkan ke '${selected.name}'", "Added to '${selected.name}'"), Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    .show()
            }
        }
    }

    private fun showFolderItemOptionsMenu(item: FolderItem) {
        if (item.isDirectory) {
            val options = arrayOf(
                tr("Buka Folder", "Open Folder"),
                tr("Putar Semua Lagu di Sini", "Play All Songs Here"),
                tr("🛑 Berhenti Scan (Hapus dari Pustaka)", "🛑 Stop Scanning (Remove from Library)")
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(item.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            navigateIntoFolder(item.path)
                        }
                        1 -> {
                            lifecycleScope.launch(Dispatchers.IO) {
                                val folderSongs = allTracks.filter { it.path.startsWith(item.path) }
                                withContext(Dispatchers.Main) {
                                    if (folderSongs.isNotEmpty()) {
                                        AudioPlayerController.setPlaylist(folderSongs, 0)
                                        Toast.makeText(this@MainActivity, tr("Memutar ${folderSongs.size} lagu di folder ini", "Playing ${folderSongs.size} songs in this folder"), Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(this@MainActivity, tr("Tidak ada lagu di folder ini", "No songs in this folder"), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                        2 -> {
                            MaterialAlertDialogBuilder(this)
                                .setTitle(tr("Berhenti Scan Folder?", "Stop Scanning Folder?"))
                                .setMessage(tr("Folder '${item.name}' dan seluruh lagunya akan dihapus dari pustaka aplikasi.", "Folder '${item.name}' and all its songs will be removed from the app library."))
                                .setPositiveButton(tr("Hapus & Berhenti Scan", "Remove & Stop Scan")) { _, _ ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        MediaRepository.removeFolderAndSongs(this@MainActivity, item)
                                        allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
                                        withContext(Dispatchers.Main) {
                                            if (currentFolderPath == item.path || currentFolderPath.startsWith(item.path)) {
                                                folderBackStack.clear()
                                                currentFolderPath = "ROOT"
                                            }
                                            Toast.makeText(this@MainActivity, tr("Folder '${item.name}' dihentikan dari scan", "Stopped scanning folder '${item.name}'"), Toast.LENGTH_SHORT).show()
                                            loadMediaLibrary()
                                            loadFolderItems()
                                        }
                                    }
                                }
                                .setNegativeButton(tr("Batal", "Cancel"), null)
                                .show()
                        }
                    }
                }
                .show()
        } else if (item.audioTrack != null) {
            showTrackOptionsDialog(0, item.audioTrack)
        }
    }

    private fun showTechnicalDetailsDialog(track: AudioTrack) {
        val dispPath = StoragePathUtils.getDisplayablePath(this, track.rawPath.ifEmpty { track.path })
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Detail Teknis Format", "Technical Format Details"))
            .setMessage(
                tr(
                    """
                    Judul: ${track.title}
                    Artis: ${track.artist}
                    Album: ${track.album}
                    Format: ${track.technicalFormatString}
                    Lokasi: $dispPath
                    Ukuran: ${String.format(Locale.US, "%.2f MB", track.sizeBytes / (1024.0 * 1024.0))}
                    """.trimIndent(),
                    """
                    Title: ${track.title}
                    Artist: ${track.artist}
                    Album: ${track.album}
                    Format: ${track.technicalFormatString}
                    Location: $dispPath
                    Size: ${String.format(Locale.US, "%.2f MB", track.sizeBytes / (1024.0 * 1024.0))}
                    """.trimIndent()
                )
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
            }
            if (device != null && UsbAudioDeviceManager.isUsbAudioDevice(device)) {
                UsbAudioDeviceManager.connectDevice(device)
            }
        }
    }

    private fun handleIncomingAudioIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        lifecycleScope.launch {
            val track = MediaRepository.importFromUri(this@MainActivity, uri)
            if (track != null) {
                MediaRepository.saveCustomTracks(this@MainActivity, listOf(track))
                allTracks = MediaRepository.loadLocalTracks(this@MainActivity)
                val idx = allTracks.indexOfFirst { it.path == track.path }
                AudioPlayerController.setPlaylist(allTracks, if (idx != -1) idx else 0)
                Toast.makeText(this@MainActivity, "Memutar: ${track.title}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000).toInt()
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    override fun onDestroy() {
        audiophileVolumeController.release()
        super.onDestroy()
    }
}
