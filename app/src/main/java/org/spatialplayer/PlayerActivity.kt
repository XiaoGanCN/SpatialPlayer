package org.spatialplayer

import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.ui.AspectRatioFrameLayout
import org.spatialplayer.databinding.ActivityPlayerBinding
import org.spatialplayer.media.Chapter
import org.spatialplayer.media.DecoderPolicy
import org.spatialplayer.media.DecoderProfile
import org.spatialplayer.media.DeviceCapabilities
import org.spatialplayer.media.FfmpegCodecs
import org.spatialplayer.media.MatroskaChapters
import org.spatialplayer.media.MediaTrack
import org.spatialplayer.media.MediaTracks
import org.spatialplayer.media.PlaybackEngine
import org.spatialplayer.media.PlaybackReport
import org.spatialplayer.media.PlayerEngine
import org.spatialplayer.media.PlayerSample
import org.spatialplayer.media.UpmixMatrix
import org.spatialplayer.media.UpmixMode
import org.spatialplayer.ui.ChipFade
import org.spatialplayer.ui.ChipStrip
import org.spatialplayer.ui.GlassInstaller
import org.spatialplayer.ui.Haptics
import org.spatialplayer.ui.InspectorSheet
import org.spatialplayer.ui.OverflowSheet
import org.spatialplayer.ui.PlayerAnimation
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_AUDIO_PREFIX
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_CHAPTER_PREFIX
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_TEXT_PREFIX
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_TEXT_SHOW_ALL
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_UPMIX_ADVANCED
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_UPMIX_PREFIX
import org.spatialplayer.ui.PlayerGestureController
import org.spatialplayer.ui.PlayerPanels
import org.spatialplayer.ui.TextSpans
import org.spatialplayer.ui.VideoRectCalculator
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The player.
 *
 * Owns decode policy (through [PlayerEngine]), presentation (scaling, subtitles, ambient glow) and
 * the chrome. Everything that decides *how* a file is played is here or in the engine; the views
 * only report what the user asked for.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : AppCompatActivity(), PlayerEngine.Listener, InspectorSheet.Callback,
    PlayerGestureController.Host {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var engine: PlayerEngine
    private val settings by lazy { SettingsStore(this) }

    private lateinit var gestures: PlayerGestureController

    /** Touch dispatch must not reach the controller before it and the player exist. */
    private var gesturesReady = false
    private lateinit var inspectorSheet: InspectorSheet
    private val panels by lazy { PlayerPanels(this, inspectorSheet, settings) }

    /** The capsule's overflow: speed, scaling, subtitles and audio. */
    private lateinit var overflowSheet: OverflowSheet
    private val ambientHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var displayName: String = ""
    private var mimeType: String? = null
    private var artist: String? = null
    private var album: String? = null
    private var sizeBytes: Long = 0L
    private var mediaUri: Uri? = null

    private var lastSample: PlayerSample = PlayerSample.EMPTY
    private var mediaTracks: MediaTracks = MediaTracks.EMPTY
    private var videoSize: VideoSize? = null

    /**
     * Set when the sink refused the track's channel count, e.g. "7.1 → 5.1".
     *
     * The chip strip already reports the *current* layout, which after a downgrade reads "5.1" and
     * looks like the film was always 5.1. This records that it was not.
     */
    private var audioDownmixNote: String? = null

    /**
     * Set when the subtitle picker has been asked to ignore the cap, for this item only.
     *
     * Raising the stored cap instead would mean the setting the user chose is silently replaced by
     * "51" the first time they open a film with a lot of tracks, and every later item would list all
     * of its tracks too.
     */
    private var subtitleVisibleCount = 8

    /** Last downmix note written to the log, so the per-tick chip rebuild does not repeat it. */
    private var lastDownmixNote: String? = null

    /** Whether the current item has a picture, once its tracks have been seen. See [hasVideo]. */
    private var itemHasVideo: Boolean? = null

    /**
     * Chapters found in the current item, empty when there are none or the container is not Matroska.
     *
     * Read once per item on a background thread: the reference film is a 70 GB remux, and walking its
     * element tree on the main thread would stall the first frame.
     */
    private var chapters: List<Chapter> = emptyList()
    private var chapterJob: Job? = null
    private var refreshJob: Job? = null
    private var isScrubbing = false

    /** Guards the one-shot recompute `onConfigurationChanged` schedules; see [scheduleVideoRectRefresh]. */
    private var videoRectRefreshPosted = false

    /** The debug-only panel probe's receiver, so it can be unregistered with the activity. */
    private var panelProbeReceiver: BroadcastReceiver? = null

    /**
     * Whether `onStop` had to leave the background decision open because the tracks were not in yet.
     *
     * Answered by `onEngineTracksChanged`, and cleared on resume: an activity that is stopped with
     * this set is one whose item's background policy has not been applied.
     */
    private var deferredBackgroundDecision = false

    /** Fractional volume position while dragging; Float.MIN_VALUE means "resync from the system". */
    private var volumeAccumulator: Float = Float.MIN_VALUE

    /** Playback position at the start of a scrub, and its current target. */
    private var scrubAnchorMs = 0L
    private var scrubTargetMs = 0L

    /**
     * Double-tap seek length, in ms.
     *
     * Owned by the activity rather than the player: Media3 exposes the seek increments only as
     * getters, and the only way to change them is to rebuild the player, which is far too heavy to do
     * while a slider is being dragged. The gesture controller and the repeatable skip buttons read
     * this value directly, so a double tap and a skip button move by the same amount. A headset's own
     * skip button stays at its own fixed length, which is the platform's business.
     *
     * Persisted because a preferred jump length is a habit, not a per-session choice.
     */
    private var doubleTapJumpMs: Long = SettingsStore.DEFAULT_JUMP_MS
        set(value) {
            val clamped = value.coerceIn(SettingsStore.MIN_JUMP_MS, SettingsStore.MAX_JUMP_MS)
            field = clamped
            if (::gestures.isInitialized) gestures.doubleTapJumpMs = clamped
            settings.doubleTapJumpMs = clamped
        }

    /** Subtitle tuning, adjustable from the subtitle panel while playing. */
    private var subtitleSizeSp: Float = 0f
    private var subtitlePositionFraction: Float = 0f
    private var subtitleGlassBackground: Boolean = false
    private var subtitlePreviewActive: Boolean = false
    private var lastCueHasBitmap: Boolean = false
    private var lastCueText: CharSequence? = null
    private lateinit var headTracking: org.spatialplayer.media.HeadTrackingController
    private var spatialAvailableCached: Boolean = false
    private var lastHeadTrackPanelPushMs: Long = 0L
    private var lastHeadTrackPanelState: org.spatialplayer.media.HeadTrackingController.State? = null
    @Volatile private var cachedRootHdrSummary: String? = null
    private var lastRootHdrProbeMs = 0L
    private var lastTimeCurrentSec = -1L
    private var lastTimeRemainingSec = -1L
    private val hitLocation = IntArray(2)
    private var cachedCapsuleControls: List<View>? = null
    private var lastWrittenBrightnessInt = -1
    private var brightnessModeVerified = false

    private var scaleMode = VideoRectCalculator.SCALE_FIT
    private var userZoom = 1f
    private var ambientEnabled = true
    private var locked = false
    private var templateRect = Rect()

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }

    private val pickSubtitle =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            attachSubtitle(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (settings.native4kDisplayMode) {
            org.spatialplayer.ui.HighRefreshRate.applyDisplayMode(window, true)
        }
        createdDensityDpi = resources.configuration.densityDpi
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        // A video player that lets the panel sleep mid-film is broken. This is scoped to the
        // player window only, so the library list still follows the normal screen timeout.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // The engine outlives this screen when music is playing, so it comes from a holder rather
        // than being constructed here. See PlaybackEngine.
        engine = PlaybackEngine.acquire(this, this)
        if (engine.player == null) engine.build()
        if (BuildConfig.DEBUG && intent.getBooleanExtra("smoke_muted", false)) engine.player?.volume = 0f

        displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
            ?: intent.data?.lastPathSegment?.substringAfterLast('/')
            ?: engine.currentMediaTitle
            ?: "Untitled"
        mimeType = intent.getStringExtra(EXTRA_MIME_TYPE) ?: engine.currentMediaMime
        artist = intent.getStringExtra(EXTRA_ARTIST)
        album = intent.getStringExtra(EXTRA_ALBUM)
        sizeBytes = intent.getLongExtra(EXTRA_SIZE_BYTES, 0L)
        mediaUri = intent.data ?: engine.currentMediaUri

        // Pre-warm MediaCodecList off the main thread before the first frame arrives.
        lifecycleScope.launch(Dispatchers.Default) { hardwareDecoderNames }

        binding.playerView.player = engine.player
        configurePlayerView()
        ChipFade.attach(binding.playerChipScroll, binding.playerChipFade)
        // Started here rather than when playback begins so the session exists from the first frame;
        // the notification itself only appears once there is sound (see PlaybackService).
        startService(Intent(this, PlaybackService::class.java))
        attachGlassBackdrop()

        gestures = PlayerGestureController(this, this)
        applySettings()
        gestures.verticalGain = settings.verticalGain
        // Restores the saved jump length, and through the setter also configures the controller and
        // the player's seek increments.
        doubleTapJumpMs = settings.doubleTapJumpMs
        // The controller scales drags by the viewport, so it must be told the real size. It was
        // never being given it, which left viewWidth/viewHeight at 1: every vertical delta then
        // saturated its per-event cap and a short drag moved the volume by many steps at once.
        binding.controlsOverlay.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            gestures.setViewport(r - l, b - t)
            // Sensitivity is measured against the window, not the picture; see the controller.
            gestures.setDragReferenceHeight(binding.gestureLayer.height)
            if (subtitleGlassBackground) {
                binding.glassSubtitleOverlay.setStyle(subtitleSizeSp, subtitlePositionFraction, b - t)
            }
        }
        binding.controlsOverlay.post {
            gestures.setViewport(binding.controlsOverlay.width, binding.controlsOverlay.height)
        }
        gesturesReady = true

        // Where the picture sits is a function of the player view's size, so a genuine size change is
        // a reason to recompute. Note that this fires *before* the new geometry can be read during a
        // rotation, which is why `onConfigurationChanged` also schedules a refresh rather than
        // relying on this listener - see `scheduleVideoRectRefresh`.
        binding.playerView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) updateVideoRect()
        }

        inspectorSheet = InspectorSheet(this).apply {
            callback = this@PlayerActivity
            onPreviewScrubChanged = { panel, active ->
                if (panel == InspectorSheet.Panel.SUBTITLES) {
                    subtitlePreviewActive = active
                    applySubtitleStyle()
                }
            }
            onHeadTrackingDialDragged = { stageYawDeg, commitAnchor ->
                if (headTracking.state.mode == org.spatialplayer.media.HeadTrackingController.Mode.SYSTEM) {
                    settings.headTrackingCenterMode = SettingsStore.HT_CENTER_LOCKED
                }
                headTracking.setCenterOffsetFromHead(stageYawDeg, commitAnchor)
            }
            onHeadTrackingRecenter = {
                headTracking.recenterNow()
                showFeedback("Head tracking recentered")
            }
        }
        overflowSheet = OverflowSheet(this)
        spatialAvailableCached = DeviceCapabilities.spatialSnapshot(this).available
        headTracking = org.spatialplayer.media.HeadTrackingController(this) { state ->
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                updateHeadTrackingIndicator(state)
                inspectorSheet.updateHeadTrackingState(state)
                if (inspectorSheet.isOpen && inspectorSheet.shownPanel == InspectorSheet.Panel.HEAD_TRACKING) {
                    val now = android.os.SystemClock.uptimeMillis()
                    val prev = lastHeadTrackPanelState
                    val statusChanged = prev == null ||
                        prev.mode != state.mode ||
                        prev.rootActive != state.rootActive ||
                        prev.sensorAvailable != state.sensorAvailable ||
                        prev.rootError != state.rootError ||
                        prev.transport != state.transport
                    if (statusChanged || now - lastHeadTrackPanelPushMs >= 200L) {
                        lastHeadTrackPanelPushMs = now
                        lastHeadTrackPanelState = state
                        panels.populateHeadTrackingPanel(state)
                    }
                }
            }
        }

        setUpControls()
        updateHeadTrackingIndicator(headTracking.state)
        setUpBackHandling()
        updateTitle()
        startRefreshLoop()

        mediaUri?.let { uri ->
            openMediaUri(uri)
        }
    }

    private fun openMediaUri(uri: Uri) {
        binding.seekPreview.setMedia(uri)
        // Reopened from the media notification: the engine is already on this item, so attaching
        // to it is the whole job. Rebuilding the media item would restart the track from zero and
        // drop the notification's position.
        val alreadyLoaded = engine.currentMediaUri == uri
        if (!alreadyLoaded) {
            itemHasVideo = null
            audioDownmixNote = null
            lastDownmixNote = null
            engine.setMedia(
                uri = uri,
                mimeType = mimeType
                    ?: PlayerEngine.mimeForExtension(displayName.substringAfterLast('.', "")),
                title = displayName,
                artist = artist,
                album = album,
            )
            engine.prepare()
        }

        // Pick up where this item was left off, if it was played earlier in this session.
        val remembered = PlaybackMemory.positionFor(uri)
        if (!alreadyLoaded && remembered > RESUME_MIN_MS) {
            engine.player?.seekTo(remembered)
            showFeedback(getString(R.string.resuming_at, TextSpans.timecode(remembered)))
        }

        if (!alreadyLoaded) {
            engine.play()
            discoverSidecarSubtitles(uri)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newUri = intent.data ?: return
        if (newUri == mediaUri) return
        rememberPlaybackPosition()
        displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
            ?: newUri.lastPathSegment?.substringAfterLast('/')
            ?: "Untitled"
        mimeType = intent.getStringExtra(EXTRA_MIME_TYPE)
        artist = intent.getStringExtra(EXTRA_ARTIST)
        album = intent.getStringExtra(EXTRA_ALBUM)
        sizeBytes = intent.getLongExtra(EXTRA_SIZE_BYTES, 0L)
        mediaUri = newUri
        updateTitle()
        openMediaUri(newUri)
    }

    // ------------------------------------------------------------------ configuration

    private fun configurePlayerView() {
        binding.playerView.useController = false
        // Replaced Android's native Material spinner with AppleBufferingView.
        binding.playerView.setShowBuffering(androidx.media3.ui.PlayerView.SHOW_BUFFERING_NEVER)
        binding.playerView.setShutterBackgroundColor(android.graphics.Color.BLACK)
        binding.playerView.setKeepContentOnPlayerReset(true)
        binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        binding.playerView.clipChildren = false
        binding.playerView.clipToPadding = false
        (binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) as? ViewGroup)?.apply {
            clipChildren = false
            clipToPadding = false
        }
        binding.playerChips.setOnClickListener {
            showInspector(InspectorSheet.Panel.INSPECTION)
        }

        // Subtitles: readable defaults, no baked-in styling fighting the design.
        // The glass capsule refracts the video behind it. The backdrop has to be the surface that
        // actually holds the picture, since a SurfaceView is composited outside the window.
        val density = resources.displayMetrics.density
        binding.controlGlass.cornerRadiusPx = density * CONTROL_GLASS_RADIUS_DP
        // A wide bevel on a control-height capsule: the bend has to happen over most of the pane's
        // short side or the rim reads as a thin outline rather than as thickness.
        binding.controlGlass.bevelWidthPx = density * CONTROL_GLASS_BEVEL_DP
        binding.controlGlass.refractionPx = density * CONTROL_GLASS_REFRACT_DP
        binding.controlGlass.refractionFalloff = 1.6f
        binding.controlGlass.dispersionStrength = 0.10f
        binding.controlGlass.specularStrength = 1f
        binding.controlGlass.blurRadiusPx = 14f
        binding.controlGlass.saturation = 1.06f

        // The buttons and cards around the picture become the same material as the capsule. Their
        // views exist by now, so the roles are set here and the walk runs after the first layout.
        tagGlassSurfaces()
        binding.root.post { GlassInstaller.apply(binding.root) }

        applySubtitleStyle()
    }

    private fun setUpControls() {
        binding.buttonSpeed.setOnClickListener { showInspector(InspectorSheet.Panel.SPEED) }
        binding.buttonBack.setOnClickListener {
            if (inspectorSheet.isOpen) inspectorSheet.hide() else finish()
        }

        binding.buttonPlayPause.setOnClickListener { togglePlayPause() }
        binding.centerPlayPause.setOnClickListener { togglePlayPause() }

        // The skip buttons follow the same configurable length as a double tap, so the two never
        // disagree about what "jump" means.
        binding.buttonRewind.setOnClickListener { seekBy(-doubleTapJumpMs) }
        binding.buttonForward.setOnClickListener { seekBy(doubleTapJumpMs) }

        // Speed, scaling, subtitles and audio no longer fit in a single-row capsule. They are behind
        // one overflow button, and each row in the sheet carries its current value, so the state the
        // old row of buttons showed at a glance is still one tap away rather than hidden.
        binding.buttonMore.setOnClickListener { showOverflowSheet() }

        binding.buttonHeadTrack.setOnClickListener {
            showInspector(InspectorSheet.Panel.HEAD_TRACKING)
        }
        binding.buttonHeadTrack.setOnLongClickListener {
            headTracking.recenterNow()
            Haptics.touch(binding.buttonHeadTrack)
            showFeedback(
                if (headTracking.state.mode == org.spatialplayer.media.HeadTrackingController.Mode.LOCKED) {
                    "Center locked"
                } else {
                    "Head tracking recentered"
                },
            )
            true
        }

        // The live readouts. These are the primary way in, so they sit in the chrome rather than
        // hiding behind a long-press.
        binding.buttonInspect.setOnClickListener {
            showInspector(InspectorSheet.Panel.INSPECTION)
        }

        binding.buttonMetadata.setOnClickListener {
            showInspector(InspectorSheet.Panel.METADATA)
        }

        binding.seekBar.listener = object : org.spatialplayer.ui.SeekBarView.Listener {
            override fun onScrubStart() {
                isScrubbing = true
                Haptics.touch(binding.seekBar)
                showControls()
                cancelControlsTimeout()
                val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                binding.seekPreview.startScrub(mediaUri, engine.hasVideo, landscape)
            }

            override fun onScrubMove(fraction: Float) {
                val duration = lastSample.durationMs
                if (duration > 0) {
                    val position = (duration * fraction).toLong()
                    binding.timeCurrent.text = TextSpans.timecode(position)
                    binding.timeRemaining.text = "-" + TextSpans.timecode(duration - position)
                    binding.seekPreview.updateScrub(
                        positionMs = position,
                        fraction = fraction,
                        seekBar = binding.seekBar,
                        anchorTopView = binding.controlGlass,
                        parentOverlay = binding.controlsOverlay,
                    )
                }
            }

            override fun onScrubCancel() {
                isScrubbing = false
                lastTimeCurrentSec = -1L
                lastTimeRemainingSec = -1L
                binding.seekPreview.endScrub()
                updateProgress()
                showControlsTemporarily()
            }

            override fun onScrubStop(fraction: Float) {
                val duration = engine.player?.duration ?: 0L
                if (duration > 0) {
                    engine.player?.seekTo((duration * fraction).toLong().coerceAtLeast(0L))
                }
                isScrubbing = false
                lastTimeCurrentSec = -1L
                lastTimeRemainingSec = -1L
                binding.seekPreview.endScrub()
                Haptics.release(binding.seekBar)
                showControlsTemporarily()
            }
        }

        binding.buttonDismissError.setOnClickListener {
            PlayerAnimation.hide(binding.errorCard)
        }

        // The precise error text is the whole point of the card, so make it easy to hand over.
        binding.buttonCopyError.setOnClickListener {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(
                ClipData.newPlainText("SpatialPlayer error", binding.errorText.text),
            )
            showFeedback(getString(R.string.copied))
        }

        // Long-press the inspect button jumps straight to the decoder panel.
        binding.buttonInspect.setOnLongClickListener {
            showInspector(InspectorSheet.Panel.DECODER)
            true
        }

        // Long-press the play button opens the decoder sheet: discoverable but not in the way.
        binding.buttonPlayPause.setOnLongClickListener {
            showInspector(InspectorSheet.Panel.DECODER)
            true
        }

        // Press and lift feedback for the chrome, from one place so every control matches. The
        // capsule's own listener for `buttonMore` is gone: this covers it, and doing both would
        // buzz twice on the same touch.
        listOf(
            binding.buttonBack,
            binding.buttonHeadTrack,
            binding.buttonInspect,
            binding.buttonMetadata,
            binding.buttonRewind,
            binding.buttonPlayPause,
            binding.buttonForward,
            binding.buttonMore,
            binding.centerPlayPause,
            binding.buttonDismissError,
            binding.buttonCopyError,
        ).forEach { Haptics.attachTo(it) }
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, binding.root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            positionChrome()
            insets
        }
    }

    /**
     * Applies the current subtitle size and vertical position.
     *
     * Both are adjustable because a single fixed choice cannot suit a phone held in one hand, a
     * landscape window, and a TV-style layout at once - and squashed or clipped subtitles are worse
     * than none.
     */
    private fun applySubtitleStyle() {
        val useGlass = subtitleGlassBackground && !lastCueHasBitmap
        val previewText = if (subtitlePreviewActive && lastCueText.isNullOrEmpty()) "Subtitle preview" else lastCueText
        binding.playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(true)
            setApplyEmbeddedFontSizes(false)
            setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, subtitleSizeSp)
            setBottomPaddingFraction(subtitlePositionFraction)
            visibility = if (useGlass) View.GONE else View.VISIBLE
            if (!useGlass) {
                if (subtitlePreviewActive && lastCueText.isNullOrEmpty()) {
                    setCues(listOf(androidx.media3.common.text.Cue.Builder().setText("Subtitle preview").build()))
                } else if (!subtitlePreviewActive && lastCueText.isNullOrEmpty() && !lastCueHasBitmap) {
                    setCues(emptyList())
                }
            }
        }
        binding.glassSubtitleOverlay.apply {
            visibility = if (useGlass) View.VISIBLE else View.GONE
            if (useGlass) warmUp()
            setStyle(subtitleSizeSp, subtitlePositionFraction, binding.playerRoot.height.coerceAtLeast(resources.displayMetrics.heightPixels))
            setCueText(if (useGlass) previewText else null, immediate = !useGlass)
        }
    }

    private fun updateHeadTrackingIndicator(state: org.spatialplayer.media.HeadTrackingController.State) {
        val show = spatialAvailableCached || state.sensorAvailable || state.spatialHeadTrackerAvailable ||
            state.mode != org.spatialplayer.media.HeadTrackingController.Mode.SYSTEM
        val targetVis = if (show) View.VISIBLE else View.GONE
        if (binding.buttonHeadTrack.visibility != targetVis) {
            binding.buttonHeadTrack.visibility = targetVis
        }
        binding.buttonHeadTrack.update(state)
        val desiredRole = if (state.mode != org.spatialplayer.media.HeadTrackingController.Mode.SYSTEM) {
            R.id.glass_role_button_active
        } else {
            R.id.glass_role_button
        }
        if (binding.buttonHeadTrack.tag != desiredRole) {
            binding.buttonHeadTrack.tag = desiredRole
            GlassInstaller.apply(binding.buttonHeadTrack)
        }
    }

    private fun resolveHeadTrackingMode(raw: String): org.spatialplayer.media.HeadTrackingController.Mode = when (raw) {
        SettingsStore.HT_CENTER_LOCKED -> org.spatialplayer.media.HeadTrackingController.Mode.LOCKED
        SettingsStore.HT_CENTER_FOLLOW -> org.spatialplayer.media.HeadTrackingController.Mode.FOLLOW
        else -> org.spatialplayer.media.HeadTrackingController.Mode.SYSTEM
    }

    private fun probeRootPanelHdrAsync() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastRootHdrProbeMs < 1_000L) return
        lastRootHdrProbeMs = now
        lifecycleScope.launch(Dispatchers.IO) {
            val summary = runCatching {
                val proc = ProcessBuilder(
                    "su",
                    "-c",
                    "dumpsys display | grep -E 'mAppliedHDR=|mHbmMode=|Display Brightness=|Display SdrBrightness=|mBaseDisplayInfo=' | head -n 8",
                ).redirectErrorStream(true).start()
                val text = proc.inputStream.bufferedReader().readText()
                proc.waitFor()
                if (proc.exitValue() != 0 || text.isBlank()) return@runCatching null
                val applied = Regex("mAppliedHDR=(\\w+)").find(text)?.groupValues?.get(1)
                val hbm = Regex("mHbmMode=([^\\s]+)").find(text)?.groupValues?.get(1)
                val br = Regex("Display Brightness=([0-9.]+)").find(text)?.groupValues?.get(1)?.toFloatOrNull()
                val sdr = Regex("Display SdrBrightness=([0-9.]+)").find(text)?.groupValues?.get(1)?.toFloatOrNull()
                val ratio = Regex("hdrSdrRatio\\s+([0-9.]+)").find(text)?.groupValues?.get(1)?.toFloatOrNull()
                buildString {
                    append(hbm ?: "unknown")
                    if (applied != null) append(" · applied=").append(applied)
                    if (ratio != null) append(String.format(Locale.US, " · %.2fx", ratio))
                    if (br != null && sdr != null) {
                        append(String.format(Locale.US, " (%.0f/%.0f nits)", br * 1000f, sdr * 1000f))
                    }
                }
            }.getOrNull()
            if (summary != null) {
                val changed = cachedRootHdrSummary != summary
                cachedRootHdrSummary = summary
                if (changed) {
                    runOnUiThread {
                        if (!isDestroyed) refreshOpenReadoutPanel()
                    }
                }
            }
        }
    }

    private fun updateTitle() {
        audioDownmixNote = null
        lastDownmixNote = null
        itemHasVideo = null
        lastCueHasBitmap = false
        lastCueText = null
        subtitleVisibleCount = 8
        lastTimeCurrentSec = -1L
        lastTimeRemainingSec = -1L
        loadChapters()
        binding.mediaTitle.text = displayName
        updateStreamChips()
    }

    // ------------------------------------------------------------------ transport

    private fun togglePlayPause() {
        val player = engine.player ?: return
        if (player.isPlaying) player.pause() else player.play()
        syncPlayPauseIcon()
        showControlsTemporarily()
    }

    private fun seekBy(deltaMs: Long) {
        val player = engine.player ?: return
        val duration = player.duration
        val target = (player.currentPosition + deltaMs).coerceAtLeast(0L)
        val clamped = if (duration > 0) target.coerceAtMost(duration) else target
        player.seekTo(clamped)
        showSeekFeedback(deltaMs)
        showControlsTemporarily()
    }

    /**
     * Reads the item's chapters in the background.
     *
     * Matroska is the only container handled: Media3 1.8 exposes no chapter API at all, so this is a
     * direct read of the EBML tree, and the parser knows nothing about MP4's `chpl` box. A file with
     * none - and every MP4 - simply reports none, which the panel says out loud rather than showing
     * an empty list.
     */
    private fun loadChapters() {
        chapterJob?.cancel()
        chapters = emptyList()
        val uri = mediaUri ?: return
        chapterJob = lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching {
                    val path = uri.path
                    val file = if (uri.scheme == "file" && path != null) File(path) else null
                    if (file != null && file.canRead()) {
                        MatroskaChapters.read(file)
                    } else {
                        contentResolver.openInputStream(uri)?.use { MatroskaChapters.read(it) }
                            ?: emptyList()
                    }
                }.getOrDefault(emptyList())
            }
            // A single chapter is a container quirk, not something worth offering a list of.
            chapters = if (found.size > 1) found else emptyList()
        }
    }

    /** The chapter containing [positionMs], or null when the item has none. */
    private fun chapterAt(positionMs: Long): Chapter? =
        chapters.lastOrNull { it.startMs <= positionMs }

    private fun populateChaptersPanel() {
        val choices = ArrayList<InspectorSheet.Choice>()
        val position = engine.player?.currentPosition ?: 0L

        if (chapters.isEmpty()) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.CHAPTERS,
                value = "no_chapters",
                title = getString(R.string.chapters_none),
                subtitle = "Chapters are read from Matroska files",
                selected = false,
                enabled = false,
            )
        }

        for ((index, chapter) in chapters.withIndex()) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.CHAPTERS,
                value = "$VALUE_CHAPTER_PREFIX$index",
                title = chapter.title ?: "Chapter ${index + 1}",
                subtitle = TextSpans.timecode(chapter.startMs),
                selected = chapterAt(position) === chapter,
                enabled = true,
                section = if (index == 0) getString(R.string.chapters) else null,
            )
        }

        inspectorSheet.setChoices(InspectorSheet.Panel.CHAPTERS, choices)
    }

    private fun handleChapterChoice(choice: InspectorSheet.Choice) {
        val index = choice.value.removePrefix(VALUE_CHAPTER_PREFIX).toIntOrNull() ?: return
        val chapter = chapters.getOrNull(index) ?: return
        engine.player?.seekTo(chapter.startMs)
        showFeedback(chapter.title ?: "Chapter ${index + 1}")
        populateChaptersPanel()
    }

    /**
     * The controls that do not fit in the capsule's single row.
     *
     * Every row opens a panel, and each panel lists all of its options with the current one marked.
     * Speed and scaling used to *change on tap*: they cycled to the next value, so there was no way
     * to see what the choices were or to go straight to the one you wanted - and getting back to the
     * first scaling mode meant cycling through all of them.
     */
    private fun showOverflowSheet() {
        val reuse=inspectorSheet.takeWindow()
        Log.d(TAG, "overflow sheet requested")
        hideControls()
        val speed = engine.player?.playbackParameters?.speed ?: 1f
        // The rows are not populated here: `InspectorSheet.show` pulls them through
        // `onPanelShown`, so a panel opens the same way from an overflow row and from a tab.
        overflowSheet.show(
            listOf(
                OverflowSheet.Action(
                    label = getString(R.string.speed),
                    detail = String.format(Locale.US, "%.2f×", speed),
                    iconRes = R.drawable.ic_speed,
                    run = { showInspector(InspectorSheet.Panel.SPEED) },
                ),
                OverflowSheet.Action(
                    label = getString(R.string.aspect_settings),
                    detail = scaleModeLabel(),
                    iconRes = R.drawable.ic_aspect,
                    run = { showInspector(InspectorSheet.Panel.SCALING) },
                ),
                OverflowSheet.Action(
                    label = getString(R.string.subtitle_settings),
                    detail = subtitleSummary(),
                    iconRes = R.drawable.ic_cc,
                    run = { showInspector(InspectorSheet.Panel.SUBTITLES) },
                ),
                OverflowSheet.Action(
                    label = getString(R.string.chapters),
                    detail = chapterSummary(),
                    iconRes = R.drawable.ic_chapters,
                    run = { showInspector(InspectorSheet.Panel.CHAPTERS) },
                ),
                OverflowSheet.Action(
                    label = getString(R.string.audio_settings),
                    detail = audioSummary(),
                    iconRes = R.drawable.ic_audio,
                    run = { showInspector(InspectorSheet.Panel.AUDIO) },
                ),
                OverflowSheet.Action("Playback",null,R.drawable.ic_play) {showInspector(InspectorSheet.Panel.PLAYBACK)},
                OverflowSheet.Action(
                    label = getString(R.string.head_tracking_title),
                    detail = headTrackingSummary(),
                    iconRes = R.drawable.ic_head_tracking,
                    run = { showInspector(InspectorSheet.Panel.HEAD_TRACKING) },
                ),
            ),
            // The sheet covers the capsule; leaving the chrome drawn underneath shows it through the
            // translucent rows. Take it away while the sheet is up and bring it back afterwards.
            dismissed = { showControlsTemporarily() },
            reuse = reuse,
        )
    }

    /** Playback rates offered, matching what Media3's `setPlaybackSpeed` handles cleanly. */
    private fun populateSpeedPanel() =
        panels.populateSpeedPanel(engine.player?.playbackParameters?.speed ?: 1f)

    private fun handleSpeedChoice(choice: InspectorSheet.Choice) {
        val speed = choice.value.toFloatOrNull() ?: return
        engine.player?.setPlaybackSpeed(speed)
        binding.buttonSpeed.text = String.format(Locale.US, "%.2g×", speed)
    }

    /** The current scaling mode's label; also what the overflow row shows. */
    private fun scaleModeLabel(): String = when (scaleMode) {
        VideoRectCalculator.SCALE_FIT -> getString(R.string.scale_fit)
        VideoRectCalculator.SCALE_FILL -> getString(R.string.scale_fill)
        VideoRectCalculator.SCALE_ZOOM -> getString(R.string.scale_zoom)
        else -> getString(R.string.scale_stretch)
    }

    private fun headTrackingSummary(): String {
        val st = if (::headTracking.isInitialized) headTracking.state else return "System"
        return when (st.mode) {
            org.spatialplayer.media.HeadTrackingController.Mode.LOCKED -> "Locked"
            org.spatialplayer.media.HeadTrackingController.Mode.FOLLOW ->
                String.format(Locale.US, "Follow %.0f°/s", st.followDegPerSec)
            org.spatialplayer.media.HeadTrackingController.Mode.SYSTEM -> "System"
        }
    }

    /** Short "what is playing" text for the overflow sheet, or null when there is nothing to say. */
    private fun audioSummary(): String? {
        val format = engine.player?.audioFormat ?: return null
        val layout = if (format.channelCount > 0) {
            PlaybackReport.channelLayout(format.channelCount)
        } else {
            null
        }
        val codec = format.sampleMimeType?.substringAfter('/')?.uppercase()
        return listOfNotNull(layout, codec).joinToString(" · ").ifEmpty { null }
    }

    /**
     * What the Subtitles row reports.
     *
     * "Off" and "this file has no subtitles at all" are different answers, and the row shows one of
     * them by having a value or not - a file with three tracks and none selected must not look like
     * a file that cannot have subtitles.
     */
    /**
     * "3 / 16" for the overflow row, or null when the item has no chapters.
     *
     * Null rather than "none": the row is only useful when there is something behind it, and a row
     * that opens an empty list is worse than no row.
     */
    private fun chapterSummary(): String? {
        if (chapters.size <= 1) return null
        val index = chapters.indexOfFirst { it === chapterAt(engine.player?.currentPosition ?: 0L) }
        return if (index >= 0) "${index + 1} / ${chapters.size}" else null
    }

    private fun subtitleSummary(): String? {
        val text = mediaTracks.text
        if (text.isEmpty()) return null
        val selected = mediaTracks.selectedText ?: return getString(R.string.subtitles_off)
        return selected.language ?: selected.label
    }

    /**
     * Applies a scaling mode.
     *
     * One place, because the resize mode, the stored value and the picture geometry have to move
     * together - the ambient wash follows the picture, and a stale rectangle puts its bands on top of
     * the frame.
     */
    private fun applyScaleMode(mode: Int) {
        scaleMode = mode
        // A mode change resets any pinch zoom, so the two controls never fight.
        userZoom = 1f
        binding.playerView.resizeMode = when (mode) {
            VideoRectCalculator.SCALE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoRectCalculator.SCALE_FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            VideoRectCalculator.SCALE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        updateVideoRect()
        showFeedback(scaleModeLabel())
    }

    /**
     * Reveals the chrome.
     *
     * `internal` rather than private so the debug panel probe can put the controls on screen
     * without injecting a tap: the chrome hides itself on an idle timer, and a probe that raced that
     * timer would fail for reasons that have nothing to do with what it is measuring.
     */
    internal fun showControls() {
        val wasShown = PlayerAnimation.isShown(binding.controlsOverlay)
        PlayerAnimation.show(binding.controlsOverlay)
        if (!wasShown) {
            syncVisibleProgressNow()
            if (::headTracking.isInitialized) binding.buttonHeadTrack.invalidate()
        }
    }

    private fun syncVisibleProgressNow() {
        val sample = engine.sample()
        lastSample = sample
        val seekable = sample.durationMs > 0 && engine.player?.isCurrentMediaItemSeekable == true
        if (binding.seekBar.isEnabled != seekable) binding.seekBar.isEnabled = seekable
        if (!isScrubbing && sample.durationMs > 0) {
            val fraction = sample.positionMs.toFloat() / sample.durationMs
            binding.seekBar.forceProgress(fraction)
            binding.seekBar.setBuffered(sample.bufferedMs.toFloat() / sample.durationMs)
            updateTimecodeViews(sample.positionMs, (sample.durationMs - sample.positionMs).coerceAtLeast(0L))
        }
    }

    private fun updateTimecodeViews(positionMs: Long, remainingMs: Long) {
        val curSec = positionMs / 1_000L
        if (curSec != lastTimeCurrentSec) {
            lastTimeCurrentSec = curSec
            binding.timeCurrent.text = TextSpans.timecode(positionMs)
        }
        val remSec = remainingMs / 1_000L
        if (remSec != lastTimeRemainingSec) {
            lastTimeRemainingSec = remSec
            binding.timeRemaining.text = "-" + TextSpans.timecode(remainingMs)
        }
    }

    private fun hideControls() {
        // Never hide chrome mid-scrub: seekPreview and seekBar live inside controlsOverlay.
        if (isScrubbing) return
        // `gone = true` parks the overlay at `INVISIBLE` once it has faded, so its buttons stop
        // taking touches. Without it a tap on the (invisible) Back, Inspect or Metadata button was
        // delivered to the button instead of starting a gesture, so nothing appeared to happen.
        PlayerAnimation.hide(binding.controlsOverlay, gone = true)
    }

    private var hideControlsRunnable: Runnable? = null

    /** Shows the chrome and (re)starts the idle countdown. Every interaction calls this. */
    private fun showControlsTemporarily(delayMs: Long = CONTROLS_TIMEOUT_MS) {
        showControls()
        hideControlsRunnable?.let { ambientHandler.removeCallbacks(it) }
        // While a sheet is up or the user is dragging the seek bar, keep the chrome visible.
        if (inspectorSheet.isOpen || isScrubbing) {
            hideControlsRunnable = null
            return
        }
        val runnable = Runnable {
            if (!isScrubbing && !inspectorSheet.isOpen) hideControls()
        }
        hideControlsRunnable = runnable
        ambientHandler.postDelayed(runnable, delayMs)
    }

    /** Cancels the idle countdown, e.g. while an error card needs the controls to stay reachable. */
    private fun cancelControlsTimeout() {
        hideControlsRunnable?.let { ambientHandler.removeCallbacks(it) }
        hideControlsRunnable = null
    }

    private fun showSeekFeedback(deltaMs: Long) {
        binding.seekFeedback.text = TextSpans.offset(deltaMs)
        PlayerAnimation.pulse(binding.seekFeedback)
    }

    private fun showFeedback(text: String) {
        binding.seekFeedback.text = text
        PlayerAnimation.pulse(binding.seekFeedback, holdMs = 800L)
    }

    private fun syncPlayPauseIcon() {
        val playing = engine.player?.isPlaying == true
        val icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        binding.buttonPlayPause.setImageResource(icon)
        binding.centerPlayPause.setImageResource(icon)
        binding.buttonPlayPause.contentDescription =
            getString(if (playing) R.string.pause else R.string.play)
    }

    // ------------------------------------------------------------------ gestures

    /**
     * Routes touches: anything inside the control chrome (or an open sheet) goes to the view that
     * owns it, and everything else - the picture, the letterbox, the empty parts of the overlay -
     * becomes a player gesture.
     *
     * This is done here rather than with an `OnTouchListener` on the gesture layer because the
     * controls overlay is a full-size sibling drawn above that layer and swallows its touches, so
     * gestures stopped working entirely whenever the chrome was visible.
     */
    private var touchOnControl = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!gesturesReady) return super.dispatchTouchEvent(ev)

        // A sheet is a separate window, so anything arriving here while one is open belongs to it.
        if (inspectorSheet.isOpen || overflowSheet.isOpen) return super.dispatchTouchEvent(ev)

        // The chip strip keeps its own touches when it is on screen. Without this the gesture layer
        // claims every drag outside the capsule, so a horizontal drag across the chips adjusted the
        // volume or scrubbed instead of scrolling them - which left the last chips unreachable and
        // permanently half under the fading edge, since a fade that never moves off a chip reads as
        // a broken pill rather than as "scroll for more".
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touchOnControl = isInsideControls(ev.rawX, ev.rawY) || isInsideChips(ev.rawX, ev.rawY)
        }
        val inside = touchOnControl
        if (!inside) {
            if (gestures.onTouchEvent(ev)) return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * True when the point falls on one of the capsule's controls, so that control keeps priority.
     *
     * Deliberately tests the individual controls and not the capsule's bounds. The capsule is a
     * full-width floating bar, and while the chrome sits *over* the picture - which is the whole
     * point, glass needs something behind it to refract - a bounds test turns the entire pill into a
     * dead band that swallows vertical drags. Dragging up from the middle of the screen to raise the
     * volume would do nothing at all.
     *
     * The glass between and around the buttons is not a control, so it behaves like the picture:
     * a tap there toggles the chrome and a drag adjusts whatever the drag is over.
     */
    /** True when the point falls on the status chip strip, which scrolls. See [dispatchTouchEvent]. */
    private fun isInsideChips(rawX: Float, rawY: Float): Boolean {
        val scroll = binding.playerChipScroll
        if (!PlayerAnimation.isShown(binding.controlsOverlay)) return false
        if (!PlayerAnimation.isShown(scroll)) return false
        scroll.getLocationOnScreen(hitLocation)
        return rawX >= hitLocation[0] &&
            rawX <= hitLocation[0] + scroll.width &&
            rawY >= hitLocation[1] &&
            rawY <= hitLocation[1] + scroll.height
    }

    private fun isInsideControls(rawX: Float, rawY: Float): Boolean {
        if (!PlayerAnimation.isShown(binding.controlsOverlay)) return false
        // A small bleed keeps the touch target comfortable at the edges of each control.
        val bleed = 6f * resources.displayMetrics.density
        for (control in capsuleControls()) {
            if (control.width == 0 || control.height == 0 || !control.isShown) continue
            control.getLocationOnScreen(hitLocation)
            val left = hitLocation[0] - bleed
            val top = hitLocation[1] - bleed
            if (rawX >= left && rawX <= left + control.width + bleed * 2 &&
                rawY >= top && rawY <= top + control.height + bleed * 2
            ) {
                return true
            }
        }
        return false
    }

    private fun capsuleControls(): List<View> = cachedCapsuleControls ?: listOf(
        binding.buttonBack,
        binding.buttonHeadTrack,
        binding.buttonInspect,
        binding.buttonMetadata,
        binding.buttonSpeed,
        binding.buttonRewind,
        binding.buttonPlayPause,
        binding.buttonForward,
        binding.seekBar,
        binding.buttonMore,
    ).also { cachedCapsuleControls = it }

    override fun onSingleTap() {
        if (inspectorSheet.isOpen) return
        // Revealing the chrome arms the idle countdown; tapping it away does not need one. Without
        // this the chrome stayed up forever after a tap, because only the playback callbacks ever
        // started the timer.
        if (PlayerAnimation.isShown(binding.controlsOverlay)) {
            hideControls()
        } else {
            showControlsTemporarily()
        }
    }

    override fun onDoubleTap(forward: Boolean) {
        // Length is user-configurable (1/3/5/10s); the controller does not own the value.
        val step = gestures.doubleTapJumpMs
        seekBy(if (forward) step else -step)
    }

    override fun onScrubStart() {
        volumeAccumulator = Float.MIN_VALUE
        isScrubbing = true
        // Remember where the drag began; the gesture controller reports displacement from here.
        scrubAnchorMs = engine.player?.currentPosition ?: lastSample.positionMs
        scrubTargetMs = scrubAnchorMs
        showControls()
    }

    override fun onScrubMove(deltaMs: Long) {
        val duration = lastSample.durationMs
        if (duration <= 0) return
        // Duration is a Long; promote to Double for the fraction maths, then clamp as a Long.
        val target = (scrubAnchorMs + deltaMs)
            .coerceIn(0L, duration)
        scrubTargetMs = target
        showFeedback("${TextSpans.offset(target-scrubAnchorMs)}  ·  ${TextSpans.timecode(target)}")
        binding.timeCurrent.text = TextSpans.timecode(target)
        binding.seekBar.forceProgress((target.toFloat() / duration).coerceIn(0f, 1f))
    }

    override fun onScrubStop(deltaMs: Long) {
        val duration = engine.player?.duration ?: 0L
        if (duration > 0) {
            val target = (scrubAnchorMs + deltaMs)
                .coerceIn(0L, duration)
            engine.player?.seekTo(target)
            binding.seekBar.forceProgress((target.toFloat() / duration).coerceIn(0f, 1f))
        }
        isScrubbing = false
        lastTimeCurrentSec = -1L
        lastTimeRemainingSec = -1L
        showControlsTemporarily()
    }
    override fun onScrubCancel() {
        isScrubbing=false
        lastTimeCurrentSec = -1L
        lastTimeRemainingSec = -1L
        showControlsTemporarily()
    }

    override fun onZoom(scale: Float) {
        if (!scale.isFinite() || scale <= 0f) return
        val newZoom = (userZoom * scale).coerceIn(1f, 4f)
        if (newZoom == userZoom) return
        userZoom = newZoom
        updateVideoRect()
        showFeedback(String.format(Locale.US, "%.2f×", userZoom))
    }

    private var brightnessAccumulator = Float.MIN_VALUE
    private var hdrWindowBoostEnabled = true
    private var sdrTextureView: android.view.TextureView? = null
    private var usingSdrTextureView = false
    private var createdDensityDpi = 0

    override fun onBrightnessDelta(delta: Float) {
        if (android.provider.Settings.System.canWrite(this)) {
            // Keep window brightness un-overridden so Android's HDR HighBrightnessModeController
            // is never blocked by a per-window brightness lock.
            val attrs = window.attributes
            if (attrs.screenBrightness >= 0f) {
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = attrs
            }
            if (delta == 0f || brightnessAccumulator == Float.MIN_VALUE) {
                val sys = android.provider.Settings.System.getInt(
                    contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                    128,
                )
                brightnessAccumulator = (sys / 255f).coerceIn(0.01f, 1f)
                lastWrittenBrightnessInt = sys
                brightnessModeVerified = false
            }
            val previousPercent = (brightnessAccumulator * 100f).toInt()
            val applied = (brightnessAccumulator + delta).coerceIn(0.01f, 1f)
            brightnessAccumulator = applied
            if (delta != 0f) {
                if (!brightnessModeVerified) {
                    brightnessModeVerified = true
                    val mode = android.provider.Settings.System.getInt(
                        contentResolver,
                        android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                        android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                    )
                    if (mode != android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL) {
                        runCatching {
                            android.provider.Settings.System.putInt(
                                contentResolver,
                                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                            )
                        }
                    }
                }
                val sysValue = kotlin.math.round(applied * 255f).toInt().coerceIn(1, 255)
                if (sysValue != lastWrittenBrightnessInt) {
                    lastWrittenBrightnessInt = sysValue
                    runCatching {
                        android.provider.Settings.System.putInt(
                            contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS,
                            sysValue,
                        )
                    }
                }
            }
            val nextPercent = (applied * 100f).toInt()
            if (nextPercent != previousPercent) Haptics.tick(binding.gestureLayer)
            showFeedback(String.format(Locale.US, "Brightness %.0f%%", applied * 100f))
            return
        }

        val attrs = window.attributes
        val current = attrs.screenBrightness.takeIf { it >= 0f }
            ?: (android.provider.Settings.System.getInt(
                contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
                128,
            ) / 255f)
        val applied = (current + delta).coerceIn(0.01f, 1f)
        val previousPercent = (current * 100f).toInt()
        if ((applied * 100f).toInt() != previousPercent) Haptics.tick(binding.gestureLayer)
        attrs.screenBrightness = applied
        window.attributes = attrs
        showFeedback(String.format(Locale.US, "Brightness %.0f%%", applied * 100f))
    }

    /**
     * Switches the window between `COLOR_MODE_HDR` (API 34+) and `COLOR_MODE_DEFAULT` so displays
     * like Xperia 1 V unlock their full HDR brightness headroom while HDR video is playing.
     */
    private fun syncWindowHdrMode() {
        val isHdrStream = PlaybackReport.hdrLabel(engine.player?.videoFormat) != null
        val targetMode = if (isHdrStream && hdrWindowBoostEnabled) {
            android.content.pm.ActivityInfo.COLOR_MODE_HDR
        } else {
            android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT
        }
        if (window.colorMode != targetMode) {
            window.colorMode = targetMode
        }
    }

    /**
     * Votes for the panel's native 4K hardware mode (e.g. `1644×3840 @ 120 Hz` on Xperia 1 V)
     * when playing >1080p video and the setting is enabled, returning to the system default mode
     * for <=1080p/audio or when the player leaves the foreground.
     */
    private fun syncDisplayMode() {
        val vw = maxOf(videoSize?.width ?: 0, engine.player?.videoFormat?.width ?: 0)
        val vh = maxOf(videoSize?.height ?: 0, engine.player?.videoFormat?.height ?: 0)
        val wants4k = settings.native4kDisplayMode && engine.hasVideo && (vw > 1920 || vh > 1096)
        org.spatialplayer.ui.HighRefreshRate.applyDisplayMode(window, wants4k)
    }

    /**
     * Routes SDR video through a GPU `TextureView` when [SettingsStore.sdrGpuComposition] is enabled
     * so SDR gamma stays 100% consistent across all zoom levels (avoiding HWC vs GPU transfer shifts),
     * while always keeping HDR10 / HLG / Dolby Vision on native zero-copy `SurfaceView`.
     */
    private fun syncVideoOutputSurface() {
        val player = engine.player ?: return
        val surfaceView = binding.playerView.videoSurfaceView as? android.view.SurfaceView
        val isHdrStream = PlaybackReport.hdrLabel(player.videoFormat) != null
        val wantTexture = settings.sdrGpuComposition && engine.hasVideo && !isHdrStream
        if (wantTexture) {
            val tex = sdrTextureView ?: android.view.TextureView(this).also { tv ->
                val contentFrame = binding.playerView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)
                if (contentFrame != null) {
                    // Insert right after SurfaceView (index 1, below exo_shutter and subtitles)
                    // so subtitles stay visible above the TextureView video layer.
                    val insertIdx = if (surfaceView != null) {
                        (contentFrame.indexOfChild(surfaceView) + 1).coerceIn(0, contentFrame.childCount)
                    } else {
                        0
                    }
                    contentFrame.addView(
                        tv,
                        insertIdx,
                        ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                    )
                }
                sdrTextureView = tv
            }
            if (tex.visibility != View.VISIBLE) tex.visibility = View.VISIBLE
            if (!usingSdrTextureView) {
                usingSdrTextureView = true
                // Bind TextureView BEFORE hiding SurfaceView so SurfaceView's surfaceDestroyed
                // callback never clears the newly attached TextureView on ExoPlayer.
                if (surfaceView != null) player.clearVideoSurfaceView(surfaceView)
                player.setVideoTextureView(tex)
            }
            if (surfaceView != null && surfaceView.visibility != View.GONE) surfaceView.visibility = View.GONE
            binding.controlGlass.backdropTextureSource = tex
            binding.controlGlass.start()
        } else {
            val hadTexture = usingSdrTextureView
            usingSdrTextureView = false
            if (surfaceView != null && surfaceView.visibility != View.VISIBLE) surfaceView.visibility = View.VISIBLE
            sdrTextureView?.let { tv ->
                if (hadTexture) player.clearVideoTextureView(tv)
                if (tv.visibility != View.GONE) tv.visibility = View.GONE
            }
            if (surfaceView != null) {
                if (hadTexture) player.setVideoSurfaceView(surfaceView)
                binding.controlGlass.backdropSource = surfaceView
                binding.controlGlass.start()
            }
        }
    }

    /**
     * Volume drag.
     *
     * The accumulated fraction is kept rather than rounding each event, because a single small
     * movement is usually less than one step of the stream volume scale - rounding per event made
     * slow drags do nothing at all and then jump.
     */
    override fun onVolumeDelta(delta: Float) {
        val manager = audioManager ?: return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return

        val currentVol = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (volumeAccumulator == Float.MIN_VALUE) {
            volumeAccumulator = currentVol.toFloat()
        }

        val exact = volumeAccumulator + delta * max
        val next = exact.toInt().coerceIn(0, max)
        var displayedVol = currentVol
        if (next != currentVol) {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
            Haptics.tick(binding.gestureLayer)
            displayedVol = next
        }
        volumeAccumulator = exact.coerceIn(0f, max.toFloat())
        showFeedback("Volume ${(displayedVol * 100) / max}%")
    }

    // ------------------------------------------------------------------ ambient + geometry

    /**
     * Gives the glass capsule something to refract.
     *
     * The source must be the SurfaceView holding the picture; anything else would sample the window
     * canvas, which does not contain the video.
     */
    private fun attachGlassBackdrop() {
        syncVideoOutputSurface()
    }

    private fun startAmbientSampling() {
        val enabled=ambientEnabled && engine.hasVideo && !isInPictureInPictureMode
        binding.ambientGlow.visibility=if(enabled)View.VISIBLE else View.GONE
        binding.ambientGlow.glowEnabled=enabled
        binding.ambientGlow.intensity=.45f
        binding.controlGlass.setAmbientColors(if(enabled) { top,bottom,left,right ->
            binding.ambientGlow.setEdgeColors(top,bottom,left,right)
        } else null)
    }

    /**
     * Recomputes where the picture sits, then feeds that both to the ambient wash (so it knows
     * which bands are empty) and to the sampler (so it reads the picture and not the bars).
     */
    private fun updateVideoRect() {
        val container = binding.playerView
        val size = videoSize?.takeIf { it.width > 0 && it.height > 0 }
            ?: engine.player?.videoSize?.takeIf { it.width > 0 && it.height > 0 }
        val width = size?.width ?: 0
        val height = size?.height ?: 0

        val baseRect = if (width > 0 && height > 0) {
            VideoRectCalculator.compute(
                containerWidth = container.width,
                containerHeight = container.height,
                videoWidth = width,
                videoHeight = height,
                pixelWidthHeightRatio = size?.pixelWidthHeightRatio ?: 1f,
                rotationDegrees = 0, // VideoSize reports this as deprecated/alway-zero in Media3 1.8
                mode = scaleMode,
                userZoom = userZoom,
            )
        } else {
            Rect(0, 0, container.width, container.height)
        }
        val rect = if (userZoom > 1f && scaleMode != VideoRectCalculator.SCALE_ZOOM) {
            val cx = container.width * 0.5f
            val cy = container.height * 0.5f
            val halfW = baseRect.width() * 0.5f * userZoom
            val halfH = baseRect.height() * 0.5f * userZoom
            Rect((cx - halfW).toInt(), (cy - halfH).toInt(), (cx + halfW).toInt(), (cy + halfH).toInt())
        } else {
            baseRect
        }

        // Apply pinch-to-zoom to exo_content_frame (with clipChildren=false on PlayerView) so
        // SurfaceView's transparent window punch-through scales to fill the full screen with no
        // black letterbox clipping, while subtitles remain unscaled.
        val contentFrame = binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        val zoomTarget = contentFrame ?: binding.playerView.videoSurfaceView
        zoomTarget?.let { target ->
            if (target.width > 0 && target.height > 0) {
                target.pivotX = target.width * 0.5f
                target.pivotY = target.height * 0.5f
            }
            if (target.scaleX != userZoom || target.scaleY != userZoom) {
                target.scaleX = userZoom
                target.scaleY = userZoom
            }
        }
        if (contentFrame != null) {
            binding.playerView.videoSurfaceView?.let { surface ->
                if (surface.scaleX != 1f || surface.scaleY != 1f) {
                    surface.scaleX = 1f
                    surface.scaleY = 1f
                }
            }
        }

        templateRect = rect
        binding.ambientGlow.setVideoRect(rect)
        // The glass reads its backdrop out of the surface's own buffer, whose geometry the decoder
        // set to the frame size. PixelCopy addresses that rectangle in buffer pixels, so the glass
        // cannot work out where the pane sits in the picture without it.
        binding.controlGlass.setBackdropFrameSize(width, height)
        positionChrome()
    }

    /** Keep controls within stable system-bar and cutout insets in either orientation. */
    private fun positionChrome() {
        val overlay = binding.controlsOverlay
        overlay.post {
            if (isDestroyed) return@post
            val bars = ViewCompat.getRootWindowInsets(overlay)?.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            overlay.setPadding(bars?.left ?: 0, bars?.top ?: 0, bars?.right ?: 0, bars?.bottom ?: 0)
            val availableWidth = overlay.width - overlay.paddingLeft - overlay.paddingRight - dp(32f)
            if (availableWidth <= 0) return@post
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val inline = landscape && availableWidth >= dp(600f)
            val glass = binding.controlGlass
            val targetOrientation = if (inline) android.widget.LinearLayout.HORIZONTAL else android.widget.LinearLayout.VERTICAL
            val buttonSize = dp(if (landscape) 44f else 52f)
            if (glass.orientation != targetOrientation || binding.buttonPlayPause.layoutParams.width != buttonSize) {
                glass.orientation = targetOrientation
                binding.timelineRow.layoutParams = android.widget.LinearLayout.LayoutParams(
                    if (inline) 0 else ViewGroup.LayoutParams.MATCH_PARENT, dp(44f), if (inline) 1f else 0f)
                binding.transportRow.layoutParams = android.widget.LinearLayout.LayoutParams(
                    if (inline) dp(268f) else ViewGroup.LayoutParams.MATCH_PARENT, buttonSize).apply { marginStart = if (inline) dp(12f) else 0 }
                binding.buttonPlayPause.layoutParams = (binding.buttonPlayPause.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                    width = buttonSize; height = buttonSize
                }
            }
            val padH = dp(if (landscape) 12f else 14f)
            val padV = dp(if (landscape) 10f else 14f)
            if (glass.paddingLeft != padH || glass.paddingTop != padV) glass.setPadding(padH, padV, padH, padV)
            val params = binding.controlGlass.layoutParams as FrameLayout.LayoutParams
            val width = minOf(availableWidth, dp(if (landscape) 820f else 640f))
            if (params.width != width || params.bottomMargin != dp(if (landscape) 8f else 16f)) {
                params.width = width
                params.bottomMargin = dp(if (landscape) 8f else 16f)
                binding.controlGlass.layoutParams = params
            }
        }
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ lifecycle

    /**
     * Recomputes the picture geometry after a configuration change.
     *
     * The manifest handles orientation changes in-process (`configChanges="orientation|screenSize|…"`)
     * so playback is not interrupted by a rotation - which means the activity is *not* recreated, and
     * nothing afterwards recomputes where the picture sits. The ambient wash and the sampler kept
     * using the portrait geometry in landscape: reported as "ambient glow out of bounds when
     * switching between portrait and landscape".
     *
     * The geometry is recomputed here and again on the next layout pass, because at this point the
     * player view has not been measured at its new size yet.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.densityDpi != 0 && createdDensityDpi != 0 && newConfig.densityDpi != createdDensityDpi) {
            // Native 4K display mode changed densityDpi (e.g. 420 <-> 630 dpi). Recreate so all
            // XML dp layouts, icons, and glass controls re-inflate at the exact new DPI while
            // PlaybackEngine continues seamlessly.
            recreate()
            return
        }
        updateVideoRect()
        scheduleVideoRectRefresh()
    }

    /** Recomputes the picture geometry once the rotation's layout has settled. */
    private fun scheduleVideoRectRefresh() {
        if (videoRectRefreshPosted) return
        videoRectRefreshPosted = true
        binding.playerView.post {
            videoRectRefreshPosted = false
            if (!isFinishing && !isDestroyed) updateVideoRect()
        }
    }

    private var pausedForBackground = false
    private var lastDisplayedSpeed = Float.NaN
    private var lastChipSignature: String? = null

    override fun onResume() {
        super.onResume()
        // The user is looking at the item again, so a background decision `onStop` left open is moot.
        deferredBackgroundDecision = false
        applySettings()
        if (binding.playerView.player !== engine.player) {
            binding.playerView.player = engine.player
        }
        if (pausedForBackground) {
            pausedForBackground = false
            engine.play()
        }
        syncWindowHdrMode()
        syncDisplayMode()
        spatialAvailableCached = DeviceCapabilities.spatialSnapshot(this, forceRefresh = true).available
        headTracking.start(
            resolveHeadTrackingMode(settings.headTrackingCenterMode),
            settings.headTrackingFollowDegPerSec,
        )
        engine.player?.videoSize?.takeIf { it.width > 0 && it.height > 0 }?.let { videoSize = it }
        attachGlassBackdrop()
        updateVideoRect()
        startAmbientSampling()
        // Debug builds only: lets `tools/verify-panels.sh` open an inspector panel on this instance
        // and read back what it rendered, because neither a screenshot nor `uiautomator dump` can.
        if (panelProbeReceiver == null) {
            panelProbeReceiver = DebugProbes.registerPlayer(this)
        }

        instance = this
    }

    /**
     * Re-applies everything the settings screen can change.
     *
     * Called on resume as well as at setup: the settings screen is a separate activity, so a change
     * made there has to be picked up when this one comes back - otherwise the setting appears to do
     * nothing until the item is reopened, which reads as a broken control rather than as a stale one.
     *
     * The two engine settings rebuild the player, and both no-op when the value has not changed, so
     * the common case costs a comparison.
     */
    private fun applySettings() {
        val spatialModeWanted = settings.spatialMode
        if (engine.spatialMode != spatialModeWanted) {
            engine.setSpatialMode(spatialModeWanted)
            binding.playerView.player = engine.player
        } else if (spatialModeWanted == SettingsStore.SPATIAL_MODE_AUTO) {
            engine.refreshAutoSpatialRoute()
            if (binding.playerView.player !== engine.player) {
                binding.playerView.player = engine.player
            }
        }

        val profile = runCatching { DecoderProfile.valueOf(settings.decoderProfile) }
            .getOrDefault(DecoderProfile.DEFAULT)
        if (engine.decoderProfile != profile) {
            engine.switchDecoderProfile(profile)
            binding.playerView.player = engine.player
        }

        val upmixWanted = runCatching { UpmixMode.valueOf(settings.upmixMode) }
            .getOrDefault(UpmixMode.SURROUND)
        val matrixWanted = UpmixMatrix.decode(settings.upmixMatrix)
        if (engine.upmixAdvanced != settings.upmixAdvanced ||
            engine.upmixMode != upmixWanted ||
            engine.upmixMatrix != matrixWanted
        ) {
            engine.switchUpmix(settings.upmixAdvanced, upmixWanted, matrixWanted)
            binding.playerView.player = engine.player
        }

        if (kotlin.math.abs(engine.audioPreGainDb - settings.audioPreGainDb) >= 0.05f) {
            engine.setAudioPreGainDb(settings.audioPreGainDb)
            binding.playerView.player = engine.player
        }

        ambientEnabled = settings.ambientEnabled
        binding.ambientGlow.glowEnabled = ambientEnabled

        subtitleSizeSp = settings.subtitleSizeSp
        subtitlePositionFraction = settings.subtitlePositionFraction
        subtitleGlassBackground = settings.subtitleGlassBackground
        applySubtitleStyle()

        if (::gestures.isInitialized) gestures.verticalGain = settings.verticalGain
        if (::headTracking.isInitialized) headTracking.refreshIfNeeded()
        syncDisplayMode()
        syncVideoOutputSurface()

    }

    /**
     * Pauses only when there is a picture.
     *
     * Music is meant to survive the app going away - that is what the media notification is for - so
     * audio is left alone through `onPause` and `onStop`. Anything with a video track pauses, for the
     * obvious reason that the user cannot see it, and because leaving a hardware video decoder
     * running behind a black screen is the behaviour nobody wants from a video player.
     *
     * `hasVideo` is read from the selected tracks: a Matroska file can hold either, so the container
     * says nothing, and the answer is only known once the tracks are known.
     */
    private fun shouldPauseForBackground(): Boolean {
        if (isChangingConfigurations) return false
        // Old screens can finish their transitions after the shared engine loads a new item.
        if (engine.listener !== this || engine.currentMediaUri != mediaUri) return false
        if (isInPictureInPictureMode) {
            Log.i(TAG, "background: in PiP, so playback is left alone")
            return false
        }
        // The tracks are empty between a rebuild and the first prepared frame, and that window is
        // exactly when this is asked - the activity is being stopped as the user leaves. The two ways
        // of guessing wrong are not equivalent, so nothing is guessed here: if the answer is not
        // known yet, playback is left alone and a second chance finishes the job the moment the
        // tracks arrive. Guessing "video" paused music, which is the worse error.
        val hasVideo = itemHasVideo ?: engine.hasVideoTrack ?: engine.hasVideoFormat
        val unknown = itemHasVideo == null && engine.hasVideoTrack == null &&
            !engine.hasVideoFormat
        val keepPlaying = if (hasVideo) settings.backgroundVideo else settings.backgroundAudio
        // One line per decision, because this predicate is read from two lifecycle paths and the
        // interesting part - which of the three sources answered, or whether none did - is invisible
        // from the outside. A "false" here with `unknown=true` is the deferred case, not a decision
        // that the item is audio.
        Log.i(
            TAG,
            "background: pause=${!keepPlaying} tracks=${itemHasVideo} " +
                "selected=${engine.hasVideoTrack} format=${engine.hasVideoFormat} " +
                "video=$hasVideo unknown=$unknown " +
                "setting=${if (hasVideo) "video" else "audio"}",
        )
        if (unknown) {
            // Nothing is guessed here, and nothing is retried either: `onStop` records that the
            // question is open and `onEngineTracksChanged` answers it. See those two.
            Log.i(TAG, "background: video unknown, so the decision waits for the tracks")
        }
        return !keepPlaying
    }

    override fun onPause() {
        super.onPause()
        binding.seekPreview.endScrub()
        val pauseForBg = shouldPauseForBackground()
        if (pauseForBg) {
            if (::headTracking.isInitialized) headTracking.stop()
            if (engine.player?.playWhenReady == true) pausedForBackground = true
            engine.pause()
        }
        // When background playback keeps running (e.g. screen turned off during audio/video),
        // keep headTracking alive so Locked and Follow stay anchored continuously.
        rememberPlaybackPosition()
        binding.controlGlass.setAmbientColors(null)
    }

    /**
     * Records where this item is up to.
     *
     * Kept in memory rather than in preferences: the request is to remember the position until the
     * app quits, so persisting it across launches would be the opposite of what was asked.
     * A position at the very start or the very end is not worth remembering - the first would
     * resume where it already starts, and the second would make reopening a finished film look
     * like it did nothing.
     */
    private fun rememberPlaybackPosition() {
        val uri = mediaUri ?: return
        if (engine.currentMediaUri != uri) return
        val player = engine.player ?: return
        val position = player.currentPosition
        val duration = player.duration
        if (position < RESUME_MIN_MS) return
        if (duration > 0 && position > duration - RESUME_END_GUARD_MS) {
            PlaybackMemory.forget(uri)
            return
        }
        PlaybackMemory.remember(uri, position)
    }

    override fun onDestroy() {
        rememberPlaybackPosition()
        refreshJob?.cancel()
        if (::headTracking.isInitialized) headTracking.release()
        binding.seekPreview.release()
        gestures.release()
        inspectorSheet.dismissNow()
        overflowSheet.hide()
        binding.controlGlass.setAmbientColors(null)
        hideControlsRunnable?.let { ambientHandler.removeCallbacks(it) }
        deferredBackgroundDecision = false
        // Both are references to this activity; leaving either set would keep a destroyed view tree
        // reachable, which is exactly what the engine detach below is here to avoid.
        if (instance === this) instance = null
        panelProbeReceiver?.let { runCatching { unregisterReceiver(it) } }
        panelProbeReceiver = null
        // Unbind PlayerView before releasing/retaining the engine so background audio does not
        // hold a strong reference to this destroyed Activity's view hierarchy via ExoPlayer.
        sdrTextureView?.let { if (usingSdrTextureView) engine.player?.clearVideoTextureView(it) }
        usingSdrTextureView = false
        binding.playerView.player = null
        // Detach before letting go: background audio keeps the engine alive, and it must not keep a
        // destroyed activity (and its whole view tree) alive with it.
        if (engine.listener === this) engine.listener = null
        if (!isChangingConfigurations) {
            PlaybackEngine.releaseIfIdle(engine)
            if (PlaybackEngine.peek() == null) {
                stopService(Intent(this, PlaybackService::class.java))
            }
        }
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        if (shouldPauseForBackground()) {
            if (engine.player?.playWhenReady == true) pausedForBackground = true
            engine.pause()
        }
        // The deferred case: when this runs the tracks may still be unknown, in which case nothing
        // above paused anything and the decision has to be finished when the tracks arrive. See
        // `resolveDeferredBackgroundDecision`.
        if (itemHasVideo == null && engine.hasVideoTrack == null && !engine.hasVideoFormat) {
            deferredBackgroundDecision = true
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        enterPipIfPossible()
    }

    private fun enterPipIfPossible() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!engine.hasVideo || engine.player?.isPlaying != true) return
        val size = videoSize
        runCatching {
            val builder = PictureInPictureParams.Builder()
            if (size != null && size.width > 0 && size.height > 0) {
                builder.setAspectRatio(Rational(size.width, size.height))
            }
            enterPictureInPictureMode(builder.build())
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        binding.controlsOverlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        binding.ambientGlow.visibility = View.GONE
        if(isInPictureInPictureMode)binding.controlGlass.setAmbientColors(null) else startAmbientSampling()
    }

    // ------------------------------------------------------------------ engine callbacks

    private fun syncBufferingIndicator(sample: PlayerSample? = null) {
        val exo = engine.player
        val state = sample?.state ?: exo?.playbackState ?: Player.STATE_IDLE
        val buffering = state == Player.STATE_BUFFERING && exo?.playWhenReady == true
        binding.bufferingIndicator.setBuffering(buffering)
        if (buffering) {
            val pos = sample?.positionMs ?: exo.currentPosition
            val buf = sample?.bufferedMs ?: exo.bufferedPosition
            val aheadMs = (buf - pos).coerceAtLeast(0L)
            // Buffer-for-playback-after-rebuffer is 2000ms (see PlayerEngine.buildLoadControl).
            val fraction = if (aheadMs > 0L) (aheadMs / 2000f).coerceIn(0.05f, 0.98f) else null
            binding.bufferingIndicator.setBufferProgress(fraction)
        }
    }

    override fun onEnginePlaybackState(state: Int) {
        if (state == Player.STATE_READY) {
            updateDuration()
        }
        syncBufferingIndicator()
    }

    override fun onEngineIsPlaying(playing: Boolean) {
        syncPlayPauseIcon()
        syncBufferingIndicator()
    }

    override fun onEngineTracksChanged(tracks: Tracks) {
        if (tracks.groups.isNotEmpty()) {
            val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
            itemHasVideo = hasVideo
            if (deferredBackgroundDecision) resolveDeferredBackgroundDecision(hasVideo)
        }
        mediaTracks = MediaTracks.from(tracks)
        syncWindowHdrMode()
        syncDisplayMode()
        syncVideoOutputSurface()
        // A track change can flip which selection is active, so refresh any open control panel.
        when (inspectorSheet.shownPanel) {
            InspectorSheet.Panel.AUDIO -> populateAudioPanel()
            InspectorSheet.Panel.SUBTITLES -> populateSubtitlePanel()
            else -> Unit
        }
        refreshOpenReadoutPanel()
    }

    /**
     * Finishes a background decision that `onStop` had to leave open because the tracks were not in
     * yet, now that they are.
     *
     * ## Why this is not `appInBackground()`
     *
     * The deferred case was already handled, but gated on `appInBackground()`, and that answered
     * **false** for the best part of a second after HOME - the process still counts as `VISIBLE`
     * while it is being stopped. Measured: HOME at T, tracks at T+148 ms, and `appInBackground()`
     * still false at T+400 ms, so the flag said "still on screen" and the film kept decoding behind
     * a blank screen. That is the whole of the reported bug.
     *
     * The gate is `deferredBackgroundDecision` instead, which is set in `onStop` - so it means the
     * activity was already stopped when this item's background decision was left open. The tracks
     * arriving later says nothing about whether the app came back, so `onResume` clears it. An
     * activity that is stopped with a pending question is one the user cannot see.
     */
    private fun resolveDeferredBackgroundDecision(hasVideo: Boolean) {
        deferredBackgroundDecision = false
        if (engine.listener !== this || engine.currentMediaUri != mediaUri) return
        if (!hasVideo || settings.backgroundVideo) return
        if (isInPictureInPictureMode) return
        Log.i(TAG, "background: deferred decision resolved to video; pausing")
        if (engine.player?.playWhenReady == true) pausedForBackground = true
        engine.pause()
    }

    override fun onEngineVideoSize(size: VideoSize) {
        videoSize = size
        syncDisplayMode()
        updateVideoRect()
    }

    override fun onEngineError(message: String, cause: Throwable?) {
        // A decoder failure that the engine is already retrying is not a failure yet: show it as a
        // transient notice so the user knows why playback paused, but do not raise the error card
        // for something that is about to recover.
        if (!engine.lastErrorIsTerminal) {
            showFeedback(message)
            return
        }

        binding.errorText.text = message
        // Surface the controls and stop the idle countdown: while an error is on screen the user
        // needs the dismiss affordance and the way out, not a chrome that fades away underneath it.
        showControls()
        cancelControlsTimeout()
        PlayerAnimation.show(binding.errorCard)
        Haptics.error(binding.root)
    }

    override fun onEngineFirstFrame() {
        engine.player?.videoSize?.takeIf { it.width > 0 && it.height > 0 }?.let { videoSize = it }
        syncWindowHdrMode()
        syncDisplayMode()
        updateVideoRect()
        attachGlassBackdrop()
        // Only meaningful once the surface actually has a frame in it.
        startAmbientSampling()
    }

    /**
     * The picture is HDR, the panel is driving it, but the audio will not be what the disc says.
     *
     * Surfaced rather than swallowed: a 7.1 track quietly arriving as 5.1 looks like a bug in the
     * app, and the reason - the output sink refused eight channels - is worth one line of text.
     */
    override fun onEngineCues(cueGroup: androidx.media3.common.text.CueGroup) {
        lastCueHasBitmap = cueGroup.cues.any { it.bitmap != null }
        lastCueText = cueGroup.cues
            .mapNotNull { it.text?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() } }
            .joinToString("\n")
            .takeIf { it.isNotEmpty() }
        if (subtitleGlassBackground) {
            applySubtitleStyle()
        }
    }

    override fun onEnginePlayerChanged(player: ExoPlayer) {
        if (!::binding.isInitialized || isDestroyed) return
        usingSdrTextureView = false
        if (binding.playerView.player !== player) {
            binding.playerView.player = player
        }
        attachGlassBackdrop()
    }

    override fun onEngineAudioDownmixed(from: Int, to: Int) {
        audioDownmixNote = "${PlaybackReport.channelLayout(from)} → ${PlaybackReport.channelLayout(to)}"
        // Logged as well as shown: the harness asserts on this line, because the chip is only
        // visible in a screenshot and the player will not settle for uiautomator.
        Log.i(TAG, "audio downmixed from $from to $to channels")
        showFeedback(getString(R.string.audio_downmixed, from, to))
        updateStreamChips()
    }

    override fun onEnginePlaybackParameters(speed: Float) {
        // The capsule no longer shows the speed; the overflow sheet reads it from the player when it
        // opens, so there is nothing to keep in sync here.
    }

    // ------------------------------------------------------------------ refresh loop

    private fun startRefreshLoop() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var tickCount = 0
                while (isActive) {
                    updateProgress()
                    if (inspectorSheet.isOpen && (tickCount % 4 == 0)) {
                        refreshOpenReadoutPanel()
                    }
                    tickCount++
                    delay(250L)
                }
            }
        }
    }

    private fun updateProgress() {
        val sample = engine.sample()
        lastSample = sample
        syncBufferingIndicator(sample)
        binding.controlGlass.setBackdropFrameRate(sample.videoFrameRate * sample.playbackSpeed, sample.renderedFrames.toLong())
        val controlsShown = PlayerAnimation.isShown(binding.controlsOverlay)
        if (controlsShown) {
            val seekable = sample.durationMs > 0 && engine.player?.isCurrentMediaItemSeekable == true
            if (binding.seekBar.isEnabled != seekable) binding.seekBar.isEnabled = seekable
            if (!isScrubbing && sample.durationMs > 0) {
                val fraction = sample.positionMs.toFloat() / sample.durationMs
                binding.seekBar.setProgress(fraction)
                binding.seekBar.setBuffered(sample.bufferedMs.toFloat() / sample.durationMs)
                updateTimecodeViews(sample.positionMs, (sample.durationMs - sample.positionMs).coerceAtLeast(0L))
            }
            if (sample.playbackSpeed != lastDisplayedSpeed) {
                lastDisplayedSpeed = sample.playbackSpeed
                binding.buttonSpeed.text = String.format(Locale.US, "%.2g×", sample.playbackSpeed)
            }
        }
        updateStreamChips(sample)
    }

    private fun updateDuration() {
        val duration = engine.player?.duration ?: 0L
        if (duration > 0) {
            binding.timeRemaining.text = "-" + TextSpans.timecode(duration)
        }
    }

    /**
     * Stream facts as chips: container, size, HDR transfer function, channel layout and the decoder
     * actually in use.
     *
     * Rendering these as pills rather than a sentence keeps technical detail present without
     * turning the player chrome into a wall of text, and the accent on the HDR chip makes a
     * correctly tone-mapped stream obvious at a glance.
     */
    private fun updateStreamChips(sample: PlayerSample = engine.sample()) {
        val player = engine.player
        val videoFormat = player?.videoFormat
        val audioFormat = player?.audioFormat
        val hdr = PlaybackReport.hdrLabel(videoFormat)
        val decoder = sample.videoCodecName
        val upmix = engine.isStereoUpmixActive
        val decoded = audioFormat?.channelCount ?: 0
        val delivered = engine.maxAudioChannelCount
        val note = audioDownmixNote ?: if (decoded > delivered && delivered > 0) {
            "${PlaybackReport.channelLayout(decoded)} → ${PlaybackReport.channelLayout(delivered)}"
        } else {
            null
        }
        val signature = "$hdr|${videoFormat?.width}x${videoFormat?.height}|$decoded|$decoder|$upmix|$note"
        if (signature == lastChipSignature) return
        lastChipSignature = signature

        val chips = ArrayList<ChipStrip.Chip>(6)

        if (hdr != null) {
            chips += ChipStrip.Chip(hdr, ChipStrip.Tone.ACTIVE)
        }

        videoFormat?.let { format ->
            if (format.width > 0 && format.height > 0) {
                chips += ChipStrip.Chip(if (format.height >= 2160) "4K" else "${format.height}p", ChipStrip.Tone.NEUTRAL)
            }
        }

        audioFormat?.let { format ->
            if (format.channelCount > 0) {
                val layout = PlaybackReport.channelLayout(format.channelCount)
                chips += ChipStrip.Chip(
                    layout.uppercase(),
                    // Multichannel is the case worth noticing: it is what the spatialiser needs.
                    if (format.channelCount > 2) ChipStrip.Tone.ACTIVE else ChipStrip.Tone.NEUTRAL,
                )
            }
        }

        // The decoder route is the single most useful diagnostic when something will not play.
        if (decoder != "—") chips += ChipStrip.Chip(
            if (decoder in hardwareDecoderNames) "Hardware" else "Software",
            if (decoder in hardwareDecoderNames) ChipStrip.Tone.NEUTRAL else ChipStrip.Tone.WARN,
        )
        if (upmix) chips += ChipStrip.Chip("Stereo → 5.1", ChipStrip.Tone.ACTIVE)

        note?.let {
            chips += ChipStrip.Chip(it, ChipStrip.Tone.ACTIVE)
            if (it != lastDownmixNote) {
                Log.i(TAG, "audio downmix: decoder $decoded channels, output takes $delivered")
                lastDownmixNote = it
            }
        }

        binding.playerChips.setChips(chips)
    }

    // ------------------------------------------------------------------ sheets

    private fun populateDecoderPanel() =
        panels.populateDecoderPanel(engine)

    private fun populateAudioPanel() =
        panels.populateAudioPanel(engine, mediaTracks)

    private fun populateSubtitlePanel() =
        panels.populateSubtitlePanel(
            mediaTracks,
            subtitleVisibleCount,
            subtitleSizeSp,
            subtitlePositionFraction,
            subtitleGlassBackground,
            engine.subtitlesDisabled,
        )

    private fun populateScalingPanel() =
        panels.populateScalingPanel(scaleMode)

    /**
     * Opens a panel with the chrome taken away.
     *
     * A sheet is a window over the activity, and the capsule is drawn underneath it. Leaving the
     * chrome up shows it through the sheet's translucent rows, which reads as a rendering fault
     * rather than as a menu. [InspectorSheet.Callback.onSheetClosed] brings the chrome back.
     */
    private fun showInspector(panel: InspectorSheet.Panel) {
        hideControls()
        inspectorSheet.onNavigateBack = { showOverflowSheet() }
        inspectorSheet.show(panel,overflowSheet.takeWindow())
    }

    // ------------------------------------------------------------------ debug panel probe
    //
    // The player animates continuously, so its UI cannot be dumped, and the inspector sheet is a
    // dialog whose rows are built in code. `PanelProbeReceiver` (debug variant only) drives these to
    // verify each panel actually renders, over adb. They are deliberately thin: the first goes
    // through the same path the overflow sheet and the long-presses use, the second is `show(panel)`
    // and nothing else, which is what a tab click does.

    /** Opens a panel the way an in-app entry point does. */
    internal fun showInspectorForTest(panel: InspectorSheet.Panel) = showInspector(panel)

    /** Opens a panel the way tapping its tab does. */
    internal fun showPanelForTest(panel: InspectorSheet.Panel) = inspectorSheet.show(panel)

    /** Dismisses the panel without the closing animation, so a probe leaves no window behind. */
    internal fun hidePanelForTest() = inspectorSheet.dismissNow()

    /** The sheet itself, for a probe that has to read what it rendered. */
    internal fun sheetForTest() = inspectorSheet
    internal fun overflowForTest() = overflowSheet

    /**
     * The header and transport buttons wear the material, like every other surface in the app.
     *
     * Tagged in code, not in the layout: `android:tag="@id/..."` is stored as the string `"false"`,
     * so an XML tag is invisible to [org.spatialplayer.ui.GlassInstaller]. These views are here
     * rather than in the installer because the installer cannot see what a view *is* - see its class
     * comment.
     */
    private fun tagGlassSurfaces() {
        val button = R.id.glass_role_button
        for (id in intArrayOf(
            R.id.buttonBack,
            R.id.buttonHeadTrack,
            R.id.buttonInspect,
            R.id.buttonMetadata,
            R.id.buttonPlayPause,
            R.id.buttonRewind,
            R.id.buttonForward,
            R.id.buttonMore,
            R.id.buttonSpeed,
            R.id.buttonDismissError,
        )) {
            findViewById<View>(id)?.tag = button
        }
        findViewById<View>(R.id.buttonCopyError)?.tag = R.id.glass_role_button_active
        findViewById<View>(R.id.bufferingIndicator)?.tag = R.id.glass_role_panel
        findViewById<View>(R.id.seekFeedback)?.tag = R.id.glass_role_panel
        findViewById<View>(R.id.errorCard)?.tag = R.id.glass_role_panel
    }

    /** Reveals the chrome with its idle countdown, the same call every interaction makes. */
    internal fun showControlsTemporarilyForTest() = showControlsTemporarily()

    /**
     * Puts the capsule into a held press, at [x]/[y] in its own coordinates, or releases it at zero.
     *
     * A scripted tap cannot be aimed at the capsule and held while a screenshot is taken - the
     * chrome's idle countdown keeps hiding the controls out from under it, and the attempts made
     * during this round photographed a fade rather than a press. Applying the state directly tests
     * the part that can actually be wrong here, which is the rendering.
     */
    internal fun pressCapsuleForTest(amount: Float, x: Float, y: Float) =
        binding.controlGlass.pressForTest(amount, x, y)

    /** The capsule's size, so a probe can press somewhere inside it rather than at the origin. */
    internal fun capsuleSizeForTest(): Pair<Int, Int> =
        binding.controlGlass.width to binding.controlGlass.height

    /** Takes the chrome away the way the idle countdown does. */
    internal fun hideControlsForTest() = hideControls()

    /**
     * True while the chrome is on screen, so a probe can tell a real hide from a pending fade.
     *
     * Read through [PlayerAnimation.isShown] rather than from `visibility` alone: hiding is alpha
     * first and `INVISIBLE` only once the fade has finished, so `visibility` is `VISIBLE` for the
     * whole animation.
     */
    internal fun controlsShownForTest(): Boolean =
        PlayerAnimation.isShown(binding.controlsOverlay)

    /** Whether the chrome has parked itself out of the touch path yet. */
    internal fun controlsTouchableForTest(): Boolean =
        binding.controlsOverlay.visibility == View.VISIBLE

    /**
     * Whether a touch at this point would be routed to a chrome control rather than to a gesture.
     *
     * This is the predicate `dispatchTouchEvent` actually branches on, exposed so a probe can assert
     * on it directly. A synthetic `MotionEvent` is not a substitute: it carries no real pointer state
     * and `ViewGroup` hit-testing rejects it, so the probe read `opened=false` even while the button
     * was on screen and would have accepted a real tap.
     */
    internal fun routesToControlsForTest(x: Float, y: Float): Boolean =
        isInsideControls(x, y) || isInsideChips(x, y)

    /** Screen centre of a view, so a probe can ask about the point a tap would land on. */
    internal fun controlCentreForTest(view: View): IntArray {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return intArrayOf(location[0] + view.width / 2, location[1] + view.height / 2)
    }

    /** True while the overflow sheet is up, as the observable result of tapping the More button. */
    internal fun overflowSheetOpenForTest(): Boolean = overflowSheet.isOpen

    /** Closes the overflow sheet between probe steps. */
    internal fun overflowSheetCloseForTest() = overflowSheet.hide()

    /** The More button's own action, for the probe's control case: it must open the sheet. */
    internal fun tapMoreForTest() = binding.buttonMore.performClick()

    /**
     * A description of the picture geometry the ambient wash is using, against what it should be.
     *
     * Reported as numbers because the failure is invisible in a screenshot on dark footage - the wash
     * is a dim gradient and the picture is mostly dark, so "out of bounds" reads as "nothing is
     * wrong". A stale rect is unambiguous as coordinates.
     */
    internal fun ambientGeometryForTest(): String {
        val container = binding.playerView
        val size = videoSize
        val expected = if (size != null && size.width > 0 && size.height > 0) {
            VideoRectCalculator.compute(
                containerWidth = container.width,
                containerHeight = container.height,
                videoWidth = size.width,
                videoHeight = size.height,
                pixelWidthHeightRatio = size.pixelWidthHeightRatio,
                rotationDegrees = 0,
                mode = scaleMode,
                userZoom = userZoom,
            )
        } else {
            null
        }
        val actual = binding.ambientGlow.videoRectForTest()
        val matches = actual != null && expected != null &&
            actual.left == expected.left && actual.top == expected.top &&
            actual.right == expected.right && actual.bottom == expected.bottom
        // Dimensions are printed explicitly rather than only as a rect: a shell parser for
        // "[0,972][1096,1588]" got the numbers wrong once already, and a wrong parser here reports a
        // failure that is not there.
        val rectSize = actual?.let { "${it.width()}x${it.height()}" } ?: "none"
        // Report the independent transport and header bounds for viewport checks.
        val capsuleLoc = IntArray(2)
        binding.controlGlass.getLocationOnScreen(capsuleLoc)
        val capsule = "capsule=${capsuleLoc[0]},${capsuleLoc[1]}," +
            "${capsuleLoc[0] + binding.controlGlass.width}," +
            "${capsuleLoc[1] + binding.controlGlass.height}"
        val topBarLoc = IntArray(2)
        binding.buttonBack.getLocationOnScreen(topBarLoc)
        val topBarBottom = topBarLoc[1] + binding.buttonBack.height
        // The overlay's own frame, because the capsule is positioned against it: a capsule that is
        // laid out from the wrong parent edge is a different bug from a wrong margin.
        val overlayLoc = IntArray(2)
        binding.controlsOverlay.getLocationOnScreen(overlayLoc)
        val overlay = "overlay=${overlayLoc[0]},${overlayLoc[1]}," +
            "${binding.controlsOverlay.width}x${binding.controlsOverlay.height}"
        val margin = (binding.controlGlass.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.bottomMargin ?: -1
        val capsuleLoc2 = IntArray(2)
        binding.controlGlass.getLocationOnScreen(capsuleLoc2)
        val capsuleBottom = capsuleLoc2[1] + binding.controlGlass.height
        val rootLoc = IntArray(2)
        binding.root.getLocationOnScreen(rootLoc)
        val windowSize = "window=${binding.root.width}x${binding.root.height}" +
            "@${rootLoc[0]},${rootLoc[1]}"
        val display = resources.displayMetrics
        // What "inside the screen" means: the window is not the display here, so a check against the
        // window height would pass a capsule laid out underneath the navigation bar. Measured:
        // window 2560 against display 2497, which is exactly the gap that hid the lower 63 px.
        val bars = ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.systemBars())
        // The window is the coordinate space; the display is what the user can touch. When the window
        // is taller than the display (it draws behind the bars) the capsule must still end above the
        // display's bottom, so that - not the window height - is the limit.
        val usableBottom = minOf(
            binding.root.height - (bars?.bottom ?: 0),
            display.heightPixels,
        )
        return "container=${container.width}x${container.height} size=$rectSize " +
            "glow=${actual?.flattenToString() ?: "null"} " +
            "expected=${expected?.flattenToString() ?: "null"} matches=$matches " +
            "$capsule capsuleBottom=$capsuleBottom margin=$margin $overlay $windowSize " +
            "display=${display.widthPixels}x${display.heightPixels} " +
            "navBottom=${bars?.bottom ?: 0} usableBottom=$usableBottom " +
            "topBarBottom=$topBarBottom"
    }

    override fun onSheetClosed() {
        showControlsTemporarily()
    }

    /**
     * Supplies a panel's rows at the moment it is about to be shown.
     *
     * The sheet's tab strip changes panels on its own, so anything opened by tapping a tab used to
     * find no rows at all - only the panel reached through its own overflow row, or one that had been
     * opened at some earlier point and still held its stale list, rendered. That is exactly the
     * reported symptom: Decoder, Subtitles, Audio, Scaling, Speed and Chapters were blank when
     * switched to from another page, while a page visited before looked fine, and the stale list
     * survived into the next video as well.
     */
    override fun onPanelShown(panel: InspectorSheet.Panel) {
        refreshPanel(panel)
    }

    /** Fills in whichever panel is on screen now. Read-only panels pull their text when rendered. */
    private fun refreshPanel(panel: InspectorSheet.Panel) {
        when (panel) {
            InspectorSheet.Panel.DECODER -> populateDecoderPanel()
            InspectorSheet.Panel.SUBTITLES -> populateSubtitlePanel()
            InspectorSheet.Panel.AUDIO -> populateAudioPanel()
            InspectorSheet.Panel.HEAD_TRACKING -> {
                headTracking.refreshIfNeeded()
                inspectorSheet.updateHeadTrackingState(headTracking.state)
                panels.populateHeadTrackingPanel(headTracking.state)
            }
            InspectorSheet.Panel.SCALING -> populateScalingPanel()
            InspectorSheet.Panel.PLAYBACK -> populatePlaybackPanel()
            InspectorSheet.Panel.SPEED -> populateSpeedPanel()
            InspectorSheet.Panel.CHAPTERS -> populateChaptersPanel()
            // Inspection and Metadata render from `onReadoutRequested`, so there is nothing to push.
            InspectorSheet.Panel.INSPECTION, InspectorSheet.Panel.METADATA -> Unit
        }
        // Logged as well as rendered: the sheet is a dialog whose contents the UI cannot settle on,
        // so the suite reads this line to tell "the panel was populated" from "the panel was blank".
        Log.d(TAG, "panel shown $panel")
    }

    override fun onReadoutRequested(panel: InspectorSheet.Panel): String {
        val hdr = DeviceCapabilities.hdrSnapshot(this)
        val spatial = DeviceCapabilities.spatialSnapshot(this)
        val outDevice = engine.currentOutputDevice()?.let {
            "${it.productName} (${DeviceCapabilities.deviceTypeLabel(it.type)})"
        }
        return when (panel) {
            InspectorSheet.Panel.INSPECTION -> {
                probeRootPanelHdrAsync()
                val sample = engine.sample()
                val decoder = sample.videoCodecName
                val isHwVideo = decoder == "—" || decoder in hardwareDecoderNames
                val colorModeLabel = when (window.colorMode) {
                    android.content.pm.ActivityInfo.COLOR_MODE_HDR -> "HDR (extended range)"
                    android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT -> "wide color gamut"
                    else -> "default (SDR)"
                }
                PlaybackReport.inspection(
                    sample = sample,
                    tracks = mediaTracks.all,
                    decoderProfile = engine.decoderProfile,
                    spatial = spatial,
                    hdr = hdr,
                    ffmpegVersion = FfmpegCodecs.version(),
                    outputDevice = outDevice,
                    videoSize = videoSize,
                    videoFormat = engine.player?.videoFormat,
                    isHardwareVideo = isHwVideo,
                    audioPreGainDb = engine.audioPreGainDb,
                    windowBrightness = window.attributes.screenBrightness,
                    windowColorModeLabel = colorModeLabel,
                    brightnessUnified = android.provider.Settings.System.canWrite(this),
                    rootPanelHdrSummary = cachedRootHdrSummary,
                    surfaceModeLabel = if (usingSdrTextureView) "TextureView (GPU SDR)" else "SurfaceView (native)",
                )
            }

            InspectorSheet.Panel.METADATA -> PlaybackReport.metadata(
                displayName = displayName,
                sizeBytes = sizeBytes,
                sample = engine.sample(),
                tracks = mediaTracks.all,
                containerMime = PlaybackReport.containerFor(displayName, mimeType),
            )

            else -> ""
        }
    }

    override fun onChoiceSelected(panel: InspectorSheet.Panel, choice: InspectorSheet.Choice) {
        when (panel) {
            InspectorSheet.Panel.DECODER -> {
                val profile = runCatching { DecoderProfile.valueOf(choice.value) }.getOrNull()
                if (profile != null && profile != engine.decoderProfile) {
                    showFeedback(getString(R.string.decoder_switch))
                    engine.switchDecoderProfile(profile)
                    binding.playerView.player = engine.player
                    populateDecoderPanel()
                }
            }

            InspectorSheet.Panel.AUDIO -> handleAudioChoice(choice)
            InspectorSheet.Panel.HEAD_TRACKING -> handleHeadTrackingChoice(choice)
            InspectorSheet.Panel.SUBTITLES -> handleSubtitleChoice(choice)
            InspectorSheet.Panel.SCALING, InspectorSheet.Panel.PLAYBACK -> handleScalingChoice(choice)
            InspectorSheet.Panel.SPEED -> handleSpeedChoice(choice)
            InspectorSheet.Panel.CHAPTERS -> handleChapterChoice(choice)
            else -> Unit
        }
    }

    private fun handleAudioChoice(choice: InspectorSheet.Choice) {
        if (choice.range != null) {
            val db = choice.value.toFloatOrNull() ?: return
            engine.setAudioPreGainDb(db)
            binding.playerView.player = engine.player
            return
        }
        when {
            choice.value == "spatial_auto" -> {
                engine.setSpatialMode(SettingsStore.SPATIAL_MODE_AUTO)
                binding.playerView.player = engine.player
                populateAudioPanel()
            }

            choice.value == "spatial_on" -> {
                engine.setSpatialAudioEnabled(true)
                binding.playerView.player = engine.player
                populateAudioPanel()
            }

            choice.value == "spatial_off" -> {
                engine.setSpatialAudioEnabled(false)
                binding.playerView.player = engine.player
                populateAudioPanel()
            }

            choice.value == VALUE_UPMIX_ADVANCED -> {
                settings.upmixAdvanced = true
                engine.reloadUpmixSettings()
                binding.playerView.player = engine.player
                startActivity(Intent(this, SettingsActivity::class.java))
                populateAudioPanel()
            }

            choice.value.startsWith(VALUE_UPMIX_PREFIX) -> {
                val mode = runCatching {
                    UpmixMode.valueOf(choice.value.removePrefix(VALUE_UPMIX_PREFIX))
                }.getOrDefault(UpmixMode.SURROUND)
                engine.switchUpmix(false, mode, engine.upmixMatrix)
                binding.playerView.player = engine.player
                // The panel is rebuilt so the selection actually moves; leaving it as it was made the
                // tap look like it had done nothing.
                populateAudioPanel()
            }

            choice.value.startsWith(VALUE_AUDIO_PREFIX) -> {
                val key = choice.value.removePrefix(VALUE_AUDIO_PREFIX)
                mediaTracks.resolve(key)?.let { applyTrackChoice(it) }
                populateAudioPanel()
            }
        }
    }

    private fun handleHeadTrackingChoice(choice: InspectorSheet.Choice) {
        if (choice.range != null) {
            val dps = choice.value.toFloatOrNull() ?: return
            settings.headTrackingFollowDegPerSec = dps
            headTracking.configure(headTracking.state.mode, dps)
            return
        }
        when {
            choice.value == "ht_recenter" -> {
                headTracking.recenterNow()
                Haptics.touch(binding.gestureLayer)
                showFeedback("Head tracking recentered")
            }

            choice.value.startsWith("ht_mode_") -> {
                val raw = choice.value.removePrefix("ht_mode_")
                settings.headTrackingCenterMode = raw
                val mode = resolveHeadTrackingMode(raw)
                headTracking.configure(mode, settings.headTrackingFollowDegPerSec)
                Haptics.touch(binding.gestureLayer)
            }
        }
        panels.populateHeadTrackingPanel(headTracking.state)
    }

    private fun handleSubtitleChoice(choice: InspectorSheet.Choice) {
        // Slider rows carry a numeric reading rather than one of the fixed action values, so they
        // are matched first. A slider is identified by having a range.
        if (choice.range != null) {
            val value = choice.value.toFloatOrNull() ?: return
            when (choice.title) {
                getString(R.string.subtitle_size) -> {
                    subtitleSizeSp = value
                    settings.subtitleSizeSp = value
                }
                getString(R.string.subtitle_bottom_padding) -> {
                    subtitlePositionFraction = (value / 100f).coerceIn(0f, 0.45f)
                    settings.subtitlePositionFraction = subtitlePositionFraction
                }
            }
            applySubtitleStyle()
            return
        }

        when {
            choice.value == VALUE_TEXT_SHOW_ALL -> {
                subtitleVisibleCount += 8
                populateSubtitlePanel()
                return
            }

            choice.value == SUBTITLE_OFF -> {
                engine.setSubtitlesDisabled(true)
                lastCueText = null
                lastCueHasBitmap = false
                binding.glassSubtitleOverlay.setCueText(null, immediate = true)
                applySubtitleStyle()
            }
            choice.value == "subtitle_glass_on" -> {
                subtitleGlassBackground = true
                settings.subtitleGlassBackground = true
                applySubtitleStyle()
            }

            choice.value == "subtitle_glass_off" -> {
                subtitleGlassBackground = false
                settings.subtitleGlassBackground = false
                applySubtitleStyle()
            }

            choice.value == "add_external" -> {
                pickSubtitle.launch(arrayOf("application/x-subrip", "text/*", "*/*"))
                return
            }

            choice.value.startsWith(VALUE_TEXT_PREFIX) -> {
                val key = choice.value.removePrefix(VALUE_TEXT_PREFIX)
                mediaTracks.resolve(key)?.let { applyTrackChoice(it) }
            }
        }
        populateSubtitlePanel()
    }

    private fun handleScalingChoice(choice: InspectorSheet.Choice) {
        // Slider rows report a numeric reading rather than an action token, so they are matched on
        // their title before the value-based cases below.
        if (choice.range != null && choice.panel == InspectorSheet.Panel.PLAYBACK) {
            val ms = (choice.value.toFloatOrNull() ?: 10f) * 1000f
            doubleTapJumpMs = ms.toLong()
            return
        }

        when {
            choice.value.startsWith("scale_") -> {
                applyScaleMode(
                    choice.value.removePrefix("scale_").toIntOrNull()
                        ?: VideoRectCalculator.SCALE_FIT,
                )
            }

            choice.value == "ambient_off" -> {
                ambientEnabled = false
                settings.ambientEnabled = false
                binding.ambientGlow.glowEnabled = false
            }

            choice.value == "ambient_on" -> {
                ambientEnabled = true
                settings.ambientEnabled = true
                binding.ambientGlow.glowEnabled = true
            }

            choice.value == "grant_write_settings" -> {
                runCatching {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }
                return
            }

            choice.value == "reset_brightness" -> {
                val attrs = window.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = attrs
                brightnessAccumulator = Float.MIN_VALUE
                showFeedback("Brightness: system auto")
            }

            choice.value == "native_4k_toggle" -> {
                settings.native4kDisplayMode = !settings.native4kDisplayMode
                syncDisplayMode()
                showFeedback(if (settings.native4kDisplayMode) "Native 4K mode: On" else "Native 4K mode: Off")
            }

            choice.value == "sdr_gpu_toggle" -> {
                settings.sdrGpuComposition = !settings.sdrGpuComposition
                syncVideoOutputSurface()
                showFeedback(if (settings.sdrGpuComposition) "Consistent SDR color: On" else "Consistent SDR color: Off")
            }

            choice.value == "hdr_boost_toggle" -> {
                hdrWindowBoostEnabled = !hdrWindowBoostEnabled
                syncWindowHdrMode()
                showFeedback(if (hdrWindowBoostEnabled) "HDR window mode: On" else "HDR window mode: Off")
            }

            choice.value == "check_hdr" -> {
                showInspector(InspectorSheet.Panel.INSPECTION)
                return
            }
        }
        startAmbientSampling()
        if (inspectorSheet.shownPanel == InspectorSheet.Panel.PLAYBACK) {
            populatePlaybackPanel()
        }
        else populateScalingPanel()
    }

    private fun populatePlaybackPanel() {
        val highMode = org.spatialplayer.ui.HighRefreshRate.highestResolutionMode(window)
        panels.populatePlaybackPanel(
            ambientEnabled = ambientEnabled,
            doubleTapJumpMs = doubleTapJumpMs,
            manualBrightness = window.attributes.screenBrightness,
            hdrWindowBoost = hdrWindowBoostEnabled,
            native4kAvailable = highMode != null,
            native4kLabel = highMode?.let { "${it.physicalWidth}×${it.physicalHeight} @ ${it.refreshRate.toInt()} Hz" },
            native4kEnabled = settings.native4kDisplayMode,
            sdrGpuEnabled = settings.sdrGpuComposition,
            sdrGpuActiveNow = usingSdrTextureView,
        )
    }

    /**
     * Applies a chosen track.
     *
     * Selection is expressed as a [TrackSelectionOverride] over the *specific* track group the
     * track belongs to, with its index inside that group. A flat list index would be wrong as soon
     * as an item has more than one group (which is exactly the multi-stream case), so the track
     * carries its own identity.
     *
     * The choice is also remembered as a language preference, so it survives the decoder rebuild
     * that a policy change triggers.
     */
    private fun applyTrackChoice(track: MediaTrack) {
        val player = engine.player ?: return

        // MediaCodec/Media3 needs the group to still be current; a stale reference after a rebuild
        // is dropped rather than applied to the wrong stream.
        val current = mediaTracks.all.firstOrNull {
            it.group.id == track.group.id && it.trackIndex == track.trackIndex
        } ?: track

        Haptics.touch(binding.gestureLayer)

        when (track.type) {
            MediaTracks.TYPE_AUDIO -> {
                // Apply exact audio override and persist it without wiping overrides via buildTrackSelectionParameters().
                engine.applyPreferredAudioTrack(current, mediaUri?.toString())
            }
            MediaTracks.TYPE_TEXT -> {
                engine.setSubtitlesDisabled(false)
                val updated = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(current.toOverride())
                    .build()
                player.trackSelectionParameters = updated
                track.language?.let { engine.applyPreferredSubtitleLanguage(it) }
                engine.applyPreferredTextTrack(current, mediaUri?.toString())
            }

            else -> {
                val updated = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(current.toOverride())
                    .build()
                player.trackSelectionParameters = updated
            }
        }
    }

    private fun attachSubtitle(uri: Uri) {
        engine.setSubtitlesDisabled(false)
        val configuration = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mimeTypeForSubtitle(uri))
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        engine.setExternalSubtitles(listOf(configuration))
        showFeedback("subtitle attached")
    }

    private fun mimeTypeForSubtitle(uri: Uri): String {
        val name = uri.lastPathSegment?.lowercase() ?: return MimeTypes.APPLICATION_SUBRIP
        return when (name.substringAfterLast('.', "")) {
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "vtt" -> MimeTypes.TEXT_VTT
            "ttml", "dfxp", "xml" -> MimeTypes.APPLICATION_TTML
            "sub" -> MimeTypes.APPLICATION_SUBRIP
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    /** Looks for sidecar subtitle files beside the video and attaches them. */
    private fun discoverSidecarSubtitles(videoUri: Uri) {
        lifecycleScope.launch {
            val repository = org.spatialplayer.media.MediaRepository(this@PlayerActivity)
            val entry = repository.describe(videoUri) ?: return@launch
            val sidecars = withContext(Dispatchers.IO) { repository.findSidecarSubtitles(entry) }
            if (sidecars.isEmpty()) return@launch
            val configurations = sidecars.take(4).map { uri ->
                MediaItem.SubtitleConfiguration.Builder(uri)
                    .setMimeType(mimeTypeForSubtitle(uri))
                    .setLabel(uri.lastPathSegment?.substringAfterLast('/'))
                    .build()
            }
            engine.setExternalSubtitles(configurations)
        }
    }

    // ------------------------------------------------------------------ misc

    /**
     * Re-renders a read-only panel in place. The sheet pulls its text through
     * [onReadoutRequested], so nudging it with the current choices is enough to refresh.
     */
    private fun refreshOpenReadoutPanel() {
        if (!inspectorSheet.isOpen) return
        val panel = inspectorSheet.shownPanel
        if (panel == InspectorSheet.Panel.INSPECTION || panel == InspectorSheet.Panel.METADATA) {
            inspectorSheet.refreshReadout()
        }
    }

    /**
     * Back closes an open sheet first, and only leaves the player when nothing is open.
     * Registered on the dispatcher rather than overriding the deprecated `onBackPressed`.
     */
    private fun setUpBackHandling() {
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (inspectorSheet.isOpen) {
                        inspectorSheet.hide()
                    } else {
                        // Disable and re-dispatch so the default behaviour (finish) takes over
                        // without recursing back into this callback.
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
    }

    companion object {
        const val EXTRA_DISPLAY_NAME = "extra_display_name"
        const val EXTRA_MIME_TYPE = "extra_mime_type"
        const val EXTRA_ARTIST = "extra_artist"
        const val EXTRA_ALBUM = "extra_album"
        const val EXTRA_SIZE_BYTES = "extra_size_bytes"

        /**
         * The player on screen, for the debug panel probe.
         *
         * A probe needs the activity that is actually showing a sheet. A probe *activity* that built
         * its own sheet would test a copy of the wiring, and the wiring is what was broken - so the
         * probe reaches this one instead. Only set while an instance is resumed.
         */
        @JvmStatic
        internal var instance: PlayerActivity? = null
            private set

        const val SUBTITLE_OFF = "subtitle_off"

        private const val TAG = "PlayerActivity"
        private val hardwareDecoderNames by lazy {
            android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
                .filter { !it.isEncoder && it.isHardwareAccelerated }.flatMap { listOf(it.name, it.canonicalName) }.toSet()
        }

        /** Corner radius of the floating control capsule. */
        private const val CONTROL_GLASS_RADIUS_DP = 30f

        private const val CONTROL_GLASS_BEVEL_DP = 18f
        private const val CONTROL_GLASS_REFRACT_DP = 55f

        /** Vertical drag sensitivity handed to the gesture controller. */
        private const val DEFAULT_VERTICAL_GAIN = 0.30f

        /** Below this the position is not worth restoring. */
        private const val RESUME_MIN_MS = 15_000L

        /** Within this of the end, treat the item as finished rather than resuming it. */
        private const val RESUME_END_GUARD_MS = 20_000L

        /** How long the chrome stays up after an interaction. */
        private const val CONTROLS_TIMEOUT_MS = 6_000L

    }
}
