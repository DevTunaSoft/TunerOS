package com.devtunasoft.tuneros

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.os.SystemClock
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.StateListDrawable
import android.view.WindowManager
import android.view.View
import android.view.KeyEvent
import android.content.pm.ApplicationInfo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.devtunasoft.tuneros.core.BackupContents
import com.devtunasoft.tuneros.core.SeriesRule
import com.devtunasoft.tuneros.core.Channel
import com.devtunasoft.tuneros.core.TunerBackup
import com.devtunasoft.tuneros.core.ParentalAttemptLimit
import com.devtunasoft.tuneros.core.ParentalPin
import com.devtunasoft.tuneros.core.ParentalPolicy
import com.devtunasoft.tuneros.core.ChannelVisibility
import com.devtunasoft.tuneros.core.FavoriteChannels
import com.devtunasoft.tuneros.core.GuideDoctor
import com.devtunasoft.tuneros.core.GuideParser
import com.devtunasoft.tuneros.core.GuideSnapshot
import com.devtunasoft.tuneros.core.GuideProgram
import com.devtunasoft.tuneros.guide.GuideProgramDetailPolicy
import com.devtunasoft.tuneros.core.SeriesRules
import com.devtunasoft.tuneros.core.SourceDownloader
import com.devtunasoft.tuneros.core.SourceRecoveryPolicy
import com.devtunasoft.tuneros.core.StreamDoctor
import com.devtunasoft.tuneros.core.PlayerReusePolicy
import com.devtunasoft.tuneros.core.PlaylistParser
import com.devtunasoft.tuneros.core.RecordingPolicy
import com.devtunasoft.tuneros.core.TimelineEntry
import com.devtunasoft.tuneros.multiview.ExoPlayerMultiviewPlayer
import com.devtunasoft.tuneros.multiview.FocusResult
import com.devtunasoft.tuneros.multiview.MultiviewPlayer
import com.devtunasoft.tuneros.multiview.MultiviewPlayerFactory
import com.devtunasoft.tuneros.multiview.MultiviewTileController
import com.devtunasoft.tuneros.multiview.MultiviewUiPolicy
import com.devtunasoft.tuneros.multiview.OpenResult
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded guide focus anchor for configuration changes: a provider-scoped channel id and the
 * programme start instant. No channel name, programme title, URL or EPG payload is persisted.
 */
internal data class FocusAnchor(val channelId: String, val programStartSeconds: Long)

/** Pure save/restore contract for the focus anchor; no logging and at most two small Bundle keys. */
internal object FocusAnchorState {
    const val KEY_CHANNEL = "tuneros.state.focus.channel"
    const val KEY_PROGRAM_START = "tuneros.state.focus.program"
    private const val MAX_CHANNEL_ID = 128

    @JvmStatic
    fun save(outState: Bundle, channel: Channel?, program: GuideProgram?) {
        val channelId = channel?.id
        if (channelId.isNullOrBlank() || channelId.length > MAX_CHANNEL_ID) return
        val start = program?.startEpochSeconds ?: return
        if (start <= 0L) return
        outState.putString(KEY_CHANNEL, channelId)
        outState.putLong(KEY_PROGRAM_START, start)
    }

    @JvmStatic
    fun read(state: Bundle?): FocusAnchor? {
        if (state == null) return null
        val channelId = state.getString(KEY_CHANNEL) ?: return null
        if (channelId.isBlank() || channelId.length > MAX_CHANNEL_ID) return null
        val start = state.getLong(KEY_PROGRAM_START)
        if (start <= 0L) return null
        return FocusAnchor(channelId, start)
    }
}

/** First playable TunerOS slice: HTTP M3U/XMLTV import, searchable TV guide, Media3 playback. */
class MainActivity : Activity() {
    private companion object {
        const val STATE_SEARCH = "tuneros.state.search"
        const val STATE_WINDOW = "tuneros.state.window"
    }

    private data class RetainedGuideState(
        val channels: List<Channel>,
        val guide: GuideSnapshot?,
        val guideWindowStart: Long,
        val searchQuery: String,
    )

    private val prefs by lazy { getSharedPreferences("tuneros_alpha", MODE_PRIVATE) }
    private val worker = Executors.newSingleThreadExecutor()
    private val playlistEpoch = AtomicInteger()
    private val guideEpoch = AtomicInteger()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val secureSources by lazy { SecureSourceStore(this) }
    private val recordingDestinations by lazy { RecordingDestinationStore(this) }
    private val recordingTreeRequestCode = 1701
    private val backupExportRequestCode = 1702
    private val backupRestoreRequestCode = 1703
    private val postNotificationsRequestCode = 1704
    private var postNotificationsRequested = false
    private var pendingRecordingStart: Intent? = null
    private val downloader = SourceDownloader()
    private val searchRefresh = Runnable { renderChannels() }
    private val clockRefresh = object : Runnable {
        override fun run() {
            // No background wakeups while the activity is stopped or has no EPG.
            if (!activityStarted || showingRecordings || guide == null ||
                isFinishing || isDestroyed
            ) return
            // A clock change never requires a dataset refresh or programme rebind.
            if (::channelAdapter.isInitialized && ::channelList.isInitialized) {
                channelAdapter.refreshClock(channelList, System.currentTimeMillis() / 1000)
            }
            uiHandler.postDelayed(this, 60_000)
        }
    }

    /** Keep at most one minute callback, and none outside the visible EPG. */
    private fun syncGuideClock() {
        uiHandler.removeCallbacks(clockRefresh)
        if (activityStarted && !showingRecordings && guide != null) {
            uiHandler.post(clockRefresh)
        }
    }

    private var channels: List<Channel> = emptyList()
    private var guide: GuideSnapshot? = null
    // Cache filter results between clock ticks and guide-window shifts.
    // ListView virtualizes views, so all imported channels can remain accessible.
    private var filteredSource: List<Channel>? = null
    private var filteredGuide: GuideSnapshot? = null
    private var filteredQuery: String? = null
    private var filteredHideNoGuide = false
    private var activityStarted = false
    private var filteredChannels: List<Channel> = emptyList()
    private var filteredFavorites: Set<String>? = null
    private var filteredFavoritesOnly = false
    private var favorites: Set<String> = emptySet()
    private lateinit var favoriteStore: FavoriteChannelStore
    private lateinit var favoritesOnly: CheckBox
    // Guide Doctor: the user's channel-to-guide mappings, applied to the channel list before filtering.
    private var guideMappings: Map<String, String> = emptyMap()
    private lateinit var guideMappingStore: GuideMappingStore
    private lateinit var guideDoctorButton: Button
    private var mappedSource: List<Channel>? = null
    private var mappedFor: Map<String, String>? = null
    private var mappedChannels: List<Channel> = emptyList()
    private val guideDoctorListLimit = 300
    private var player: ExoPlayer? = null
    // Reuse a single decoder for channels with identical provider request headers.
    private var playerHeaders: Map<String, String>? = null
    // Opt-in two-tile multiview. Classic Cable keeps the single player above as the default.
    private val multiviewUi = MultiviewUiPolicy()
    private val tileController = MultiviewTileController(MultiviewPlayerFactory { tileId -> createTilePlayer(tileId) })
    /** Single bounded handoff for the channel the next tile player must open. Never a collection. */
    private var pendingTileChannel: Channel? = null
    /** The timeshift running for the channel in the player, and that channel's live URL. Null while timeshift is off. */
    private var timeshift: TimeshiftRecorder? = null
    private var timeshiftLiveUri: String? = null
    /** The parental PIN and restricted groups. Unlocking lasts until the app process ends. */
    private val realParentalStore by lazy { ParentalControlsStore(this) }
    // Set only while the device checks run, so their PIN and groups never touch the real store.
    @Volatile private var parentalStoreOverride: ParentalControlsStore? = null
    private val parentalStore: ParentalControlsStore get() = parentalStoreOverride ?: realParentalStore
    private var parentalUnlocked = false
    private var playbackEvidence: FirstResponseRecorder? = null
    private var activeChannelName: String? = null
    private var focusedChannel: Channel? = null
    private var focusedProgram: GuideProgram? = null
    /** Anchor read from the saved Bundle; resolved once the retained or reimported data is present. */
    private var pendingFocusAnchor: FocusAnchor? = null
    private var guideWindowStart: Long = 0
    // Window shift requests from the guide. The guide focus checks read these instead of the screen.
    private var guideWindowShiftCount = 0
    private var lastGuideWindowShift = 0
    private val guideWindowSeconds = 3 * 3600L
    private val guideStepSeconds = 30 * 60L
    private val timeFormatter = DateTimeFormatter.ofPattern("h:mm a")
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private lateinit var playerView: PlayerView
    private lateinit var tileViews: Array<PlayerView>
    private lateinit var tileRow: LinearLayout
    private lateinit var multiviewButton: Button
    private lateinit var channelList: ListView
    private lateinit var channelAdapter: CableGuideAdapter
    private lateinit var recordingAdapter: RecordingLibraryAdapter
    private var showingRecordings = false
    private var focusedRecording: RecordingCatalogEntry? = null
    private var playingRecordingId: String? = null
    private lateinit var sourcePanel: LinearLayout
    private lateinit var sourcesButton: Button
    private lateinit var playlistUrl: EditText
    private lateinit var guideUrl: EditText
    private lateinit var search: EditText
    private lateinit var hideNoGuide: CheckBox
    private lateinit var status: TextView
    private lateinit var diagnosticsSummary: TextView
    private var selfTestsQueued = false
    /** Stream Doctor report for the playback failure on the status line. [showStatus] clears it with the message. */
    private var streamReport: String? = null
    private var selfTestsDirty = false
    private var playbackTimeout: Runnable? = null
    private lateinit var timeRail: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRotationLaunch()) recordRotationCreate(savedInstanceState != null)
        if (isPickFolderLaunch()) android.os.Handler(mainLooper).post { chooseRecordingStorage() }
        if (isInternalStorageLaunch()) recordingDestinations.clear()
        qaScheduledUrl()?.let { url -> worker.execute { OnDeviceSelfTest.runScheduledRecordingOnly(applicationContext, url) } }
        if (isInvalidStartLaunch()) worker.execute { OnDeviceSelfTest.runInvalidStartOnly(applicationContext) }
        if (isSeriesCheckLaunch()) worker.execute { OnDeviceSelfTest.runSeriesRulesOnly(applicationContext) }
        qaRecordUrl()?.let { url ->
            val deadline = intent?.getStringExtra("tuneros.debug.record_mode") == "deadline"
            // The deadline recording is then played back from its own file (first video frame).
            val onRecorded: ((java.io.File) -> Unit)? = if (deadline) {
                { file ->
                    runOnUiThread {
                        runQaPlayback(
                            android.net.Uri.fromFile(file).toString(),
                            java.io.File(filesDir, "tuneros-recording-report.txt"),
                            "qa-recording-playback-first-frame",
                            reset = false,
                        )
                    }
                }
            } else {
                null
            }
            worker.execute { OnDeviceSelfTest.runRecordingOnly(applicationContext, url, deadline, onRecorded) }
        }
        val retained = lastNonConfigurationInstance as? RetainedGuideState
        if (retained != null) {
            channels = retained.channels
            guide = retained.guide
            guideWindowStart = retained.guideWindowStart
        } else {
            // A Bundle holds only small UI metadata. Never parcel 250,000 EPG
            // entries or provider URLs: Android may kill a process after saving.
            guideWindowStart = savedInstanceState?.getLong(STATE_WINDOW) ?: 0L
        }
        pendingFocusAnchor = FocusAnchorState.read(savedInstanceState)
        applyPendingFocusAnchor()
        window.decorView.setBackgroundColor(Color.rgb(13, 21, 34))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val horizontal = dp(12)
            val vertical = dp(10)
            setPadding(horizontal, vertical, horizontal, vertical)
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(horizontal + insets.systemWindowInsetLeft,
                    vertical + insets.systemWindowInsetTop,
                    horizontal + insets.systemWindowInsetRight,
                    vertical + insets.systemWindowInsetBottom)
                insets
            }
        }
        setContentView(root)
        sourcesButton = button("Hide sources") {
            setSourcesVisible(sourcePanel.visibility != android.view.View.VISIBLE)
        }
        // Declare the top-controls DOWN order so D-pad traversal is deterministic
        // instead of depending on focus-search geometry, which skipped Search:
        // sources -> [panel fields when visible] -> search -> hide-without-EPG.
        // Ids are required for nextFocus* resolution; no view state is persisted by id.
        sourcesButton.id = View.generateViewId()
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(label("TunerOS · Classic Cable Alpha", 22),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sourcesButton)
        }
        root.addView(toolbar)
        sourcePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        playlistUrl = urlField("M3U playlist URL", "")
        sourcePanel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(playlistUrl, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Load channels") { loadPlaylist() })
        })
        guideUrl = urlField("XMLTV guide URL (optional)", "")
        val loadGuideButton = button("Load guide") { loadGuide() }
        sourcePanel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(guideUrl, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(loadGuideButton)
        })
        root.addView(sourcePanel)
        setSourcesVisible(retained?.guide == null)
        search = urlField(
            "Search channels",
            retained?.searchQuery ?: savedInstanceState?.getString(STATE_SEARCH).orEmpty(),
        ).apply {
            // Search is local UI state, not a feed URL. Bound the retained
            // query to avoid oversized lifecycle Bundles or pointless scans.
            filters = arrayOf(InputFilter.LengthFilter(256))
        }
        root.addView(search)
        search.id = View.generateViewId()
        hideNoGuide = CheckBox(this).apply {
            text = "Hide channels with no EPG"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("hide_without_guide", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("hide_without_guide", checked).apply()
                renderChannels()
            }
        }
        root.addView(hideNoGuide)
        hideNoGuide.id = View.generateViewId()
        loadGuideButton.id = View.generateViewId()
        // Wire the declared edges now that all views exist. DOWN from sources
        // is corrected in setSourcesVisible() for panel visibility (hidden:
        // sources -> search; visible: natural panel traversal, whose final
        // step loadGuide -> search is declared below so Search is never
        // skipped whichever way the panel is entered).
        sourcesButton.nextFocusDownId = search.id
        loadGuideButton.nextFocusDownId = search.id
        search.nextFocusDownId = hideNoGuide.id
        search.nextFocusUpId = sourcesButton.id
        favoriteStore = FavoriteChannelStore(this)
        favorites = favoriteStore.load()
        favoritesOnly = CheckBox(this).apply {
            text = "Favorites only"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("favorites_only", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("favorites_only", checked).apply()
                if (checked && favorites.isEmpty()) {
                    showStatus("No favorites yet. Long-press a channel to add it.")
                }
                renderChannels()
            }
        }
        root.addView(favoritesOnly)
        guideMappingStore = GuideMappingStore(this)
        guideMappings = guideMappingStore.load()
        guideDoctorButton = button("Guide Doctor") { openGuideDoctor() }
        root.addView(guideDoctorButton)
        playerView = PlayerView(this).apply {
            useController = true
            setBackgroundColor(Color.BLACK)
            isFocusable = true
        }
        root.addView(playerView, LinearLayout.LayoutParams(-1, 0, 0.7f))
        // Opt-in only: the two tile views exist from creation but stay hidden in Classic Cable.
        multiviewButton = button("Multiview: off") { toggleMultiview() }
        root.addView(multiviewButton)
        tileViews = Array(MultiviewTileController.MAX_TILES) { index ->
            PlayerView(this).apply {
                useController = false
                setBackgroundColor(Color.BLACK)
                isFocusable = true
                foreground = focusRingForeground()
                contentDescription = "Video tile ${index + 1}, empty"
                // A focusable View turns D-pad OK / ENTER into performClick on Android.
                setOnClickListener { onTileClicked(index) }
            }
        }
        tileRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = android.view.View.GONE
            tileViews.forEachIndexed { index, view ->
                addView(view, LinearLayout.LayoutParams(0, -1, 1f).apply {
                    if (index > 0) leftMargin = dp(4)
                })
            }
        }
        root.addView(tileRow, LinearLayout.LayoutParams(-1, 0, 0.7f))
        status = label("Enter an M3U URL to begin", 13)
        status.setOnClickListener { showStreamReport() }
        root.addView(status)
        diagnosticsSummary = label("Autonomous QA: scheduled", 12)
        root.addView(diagnosticsSummary)
        // A single focus-scrollable action row keeps the TV guide visible on short screens.
        val dvrActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Programme details") { showFocusedProgramDetails() })
            addView(button("Record focused program") { recordFocusedProgram() })
            addView(button("Series focused program") { toggleSeriesRule() })
            addView(button("Cancel scheduled recording") { cancelFocusedSchedule() })
            addView(button("Exact DVR timing") { openExactAlarmSettings() })
            addView(button("Stop recording") { stopRecording() })
            addView(button("Timeshift on / off") { toggleTimeshift() })
            addView(button("Back 10 s") { timeshiftBack() })
            addView(button("Live") { timeshiftLive() })
            addView(button("Export backup") { exportBackup() })
            addView(button("Restore backup") { restoreBackup() })
            addView(button("Parental PIN") { openParentalPin() })
            addView(button("Restrict group") { restrictGroupPrompt(restricted = true) })
            addView(button("Release group") { restrictGroupPrompt(restricted = false) })
            addView(button("Restrict channel") { restrictChannelPrompt(restricted = true) })
            addView(button("Release channel") { restrictChannelPrompt(restricted = false) })
            addView(button("Guide / Recordings") { toggleRecordings() })
            addView(button("Protect / Unprotect") { toggleFocusedRecordingProtection() })
            addView(button("Delete recording") { deleteFocusedRecording() })
            addView(button("Choose recording storage") { chooseRecordingStorage() })
            addView(button("Use internal recording storage") { useInternalRecordingStorage() })
            addView(button("Self-test report") { showDiagnostics() })
            if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                addView(button("Run device checks") { runDeviceUiChecks() })
            }
        }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            addView(dvrActions)
        })
        timeRail = label("", 14).apply {
            setBackgroundColor(Color.rgb(18, 31, 50))
            setPadding(dp(194), dp(8), dp(8), dp(8))
        }
        root.addView(timeRail)
        channelAdapter = CableGuideAdapter(
            this,
            onChannelSelected = ::play,
            onProgramFocused = { channel, program ->
                focusedChannel = channel
                focusedProgram = program
                showStatus(GuideProgramDetailPolicy.statusText(channel.name, program))
            },
            onWindowShift = { direction ->
                guideWindowShiftCount++
                lastGuideWindowShift = direction
                shiftGuideWindow(direction * guideStepSeconds)
            },
            onChannelLongPressed = ::toggleFavorite,
        )
        recordingAdapter = RecordingLibraryAdapter(
            this,
            ::playRecording,
        ) { entry ->
            focusedRecording = entry
            showStatus(entry.title + if (entry.isProtected) " · Protected" else " · Recording")
        }
        channelList = GuideRowList(this).apply {
            adapter = channelAdapter
            isFocusable = true
            dividerHeight = 0
        }
        root.addView(channelList, LinearLayout.LayoutParams(-1, 0, 1.3f))
        if (retained != null) {
            renderChannels()
            showStatus(
                "Restored ${retained.channels.size} channels" +
                    if (retained.guide == null) "" else " and guide",
            )
        }
        // Reclaim only reservations abandoned by an earlier app process.
        // This is queued first on the existing serial worker, before any
        // user-initiated booking can begin. Never run Keystore/SQLite on UI.
        worker.execute {
            RecordingScheduler.recoverAbandonedPreparations(applicationContext)
        }
        // Run bounded offline QA before potentially slow DVR alarm re-arming.
        scheduleSelfTests()
        worker.execute {
            val playlist = runCatching { secureSources.load("playlist") }.getOrNull()
            val epg = runCatching { secureSources.load("guide") }.getOrNull()
            val hadPendingSchedules = runCatching {
                RecordingScheduler.rearmPending(this)
            }.getOrDefault(false)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (playlistUrl.text.isEmpty()) playlist?.let { playlistUrl.setText(it) }
                    if (guideUrl.text.isEmpty()) epg?.let { guideUrl.setText(it) }
                    // Avoid a second expensive parser/Keystore/SQLite QA pass on
                    // the ordinary startup path with no scheduled DVR jobs.
                    if (hadPendingSchedules) scheduleSelfTests()
                    if (retained == null) {
                        // Rebuild transient guide/channel state after process death
                        // using saved encrypted source references. No large Bundle
                        // and no separate worker. A user-initiated import wins.
                        if (playlist != null && SourceRecoveryPolicy.shouldRestore(
                                savedUrl = playlist,
                                displayedUrl = playlistUrl.text.toString(),
                                hasLoadedData = channels.isNotEmpty(),
                                hasActiveImport = playlistEpoch.get() != 0,
                            )
                        ) {
                            importPlaylist(playlist, saveOnSuccess = false)
                        }
                        if (epg != null && SourceRecoveryPolicy.shouldRestore(
                                savedUrl = epg,
                                displayedUrl = guideUrl.text.toString(),
                                hasLoadedData = guide != null,
                                hasActiveImport = guideEpoch.get() != 0,
                            )
                        ) {
                            importGuide(epg, saveOnSuccess = false)
                        }
                    }
                }
            }
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                uiHandler.removeCallbacks(searchRefresh)
                uiHandler.postDelayed(searchRefresh, 160)
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        // Only debug APKs explicitly launched for automated CI perform focus
        // probes. Normal users never have their focus moved by testing.
        if (isDebugQaEnabled()) root.post { runDebugUiFocusProbe() }
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.ui_checks", false) == true
        ) {
            root.post { runDeviceUiChecks() }
        }
        if (isServiceStopLaunch()) {
            worker.execute { OnDeviceSelfTest.runServiceStopOnly(applicationContext) }
        }
        if (isBackupCheckLaunch()) worker.execute { BackupQa.run(applicationContext) }
        if (isParentalCheckLaunch()) worker.execute { ParentalQa.run(applicationContext) }
        if (isUpgradeCheckLaunch()) worker.execute { UpgradeQa.run(applicationContext) }
        if (isAlarmLaunch()) {
            worker.execute { OnDeviceSelfTest.runAlarmOnly(applicationContext) }
        }
        qaPlaybackUrl()?.let { url -> root.post { runQaPlayback(url) } }
        qaRapidSwitchBaseUrl()?.let { url -> root.post { runQaRapidSwitch(url) } }
        qaTimeshiftUrl()?.let { url -> root.post { runQaTimeshift(url) } }
        qaTimeshiftControlsUrl()?.let { url -> root.post { runQaTimeshiftControls(url) } }
        qaImportUrls()?.let { (playlist, guide) -> root.post { runQaImport(playlist, guide) } }
        // Debug-only startup-recovery QA. Runs synchronously, so the field and import state are set before the
        // startup restore callback that the worker posts to the UI thread.
        qaRecoveryMode()?.let { mode -> runRecoveryQa(mode) }
        if (isKeyLaunch()) root.post { armQaKeyReport() }
        if (isGuideScaleCheckLaunch()) root.post { GuideScaleCheck.run(this) }
    }

    /** Debug-only: opens the recording folder picker so CI can select a folder on the emulator. */
    private fun isPickFolderLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.pick_folder", false) == true

    /** Debug-only: clears the saved recording folder so the checks after the external-storage check use internal storage. */
    private fun isInternalStorageLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.use_internal_storage", false) == true

    /** Debug-only: an http(s) URL used by an isolated scheduled-recording launch. */
    private fun qaScheduledUrl(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.scheduled_url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    /** Debug-only: an http(s) URL the recorder service copies in an isolated CI launch. */
    private fun qaRecordUrl(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.record_url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    /** Debug-only: an isolated CI launch that checks the activity is recreated after rotation. */
    private fun isRotationLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.rotation", false) == true

    private fun recordRotationCreate(recreated: Boolean) {
        val report = java.io.File(filesDir, "tuneros-rotation-report.txt")
        if (recreated) {
            report.appendText("PASS\tqa-rotation-recreate\trecreated after orientation change\n")
        } else {
            report.writeText("CREATED\n")
        }
    }

    /** Debug-only: an isolated CI launch that records remote key input reaching this activity. */
    private fun isKeyLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.keys", false) == true

    private var qaKeyReportFile: java.io.File? = null
    private var qaKeyCount = 0
    private var qaKeyFirstFocus: Any? = null
    private var qaKeyFocusChanged = false

    private fun armQaKeyReport() {
        val report = java.io.File(filesDir, "tuneros-key-report.txt")
        report.writeText("ARMED\n")
        qaKeyFirstFocus = currentFocus
        qaKeyReportFile = report
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = super.dispatchKeyEvent(event)
        val report = qaKeyReportFile
        if (report != null) {
            report.appendText("KEY\t" + event.keyCode + "\t" + event.action + "\n")
        }
        if (report != null && event.action == KeyEvent.ACTION_UP) {
            qaKeyCount++
            if (currentFocus !== qaKeyFirstFocus) qaKeyFocusChanged = true
            if (qaKeyCount == 4) {
                report.appendText("PASS\tqa-remote-key-input\tkeys=4 focusChanged=" + qaKeyFocusChanged + "\n")
            }
        }
        return handled
    }

    /** Debug-only: playlist and guide URLs imported by an isolated CI launch. Never saved. */
    private fun qaImportUrls(): Pair<String, String>? {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null
        val playlist = intent?.getStringExtra("tuneros.debug.import_playlist_url") ?: return null
        val guide = intent?.getStringExtra("tuneros.debug.import_guide_url") ?: return null
        val validPlaylist = playlist.startsWith("http://") || playlist.startsWith("https://")
        val validGuide = guide.startsWith("http://") || guide.startsWith("https://")
        return if (validPlaylist && validGuide) playlist to guide else null
    }

    /** Debug-only startup-recovery QA: "seed" saves a user import, "bad" tries a failing import, "check" only cold-starts. */
    private fun qaRecoveryMode(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.recovery_mode")?.takeIf { it == "seed" || it == "bad" || it == "check" }
        } else {
            null
        }

    /** Debug-only: an http(s) URL for a startup-recovery QA launch. Never logged or written to a report. */
    private fun qaRecoveryUrl(extra: String): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra(extra)?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    // Debug-only startup-recovery QA. Its report holds PASS/FAIL, ids and counts, never a URL.
    private var recoveryBefore: String? = null

    private fun appendRecoveryLine(state: String, id: String, detail: String) {
        java.io.File(filesDir, "tuneros-recovery-report.txt").appendText("$state\t$id\t$detail\n")
    }

    /** Polls on the UI thread until [ready] holds, then calls [done] with true, or with false at the deadline. */
    private fun awaitRecovery(ready: () -> Boolean, done: (Boolean) -> Unit) {
        val deadline = SystemClock.elapsedRealtime() + 90_000L
        lateinit var poll: Runnable
        poll = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            when {
                ready() -> done(true)
                SystemClock.elapsedRealtime() >= deadline -> done(false)
                else -> uiHandler.postDelayed(poll, 250L)
            }
        }
        uiHandler.post(poll)
    }

    private fun loadedCounts(): String = "channels=${channels.size} programs=${guide?.programs?.size ?: 0}"

    private fun runRecoveryQa(mode: String) {
        when (mode) {
            "seed" -> {
                val playlist = qaRecoveryUrl("tuneros.debug.recovery_playlist_url")
                val guideSource = qaRecoveryUrl("tuneros.debug.recovery_guide_url")
                if (playlist == null || guideSource == null) {
                    appendRecoveryLine("FAIL", "qa-startup-recovery-seed", "missing URL extras")
                    return
                }
                importPlaylist(playlist, saveOnSuccess = true)
                importGuide(guideSource, saveOnSuccess = true)
                awaitRecovery(ready = { channels.isNotEmpty() && guide != null }) { loaded ->
                    val counts = loadedCounts()
                    worker.execute {
                        val saved = secureSources.load("playlist") == playlist &&
                            secureSources.load("guide") == guideSource
                        appendRecoveryLine(
                            if (loaded && saved) "PASS" else "FAIL",
                            "qa-startup-recovery-seed",
                            "$counts saved=$saved",
                        )
                    }
                }
            }
            "check" -> awaitRecovery(ready = { channels.isNotEmpty() && guide != null }) { loaded ->
                appendRecoveryLine(if (loaded) "PASS" else "FAIL", "qa-startup-recovery", loadedCounts())
            }
            "bad" -> {
                val badPlaylist = qaRecoveryUrl("tuneros.debug.recovery_playlist_url")
                if (badPlaylist == null) {
                    appendRecoveryLine("FAIL", "qa-startup-recovery-bad-import", "missing URL extra")
                    return
                }
                // Set the field and start the import before the startup restore callback can run, so the restore
                // cannot start for this field. Read the saved playlist on the worker before the import starts.
                playlistUrl.setText(badPlaylist)
                worker.execute {
                    recoveryBefore = runCatching { secureSources.load("playlist") }.getOrNull()
                }
                importPlaylist(badPlaylist, saveOnSuccess = true)
                awaitRecovery(ready = { qaPlaylistFailure != null }) { failed ->
                    worker.execute {
                        val after = runCatching { secureSources.load("playlist") }.getOrNull()
                        val unchanged = failed && recoveryBefore != null && recoveryBefore == after
                        val detail = if (unchanged) "failed import left the saved playlist unchanged" else "failed=$failed unchanged=false"
                        appendRecoveryLine(if (unchanged) "PASS" else "FAIL", "qa-startup-recovery-bad-import", detail)
                    }
                }
            }
        }
    }

    // Debug-only QA: the class name of the last failed import. Never a URL or an error message.
    private var qaPlaylistFailure: String? = null
    private var qaGuideFailure: String? = null

    /**
     * Runs the real playlist and guide imports (without saving the URLs) and reports the parsed
     * counts once both are loaded, or FAIL at the deadline. Counts are checked by the CI script.
     */
    private fun runQaImport(playlistUrl: String, guideUrl: String) {
        val report = java.io.File(filesDir, "tuneros-import-report.txt")
        report.writeText("RUNNING\n")
        importPlaylist(playlistUrl, saveOnSuccess = false)
        importGuide(guideUrl, saveOnSuccess = false)
        val handler = android.os.Handler(mainLooper)
        // Public guides can be large and slow on the emulator; allow several minutes.
        val deadline = android.os.SystemClock.elapsedRealtime() + 300_000
        lateinit var poll: Runnable
        poll = Runnable {
            val channelCount = channels.size
            val programCount = guide?.programs?.size ?: 0
            val failure = qaPlaylistFailure ?: qaGuideFailure
            when {
                channelCount > 0 && programCount > 0 -> report.appendText(
                    "PASS\tqa-loopback-import\tchannels=" + channelCount + " programs=" + programCount + "\n",
                )
                // Fail as soon as an import reports an error (class name only), not at the deadline.
                failure != null -> report.appendText(
                    "FAIL\tqa-loopback-import\tchannels=" + channelCount + " programs=" + programCount +
                        " reason=" + failure + "\n",
                )
                android.os.SystemClock.elapsedRealtime() > deadline -> report.appendText(
                    "FAIL\tqa-loopback-import\tchannels=" + channelCount + " programs=" + programCount +
                        " reason=timeout\n",
                )
                else -> handler.postDelayed(poll, 500)
            }
        }
        handler.postDelayed(poll, 500)
    }

    /** Debug-only: an http(s) URL to decode in an isolated CI launch. Never set for users. */
    private fun qaPlaybackUrl(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.playback_url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    /** Debug-only: base http(s) URL for the rapid channel-switch stress launch. Never set for users. */
    private fun qaRapidSwitchBaseUrl(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.rapid_switch_url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    /**
     * Debug-only rapid channel-switch stress on scratch data. Drives the REAL [play] path
     * (player create/reuse/release per [PlayerReusePolicy]) across synthetic channels back to
     * back with no settle wait, then settles on the last channel and writes PASS/FAIL lines
     * plus thread/PSS samples to tuneros-rapid-switch-report.txt. The optional
     * tuneros.debug.rapid_switch_count extra (default 100, clamped 10..200) sizes the run.
     * Alternating provider headers force the release/recreate path on every other switch;
     * same-header switches exercise MediaItem replacement on the reused player. The base URL
     * is never logged or written to the report; synthetic channel names carry no secrets.
     */
    private fun runQaRapidSwitch(baseUrl: String) {
        val report = java.io.File(filesDir, "tuneros-rapid-switch-report.txt")
        report.writeText("RUNNING\n")
        val count = (intent?.getIntExtra("tuneros.debug.rapid_switch_count", 100) ?: 100)
            .coerceIn(10, 200)
        // Warm the process first so the baseline below already includes the player,
        // decoder and render-thread pools a single sustained player needs.
        play(
            Channel(
                id = "qa-rapid-warmup",
                name = "qa-rapid-warmup",
                streamUrl = baseUrl,
            ),
        )
        fun sample(label: String): Pair<Int, Long> {
            val threads = Thread.getAllStackTraces().size
            val pss = android.os.Debug.getPss()
            report.appendText("SAMPLE\t$label\tthreads=$threads\tpssKiB=$pss\n")
            return threads to pss
        }
        // Wait for the warmup player to settle (bounded) before taking the baseline.
        val warmDeadline = SystemClock.elapsedRealtime() + 60_000L
        fun awaitWarmup() {
            when {
                isFinishing || isDestroyed -> return
                player?.isPlaying == true -> rapidSwitchStep(report, baseUrl, count, 0, sample("baseline"))
                SystemClock.elapsedRealtime() >= warmDeadline -> {
                    report.appendText(
                        "FAIL\tqa-rapid-switch-warmup\tno playing state within 60 seconds " +
                            "state=${player?.playbackState} playing=${player?.isPlaying}\n",
                    )
                    rapidSwitchFinish(report, count, sample("baseline"), sample("after"), settleFailed = true)
                }
                else -> uiHandler.postDelayed({ awaitWarmup() }, 250L)
            }
        }
        uiHandler.postDelayed({ awaitWarmup() }, 250L)
    }

    private fun rapidSwitchStep(
        report: java.io.File,
        baseUrl: String,
        count: Int,
        index: Int,
        baseline: Pair<Int, Long>,
    ) {
        if (index >= count) {
            rapidSwitchSettle(report, baseUrl, count, baseline)
            return
        }
        // Header pattern per index%8 mixes same-header switches (A after A, B after B:
        // MediaItem replacement on the reused player) with cross-header switches
        // (release + recreate) and one header-less channel, so both paths in
        // PlayerReusePolicy are stressed in one run.
        val channel = when (index % 8) {
            0 -> Channel("qa-rapid-0", "qa-rapid-0", "$baseUrl?n=$index", userAgent = "QaRapid/A")
            1 -> Channel("qa-rapid-1", "qa-rapid-1", "$baseUrl?n=$index", userAgent = "QaRapid/A")
            2 -> Channel("qa-rapid-2", "qa-rapid-2", "$baseUrl?n=$index", userAgent = "QaRapid/B")
            3 -> Channel("qa-rapid-3", "qa-rapid-3", "$baseUrl?n=$index", userAgent = "QaRapid/B")
            4 -> Channel("qa-rapid-4", "qa-rapid-4", "$baseUrl?n=$index", userAgent = "QaRapid/A")
            5 -> Channel("qa-rapid-5", "qa-rapid-5", "$baseUrl?n=$index", userAgent = "QaRapid/A")
            6 -> Channel("qa-rapid-6", "qa-rapid-6", "$baseUrl?n=$index", userAgent = "QaRapid/B")
            else -> Channel("qa-rapid-7", "qa-rapid-7", "$baseUrl?n=$index")
        }
        val before = player
        play(channel)
        val after = player
        val reused = before != null && before === after
        report.appendText(
            "SWITCH\tindex=$index\tchannel=${channel.id}\treused=$reused\t" +
                "playerNull=${after == null}\tstate=${after?.playbackState}\n",
        )
        qaRapidSwitchReused = if (reused) qaRapidSwitchReused + 1 else qaRapidSwitchReused
        qaRapidSwitchCreated = if (!reused) qaRapidSwitchCreated + 1 else qaRapidSwitchCreated
        // No settle wait: the next switch supersedes this one immediately. This is the
        // rapid-switching stress under test; a leaked player/decoder would surface as
        // thread growth and logcat errors, not as a hang here.
        uiHandler.post { rapidSwitchStep(report, baseUrl, count, index + 1, baseline) }
    }

    private fun rapidSwitchSettle(
        report: java.io.File,
        baseUrl: String,
        count: Int,
        baseline: Pair<Int, Long>,
    ) {
        play(Channel("qa-rapid-final", "qa-rapid-final", baseUrl, userAgent = "QaRapid/A"))
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        fun awaitSettled() {
            when {
                isFinishing || isDestroyed -> return
                player?.isPlaying == true && (player?.currentPosition ?: 0L) > 500L -> {
                    val after = Thread.getAllStackTraces().size to android.os.Debug.getPss()
                    report.appendText(
                        "SAMPLE\tafter\tthreads=${after.first}\tpssKiB=${after.second}\n",
                    )
                    rapidSwitchFinish(report, count, baseline, after)
                }
                SystemClock.elapsedRealtime() >= deadline -> {
                    val after = Thread.getAllStackTraces().size to android.os.Debug.getPss()
                    report.appendText(
                        "SAMPLE\tafter\tthreads=${after.first}\tpssKiB=${after.second}\n",
                    )
                    report.appendText(
                        "FAIL\tqa-rapid-switch-settle\tfinal channel not playing within 60 seconds " +
                            "state=${player?.playbackState} playing=${player?.isPlaying}\n",
                    )
                    rapidSwitchFinish(report, count, baseline, after, settleFailed = true)
                }
                else -> uiHandler.postDelayed({ awaitSettled() }, 250L)
            }
        }
        uiHandler.postDelayed({ awaitSettled() }, 250L)
    }

    private fun rapidSwitchFinish(
        report: java.io.File,
        count: Int,
        baseline: Pair<Int, Long>,
        after: Pair<Int, Long>,
        settleFailed: Boolean = false,
    ) {
        val threadDelta = after.first - baseline.first
        val pssDelta = after.second - baseline.second
        val threadOk = threadDelta in -8..16
        // Release first, then verify: the field must actually be null afterwards.
        releasePlayer()
        val released = player == null
        val pass = threadOk && !settleFailed && released
        report.appendText(
            (if (pass) "PASS" else "FAIL") + "\tqa-rapid-switch-stress\t" +
                "switches=$count reused=$qaRapidSwitchReused created=$qaRapidSwitchCreated " +
                "threadsBefore=${baseline.first} threadsAfter=${after.first} threadDelta=$threadDelta " +
                "pssBeforeKiB=${baseline.second} pssAfterKiB=${after.second} pssDeltaKiB=$pssDelta " +
                "playerReleased=$released settleFailed=$settleFailed\n",
        )
        qaRapidSwitchReused = 0
        qaRapidSwitchCreated = 0
    }

    // Debug-only rapid-switch counters; reset when the stress run finishes.
    private var qaRapidSwitchReused = 0
    private var qaRapidSwitchCreated = 0

    /** Debug-only: an http(s) channel URL for the timeshift controls check in an isolated CI launch. Never set for users. */
    private fun qaTimeshiftControlsUrl(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.timeshift_controls_url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    /**
     * Debug-only timeshift controls check on scratch data. It plays a live channel, turns timeshift on, and then checks in
     * turn that the player switches to the ring, advances, steps back, returns to the live edge, turns timeshift off, and
     * that the ring is removed. Each step writes one PASS or FAIL line to the timeshift controls report.
     */
    private fun runQaTimeshiftControls(url: String) {
        val report = java.io.File(filesDir, "tuneros-timeshift-controls-report.txt")
        report.writeText("RUNNING\n")
        play(Channel(id = "qa-timeshift-controls", name = "qa-timeshift-controls", streamUrl = url))
        qaAwait(report, "qa-timeshift-first-frame", 60_000L, {
            player?.isPlaying == true && (player?.currentPosition ?: 0L) > 1_000L
        }) {
            toggleTimeshift()
            qaAwait(report, "qa-timeshift-on", 60_000L, { isShowingRing(player) }) {
                qaAwait(report, "qa-timeshift-advances", 60_000L, { (player?.currentPosition ?: 0L) > 12_000L }) {
                    val before = player?.currentPosition ?: 0L
                    timeshiftBack()
                    qaAwait(report, "qa-timeshift-back", 15_000L, {
                        (player?.currentPosition ?: Long.MAX_VALUE) < before - 5_000L
                    }, { playerDiagnostics() }) {
                        timeshiftLive()
                        qaAwait(report, "qa-timeshift-live", 15_000L, {
                            (player?.currentLiveOffset ?: Long.MAX_VALUE) in 0L..8_000L
                        }, { playerDiagnostics() }) {
                            toggleTimeshift()
                            qaAwait(report, "qa-timeshift-off", 15_000L, { isLiveHttp(player) }) {
                                qaAwait(report, "qa-timeshift-cleanup", 20_000L, {
                                    !java.io.File(cacheDir, "timeshift").exists()
                                }) {}
                            }
                        }
                    }
                }
            }
        }
    }

    /** Polls [condition] twice a second. Writes PASS and runs [then] once it holds, or writes FAIL after [timeoutMillis]. */
    private fun qaAwait(
        report: java.io.File,
        checkId: String,
        timeoutMillis: Long,
        condition: () -> Boolean,
        detail: () -> String = { "" },
        then: () -> Unit,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        fun poll() {
            when {
                condition() -> {
                    report.appendText("PASS\t$checkId\tmet\n")
                    then()
                }
                System.currentTimeMillis() > deadline ->
                    report.appendText("FAIL\t$checkId\tnot met within ${timeoutMillis / 1000} seconds; ${detail()}\n")
                else -> uiHandler.postDelayed({ poll() }, 500L)
            }
        }
        poll()
    }

    /** The player's live state, written when a timeshift control check does not pass. */
    private fun playerDiagnostics(): String =
        "live=${player?.isCurrentMediaItemLive} offset=${player?.currentLiveOffset} position=${player?.currentPosition} " +
            "state=${player?.playbackState} playing=${player?.isPlaying} ring=${isShowingRing(player)}"

    /** Debug-only: an http(s) URL for the timeshift check in an isolated CI launch. Never set for users. */
    private fun qaTimeshiftUrl(): String? =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent?.getStringExtra("tuneros.debug.timeshift_url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        } else {
            null
        }

    /**
     * Debug-only timeshift check on scratch data; see [TimeshiftQa]. The window size is a debug extra, so a short run
     * fills it.
     */
    private fun runQaTimeshift(url: String) {
        val maxSegments = (intent?.getIntExtra("tuneros.debug.timeshift_segments", 6) ?: 6).coerceIn(2, 20)
        val report = java.io.File(filesDir, "tuneros-timeshift-report.txt")
        TimeshiftQa(
            report = report,
            ringDirectory = java.io.File(cacheDir, "timeshift-qa"),
            handler = android.os.Handler(mainLooper),
            playLocal = { uri, onFinished ->
                runQaPlayback(uri, report, "qa-timeshift-playback", reset = false, onFinished = onFinished)
            },
        ).run(url, maxSegments)
    }

    /**
     * Plays [url] with ExoPlayer into an off-screen ImageReader surface and waits for the first
     * rendered video frame. Writes its own report file; a 60 second deadline makes it FAIL.
     * [onFinished] receives PASS or FAIL once the check has ended.
     */
    private fun runQaPlayback(
        url: String,
        report: java.io.File = java.io.File(filesDir, "tuneros-playback-report.txt"),
        checkId: String = "qa-playback-first-frame",
        reset: Boolean = true,
        onFinished: ((String) -> Unit)? = null,
    ) {
        if (reset) report.writeText("RUNNING\n")
        val reader = android.media.ImageReader.newInstance(
            320, 240, android.graphics.ImageFormat.YUV_420_888, 3,
        )
        // Keep images flowing so rendering never stalls waiting for the app to release them.
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, null)
        val evidence = FirstResponseRecorder()
        val player = ExoPlayer.Builder(applicationContext)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    DefaultDataSource.Factory(applicationContext, DefaultHttpDataSource.Factory())
                        .setTransferListener(evidence),
                ),
            )
            .build()
        var finished = false
        fun finish(state: String, detail: String) {
            if (finished) return
            finished = true
            report.appendText(state + "\t" + checkId + "\t" + detail + "\n")
            player.release()
            reader.close()
            onFinished?.invoke(state)
        }
        player.setVideoSurface(reader.surface)
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                finish("PASS", "first video frame rendered")
            }

            override fun onPlayerError(error: PlaybackException) {
                val detail = StreamDoctor.describe(evidenceOf(error, evidence))
                finish("FAIL", "player error code ${error.errorCode}" + (if (detail.isEmpty()) "" else "; $detail"))
            }
        })
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.playWhenReady = true
        android.os.Handler(mainLooper).postDelayed(
            { finish("FAIL", "no first video frame within 60 seconds") }, 60_000,
        )
    }

    private fun isInvalidStartLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.invalid_start", false) == true

    private fun isSeriesCheckLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.series_check", false) == true

    private fun isBackupCheckLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.backup_check", false) == true

    private fun isParentalCheckLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.parental_check", false) == true

    /** Debug-only: the isolated CI launch that checks a PIN saved before an in-place upgrade. See [UpgradeQa]. */
    private fun isUpgradeCheckLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.upgrade_check", false) == true

    private fun isGuideScaleCheckLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.guide_scale_check", false) == true

    /** Runs [onUnlocked] now when the session is unlocked, or after the PIN is entered and accepted. */
    private fun requireParentalPin(onUnlocked: () -> Unit) {
        if (parentalUnlocked) {
            onUnlocked()
            return
        }
        if (!parentalStore.hasPin()) {
            showStatus("This channel is restricted: set a parental PIN with the Parental PIN button first")
            return
        }
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN"
        }
        activeDialog = AlertDialog.Builder(this)
            .setTitle("Parental PIN")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                val pin = input.text.toString()
                worker.execute {
                    val outcome = parentalStore.verify(pin)
                    runOnUiThread { handleParentalOutcome(outcome, onUnlocked) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handleParentalOutcome(outcome: ParentalAttemptLimit.Outcome?, onUnlocked: () -> Unit) {
        when (outcome) {
            ParentalAttemptLimit.Outcome.Accepted -> {
                parentalUnlocked = true
                onUnlocked()
            }
            is ParentalAttemptLimit.Outcome.Rejected -> showStatus("Wrong PIN: ${outcome.attemptsLeft} tries left")
            is ParentalAttemptLimit.Outcome.Locked -> {
                val seconds = ((outcome.untilMillis - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L)
                showStatus("Too many wrong PINs: try again in $seconds seconds")
            }
            null -> showStatus("No parental PIN is set")
        }
    }

    /** The Parental PIN button: sets the PIN the first time, and unlocks the session after that. */
    private fun openParentalPin() {
        if (parentalStore.hasPin()) {
            requireParentalPin { showStatus("Parental controls are unlocked for this session") }
            return
        }
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "4 to 8 digits"
        }
        activeDialog = AlertDialog.Builder(this)
            .setTitle("Set a parental PIN")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val pin = input.text.toString()
                if (!ParentalPin.isValid(pin)) {
                    showStatus("The PIN must be 4 to 8 digits")
                    return@setPositiveButton
                }
                worker.execute {
                    parentalStore.setPin(pin)
                    runOnUiThread {
                        parentalUnlocked = true
                        showStatus("Parental PIN saved: restricted groups need it")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Restricts or releases a channel group by name, after the PIN unlocks the session. */
    private fun restrictChannelPrompt(restricted: Boolean) {
        requireParentalPin {
            val input = EditText(this).apply { hint = "Channel name" }
            activeDialog = AlertDialog.Builder(this)
                .setTitle(if (restricted) "Restrict a channel" else "Release a channel")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    try {
                        parentalStore.restrictChannel(input.text.toString(), restricted)
                        showStatus(if (restricted) "Channel restricted" else "Channel released")
                    } catch (error: IllegalArgumentException) {
                        showStatus("Enter a channel name; up to ${ParentalPolicy.MAX_RESTRICTED_GROUPS} can be restricted")
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun restrictGroupPrompt(restricted: Boolean) {
        requireParentalPin {
            val input = EditText(this).apply { hint = "Channel group name" }
            activeDialog = AlertDialog.Builder(this)
                .setTitle(if (restricted) "Restrict a channel group" else "Release a channel group")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    try {
                        parentalStore.restrict(input.text.toString(), restricted)
                        showStatus(if (restricted) "Group restricted" else "Group released")
                    } catch (error: IllegalArgumentException) {
                        showStatus("Enter a group name; up to ${ParentalPolicy.MAX_RESTRICTED_GROUPS} groups can be restricted")
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun isAlarmLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.alarm", false) == true

    private fun isServiceStopLaunch(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.service_stop", false) == true

    private fun isDebugQaEnabled(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("tuneros.debug.qa", false) == true

    private fun runDebugUiFocusProbe() {
        if (isFinishing || isDestroyed) return
        val original = currentFocus
        // Android phone emulators start in touch mode; a TV remote key would
        // leave touch mode before moving focus. Model that transition here so
        // the probe tests D-pad behavior rather than touchscreen focus rules.
        var failed = 0L
        val enteredDpadMode = if (sourcesButton.isInTouchMode) {
            sourcesButton.requestFocusFromTouch()
        } else {
            sourcesButton.requestFocus()
        }
        if (!enteredDpadMode || !sourcesButton.hasFocus()) failed = failed or 1L
        if (!search.requestFocus() || !search.hasFocus()) failed = failed or 2L
        if (!hideNoGuide.requestFocus() || !hideNoGuide.hasFocus()) failed = failed or 4L
        // Search downward from an actually focused field, not from a view that
        // was previously focused and then replaced by the checkbox.
        if (!search.requestFocus() || !search.hasFocus()) failed = failed or 8L
        val next = search.focusSearch(View.FOCUS_DOWN)
        if (next == null || next === search || !next.isFocusable) {
            failed = failed or 16L
        } else if (!next.requestFocus() || !next.hasFocus()) {
            failed = failed or 32L
        }
        original?.requestFocus()
        observe(
            if (failed == 0L) OnDeviceSelfTest.Event.UI_FOCUS_PROBE_PASS
            else OnDeviceSelfTest.Event.UI_FOCUS_PROBE_FAIL,
            failed,
        )
        val emptyTimelineWorks = runCatching { debugEmptyTimelineNavigation() }.getOrDefault(false)
        observe(
            if (emptyTimelineWorks) OnDeviceSelfTest.Event.UI_EMPTY_TIMELINE_PASS
            else OnDeviceSelfTest.Event.UI_EMPTY_TIMELINE_FAIL,
        )
        val markerPassed = runCatching { debugClockMarkerRefresh() }.getOrDefault(false)
        observe(
            if (markerPassed) OnDeviceSelfTest.Event.UI_CLOCK_MARKER_PASS
            else OnDeviceSelfTest.Event.UI_CLOCK_MARKER_FAIL,
        )
        scheduleSelfTests()
    }

    /**
     * Debug-only drawing probe. Uses one tiny software bitmap to verify that
     * changing the now timestamp moves, then removes, the marker without
     * re-binding programmes or touching the real guide or player.
     */
    private fun debugClockMarkerRefresh(): Boolean {
        val timeline = ProgramTimelineView(
            context = this,
            onChannelSelected = {},
            onProgramFocused = { _, _ -> },
            onWindowShift = {},
        )
        timeline.bind(
            channel = Channel("qa-clock", "QA clock", "https://example.invalid/qa-clock"),
            entries = listOf(TimelineEntry(0L, 100L)),
            fromEpochSeconds = 0L,
            toEpochSeconds = 100L,
            nowEpochSeconds = 25L,
            preferredProgramStart = null,
        )
        timeline.layout(0, 0, 100, 24)
        val bitmap = Bitmap.createBitmap(100, 24, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val marker = Color.rgb(255, 116, 64)
            timeline.draw(canvas)
            if (bitmap.getPixel(25, 12) != marker) return false
            bitmap.eraseColor(Color.TRANSPARENT)
            timeline.refreshNow(75L)
            timeline.draw(canvas)
            if (bitmap.getPixel(75, 12) != marker ||
                bitmap.getPixel(25, 12) == marker
            ) return false
            bitmap.eraseColor(Color.TRANSPARENT)
            timeline.refreshNow(125L)
            timeline.draw(canvas)
            return bitmap.getPixel(75, 12) != marker
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Debug-only UI smoke test. It invokes the actual timeline View's key handlers
     * with a synthetic, empty EPG row. It neither starts playback nor changes the
     * real guide, focus, or recorder state.
     */
    private fun debugEmptyTimelineNavigation(): Boolean {
        var shiftedRight = 0
        var shiftedLeft = 0
        var playedChannelId: String? = null
        val channel = Channel("qa-empty", "QA empty guide", "https://example.invalid/qa")
        val timeline = ProgramTimelineView(
            context = this,
            onChannelSelected = { playedChannelId = it.id },
            onProgramFocused = { _, _ -> },
            onWindowShift = { direction ->
                if (direction > 0) shiftedRight++ else shiftedLeft++
            },
        )
        timeline.bind(
            channel = channel,
            entries = listOf(TimelineEntry(0, 1800)),
            fromEpochSeconds = 0,
            toEpochSeconds = 1800,
            nowEpochSeconds = 0,
            preferredProgramStart = null,
        )
        if (!timeline.isFocusable || timeline.isClickable) return false
        val rightKey = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)
        val leftKey = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
        val keysWorked = timeline.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, rightKey) &&
            timeline.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, leftKey) &&
            shiftedRight == 1 && shiftedLeft == 1 &&
            !timeline.performClick() && playedChannelId == null
        if (!keysWorked) return false

        // This same ListView row is now rebound to a different channel. The
        // pending LEFT key must not alter the new channel's selected programme.
        val second = Channel("qa-second", "QA second channel", "https://example.invalid/other")
        val older = GuideProgram("qa-second", "Older", 0L, 900L)
        val newer = GuideProgram("qa-second", "Newer", 900L, 1800L)
        timeline.bind(
            channel = second,
            entries = listOf(
                TimelineEntry(0L, 900L, older),
                TimelineEntry(900L, 1800L, newer),
            ),
            fromEpochSeconds = 0L,
            toEpochSeconds = 1800L,
            nowEpochSeconds = 0L,
            preferredProgramStart = 900L,
        )
        return timeline.contentDescription == "QA second channel, Newer" &&
            timeline.performClick() && playedChannelId == "qa-second"
    }

    private fun scheduleSelfTests() {
        // Only one probe pass at once; use the app's existing serial worker.
        if (worker.isShutdown) return
        // The isolated service-stop launch must not share the process with the main pass.
        if (isServiceStopLaunch() || isAlarmLaunch() || isInvalidStartLaunch() || qaPlaybackUrl() != null || qaRapidSwitchBaseUrl() != null || qaImportUrls() != null || isKeyLaunch() || isRotationLaunch() || qaRecordUrl() != null || qaScheduledUrl() != null || isPickFolderLaunch() || isInternalStorageLaunch() || qaRecoveryMode() != null || isGuideScaleCheckLaunch()) return
        if (selfTestsQueued) {
            // An import completed while a previous pass was running: do not lose its results.
            selfTestsDirty = true
            return
        }
        selfTestsQueued = true
        val hasPlaylist = channels.isNotEmpty()
        val hasGuide = guide != null
        worker.execute {
            val report = runCatching {
                OnDeviceSelfTest.run(
                    applicationContext, hasPlaylist, hasGuide,
                    includeStress = isDebugQaEnabled(),
                )
            }
            runOnUiThread {
                selfTestsQueued = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                report.onSuccess { diagnosticsSummary.text = it.summary() }
                    .onFailure { diagnosticsSummary.text = "Autonomous QA: FAIL (runner)" }
                if (selfTestsDirty) {
                    selfTestsDirty = false
                    scheduleSelfTests()
                }
            }
        }
    }

    private fun observe(event: OnDeviceSelfTest.Event, value: Long = 0) {
        if (worker.isShutdown) return
        worker.execute {
            runCatching { OnDeviceSelfTest.observe(applicationContext, event, value) }
        }
    }

    private fun showDiagnostics() {
        val text = OnDeviceSelfTest.latestText(applicationContext)
        AlertDialog.Builder(this)
            .setTitle("Autonomous device diagnostics")
            .setMessage(text)
            .setPositiveButton("Close", null)
            .setNegativeButton("Run again") { _, _ -> scheduleSelfTests() }
            .setNeutralButton("Share report") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                runCatching { startActivity(Intent.createChooser(share, "Share TunerOS diagnostics")) }
                    .onFailure { showStatus("No compatible app available for sharing") }
            }
            .show()
    }

    private fun setSourcesVisible(visible: Boolean) {
        if (!::sourcePanel.isInitialized || !::sourcesButton.isInitialized) return
        sourcePanel.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
        sourcesButton.text = if (visible) "Hide sources" else "Show sources"
        // Keep the declared DOWN edge consistent with panel visibility: with
        // the panel hidden sources -> search directly; with it visible the
        // natural panel traversal applies (its final step into search is the
        // declared loadGuideButton -> search edge). A GONE next-focus target
        // would be skipped by focus search, but declaring the correct edge
        // explicitly keeps traversal deterministic.
        if (::search.isInitialized) {
            sourcesButton.nextFocusDownId = if (visible) View.NO_ID else search.id
        }
    }

    private fun label(value: String, size: Int): TextView = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(Color.WHITE)
        setPadding(dp(4), dp(3), dp(4), dp(3))
    }
    private fun urlField(hintText: String, initial: String): EditText = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        setText(initial)
        setTextColor(Color.WHITE)
        setHintTextColor(Color.LTGRAY)
        textSize = 15f
        isFocusableInTouchMode = true
    }
    private fun button(value: String, onClick: () -> Unit): Button = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { onClick() }
        foreground = focusRingForeground()
    }

    /** A white outline on the focused button, so a TV remote user can see where focus is. Unfocused buttons are unchanged. */
    private fun focusRingForeground(): StateListDrawable = focusRingDrawable(resources.displayMetrics.density)

    private fun loadPlaylist() = importPlaylist(playlistUrl.text.toString().trim(), true)

    private fun importPlaylist(url: String, saveOnSuccess: Boolean) {
        if (!isHttpUrl(url)) { showStatus("Enter a valid HTTP or HTTPS playlist URL"); return }
        val epoch = playlistEpoch.incrementAndGet()
        val startedAtMs = SystemClock.elapsedRealtime()
        showStatus("Importing channels…")
        worker.execute {
            val result = runCatching {
                downloader.open(url, 16L * 1024 * 1024).bufferedReader().use {
                    PlaylistParser.parseReport(it).also { parsed ->
                        require(parsed.channels.isNotEmpty()) { "Playlist contains no channels" }
                    }
                }
            }
            // Failed, empty or superseded imports must not overwrite a usable
            // encrypted source. Keep writes on the existing background worker.
            val saved = SourceRecoveryPolicy.mayCommit(
                result.isSuccess, epoch, playlistEpoch.get(),
            ) &&
                (!saveOnSuccess || runCatching {
                    secureSources.save("playlist", url)
                }.getOrDefault(false))
            runOnUiThread {
                if (epoch != playlistEpoch.get() || isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess {
                    channels = it.channels
                    // MAP-05: a confirmed, non-empty playlist is the only point where stale mapping keys can
                    // be identified. Failed/empty imports never reach this branch, so they fail closed.
                    if (guideMappings.isNotEmpty()) {
                        val liveKeys = channels.mapTo(HashSet(channels.size)) { channel -> channel.storageKey }
                        val pruned = GuideMappingStore.retain(guideMappings, liveKeys)
                        if (pruned !== guideMappings && guideMappingStore.save(pruned)) {
                            guideMappings = pruned
                        }
                    }
                    applyPendingFocusAnchor()
                    val warnings = it.warnings + if (saved) emptyList() else listOf("URL not saved securely")
                    showStatus("Loaded ${it.channels.size} channels" + if (warnings.isEmpty()) "" else "; WARNING: " + warnings.joinToString("; "))
                    renderChannels()
                    observe(OnDeviceSelfTest.Event.PLAYLIST_IMPORTED, it.channels.size.toLong())
                    observe(OnDeviceSelfTest.Event.PLAYLIST_IMPORT_MILLIS,
                        SystemClock.elapsedRealtime() - startedAtMs)
                    scheduleSelfTests()
                }.onFailure {
                    observe(OnDeviceSelfTest.Event.PLAYLIST_IMPORT_FAILED)
                    observe(OnDeviceSelfTest.Event.PLAYLIST_IMPORT_MILLIS,
                        SystemClock.elapsedRealtime() - startedAtMs)
                    qaPlaylistFailure = it.javaClass.simpleName
                    showStatus("Playlist import failed: ${it.javaClass.simpleName}")
                }
            }
        }
    }

    private fun loadGuide() = importGuide(guideUrl.text.toString().trim(), true)

    private fun importGuide(url: String, saveOnSuccess: Boolean) {
        if (!isHttpUrl(url)) { showStatus("Enter a valid HTTP or HTTPS XMLTV URL"); return }
        val epoch = guideEpoch.incrementAndGet()
        val startedAtMs = SystemClock.elapsedRealtime()
        showStatus("Importing guide…")
        worker.execute {
            val result = runCatching {
                downloader.open(url, 64L * 1024 * 1024).use {
                    // Retain descriptions within the parser's existing bounded cap so the focused
                    // programme's detail surfaces can display them. No larger retention window.
                    GuideParser.parse(it)
                }.also { parsed ->
                    require(parsed.programs.isNotEmpty()) { "Guide contains no programmes" }
                    parsed.prepareIndex()
                }
            }
            val saved = SourceRecoveryPolicy.mayCommit(
                result.isSuccess, epoch, guideEpoch.get(),
            ) &&
                (!saveOnSuccess || runCatching {
                    secureSources.save("guide", url)
                }.getOrDefault(false))
            runOnUiThread {
                if (epoch != guideEpoch.get() || isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess {
                    guide = it
                    applyPendingFocusAnchor()
                    setSourcesVisible(false)
                    syncGuideClock()
                    val warnings = it.warnings + if (saved) emptyList() else listOf("URL not saved securely")
                    showStatus("Loaded ${it.programs.size} programs across ${it.channelNames.size} guide channels" +
                        if (warnings.isEmpty()) "" else "; WARNING: " + warnings.joinToString("; "))
                    renderChannels()
                    evaluateSeriesRules(it)
                    observe(OnDeviceSelfTest.Event.GUIDE_IMPORTED, it.programs.size.toLong())
                    observe(OnDeviceSelfTest.Event.GUIDE_IMPORT_MILLIS,
                        SystemClock.elapsedRealtime() - startedAtMs)
                    scheduleSelfTests()
                }.onFailure {
                    observe(OnDeviceSelfTest.Event.GUIDE_IMPORT_FAILED)
                    observe(OnDeviceSelfTest.Event.GUIDE_IMPORT_MILLIS,
                        SystemClock.elapsedRealtime() - startedAtMs)
                    qaGuideFailure = it.javaClass.simpleName
                    showStatus("Guide import failed: ${it.javaClass.simpleName}")
                }
            }
        }
    }

    /** Long press on a channel row adds or removes a favorite. The guide and playback are unchanged. */
    private fun toggleFavorite(channel: Channel) {
        favorites = FavoriteChannels.toggle(favorites, channel.storageKey)
        val saved = favoriteStore.save(favorites)
        val added = channel.storageKey in favorites
        showStatus(
            (if (added) "Added " else "Removed ") + channel.name +
                (if (added) " to favorites" else " from favorites") +
                (if (saved) "" else "; not saved"),
        )
        renderChannels()
    }

    /** Channels with the user's guide mappings applied. Rebuilt only when the playlist or the mappings change. */
    private fun effectiveChannels(): List<Channel> {
        if (mappedSource !== channels || mappedFor !== guideMappings) {
            mappedChannels = GuideDoctor.applyMappings(channels, guideMappings)
            mappedSource = channels
            mappedFor = guideMappings
        }
        return mappedChannels
    }

    /** Guide Doctor, step 1: the channels that have no schedule. Choosing one opens its guide suggestions. */
    private fun openGuideDoctor() {
        val loadedGuide = guide
        if (loadedGuide == null) {
            showStatus("Load an XMLTV guide first. Guide Doctor compares channels with the guide.")
            return
        }
        val nowSeconds = System.currentTimeMillis() / 1000
        val diagnosis = GuideDoctor.diagnose(channels, guideMappings, loadedGuide, nowSeconds)
        val timezoneWarning = GuideDoctor.timezoneWarning(diagnosis)
        val missing = GuideDoctor.channelsWithoutSchedule(effectiveChannels(), loadedGuide)
        if (missing.isEmpty()) {
            // Nothing to repair, but the diagnosis can still carry a timezone warning (and the shareable summary):
            // show it instead of silently doing nothing. With neither, keep the plain all-scheduled message.
            val extras = listOfNotNull(
                timezoneWarning?.let { "Guide: $it" },
                if (diagnosis.staleChannels > 0) {
                    "${diagnosis.staleChannels} scheduled channels whose programmes have all ended"
                } else null,
            )
            if (extras.isEmpty()) {
                showStatus("Every channel already has a schedule.")
                return
            }
            AlertDialog.Builder(this)
                .setTitle("Guide Doctor")
                .setMessage(extras.joinToString("\n"))
                .setNegativeButton("Close", null)
                .setNeutralButton("Share summary") { _, _ ->
                    shareGuideDoctorSummary(diagnosis, loadedGuide, nowSeconds)
                }
                .show()
            return
        }
        val shown = missing.take(guideDoctorListLimit)
        val title = if (missing.size > shown.size) {
            "Channels without a schedule (${missing.size}; first ${shown.size})"
        } else {
            "Channels without a schedule (${missing.size})"
        }
        val reasons = guideDoctorReasons(diagnosis, loadedGuide, nowSeconds)
        AlertDialog.Builder(this)
            .setTitle(if (reasons.isEmpty()) title else "$title\n$reasons")
            .setItems(shown.map { it.name }.toTypedArray()) { _, which -> openGuideSuggestions(shown[which]) }
            .setNegativeButton("Close", null)
            .setNeutralButton("Share summary") { _, _ ->
                shareGuideDoctorSummary(diagnosis, loadedGuide, nowSeconds)
            }
            .show()
    }

    /** Hands the credential-safe Guide Doctor summary to the system share sheet. The app sends nothing itself. */
    private fun shareGuideDoctorSummary(
        diagnosis: GuideDoctor.Diagnosis,
        loadedGuide: GuideSnapshot,
        nowSeconds: Long,
    ) {
        shareText(
            GuideDoctor.summaryText(diagnosis, loadedGuide.warnings, nowSeconds),
            "Share Guide Doctor summary",
        )
    }

    /** Hands text to the system share sheet. The user picks the destination; the app sends nothing. */
    private fun shareText(text: String, chooserTitle: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, chooserTitle))
    }

    /**
     * Explains the Guide Doctor count: why channels have no schedule, which saved mappings cannot help, whether the
     * scheduled channels have run out, the assumed timezone when the guide's timestamps lacked offsets, and any other
     * warnings the loaded guide reports about itself.
     */
    private fun guideDoctorReasons(diagnosis: GuideDoctor.Diagnosis, guide: GuideSnapshot, nowSeconds: Long): String {
        val endedAt = diagnosis.guideEndsAtEpochSeconds?.takeIf { it <= nowSeconds }
        val endedText = endedAt?.let {
            DateTimeFormatter.ofPattern("d MMM h:mm a").format(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()))
        }
        val reasons = listOfNotNull(
            "${diagnosis.noGuideId} without a guide ID".takeIf { diagnosis.noGuideId > 0 },
            "${diagnosis.guideIdNotDeclared} whose guide ID is not in the guide"
                .takeIf { diagnosis.guideIdNotDeclared > 0 },
            "${diagnosis.noProgrammes} whose guide channel has no programmes"
                .takeIf { diagnosis.noProgrammes > 0 },
            "${diagnosis.mappingsForMissingChannels} saved mappings for channels not in this playlist"
                .takeIf { diagnosis.mappingsForMissingChannels > 0 },
            "${diagnosis.mappingsToUnscheduled} saved mappings whose guide channel has no schedule"
                .takeIf { diagnosis.mappingsToUnscheduled > 0 },
            "${diagnosis.staleChannels} scheduled channels whose programmes have all ended"
                .takeIf { diagnosis.staleChannels > 0 },
            endedText?.let { "The guide ended at $it. Load a newer guide." },
        )
        // The timezone warning leads the guide's own warnings; drop the matching raw line below so it is not shown twice.
        val timezoneText = GuideDoctor.timezoneWarning(diagnosis)
        val otherWarnings = guide.warnings.filter { it != timezoneText }.map { "Guide: $it" }
        return (reasons + listOfNotNull(timezoneText?.let { "Guide: $it" }) + otherWarnings).joinToString("\n")
    }

    /** Guide Doctor, step 2: guide channels that have a schedule and match the name, or removal of a saved mapping. */
    private fun openGuideSuggestions(channel: Channel) {
        val loadedGuide = guide ?: return
        val suggestions = GuideDoctor.suggestions(
            channel, loadedGuide.channelNames, loadedGuide::hasSchedule, limit = 8,
        )
        val hasSaved = guideMappings.containsKey(channel.storageKey)
        if (suggestions.isEmpty() && !hasSaved) {
            showStatus("No guide channel with a schedule matches ${channel.name}.")
            return
        }
        val removeLabel = if (hasSaved) listOf("Remove the saved guide mapping") else emptyList<String>()
        val labels = suggestions.map { it.displayName } + removeLabel
        AlertDialog.Builder(this)
            .setTitle("Guide for ${channel.name}")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < suggestions.size) {
                    setGuideMapping(channel, suggestions[which].guideId)
                } else {
                    clearGuideMapping(channel)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setGuideMapping(channel: Channel, guideId: String) {
        guideMappings = guideMappings + (channel.storageKey to guideId)
        val saved = guideMappingStore.save(guideMappings)
        showStatus("Mapped ${channel.name} to its guide channel" + (if (saved) "" else "; not saved"))
        renderChannels()
    }

    private fun clearGuideMapping(channel: Channel) {
        guideMappings = guideMappings - channel.storageKey
        val saved = guideMappingStore.save(guideMappings)
        showStatus("Removed the saved guide mapping for ${channel.name}" + (if (saved) "" else "; not saved"))
        renderChannels()
    }

    /** Resolve the saved anchor only when its channel and guide data are available. */
    private fun applyPendingFocusAnchor() {
        val anchor = pendingFocusAnchor ?: return
        val channel = channels.firstOrNull { it.id == anchor.channelId } ?: return
        focusedChannel = channel
        val currentGuide = guide ?: return
        focusedProgram = currentGuide.programs.firstOrNull {
            it.channelId == channel.guideId && it.startEpochSeconds == anchor.programStartSeconds
        }
        pendingFocusAnchor = null
    }

    private fun renderChannels() {
        if (!::channelAdapter.isInitialized || !::search.isInitialized) return
        val query = search.text.toString().trim()
        val hide = hideNoGuide.isChecked
        val favoritesOnlyNow = favoritesOnly.isChecked
        val source = effectiveChannels()
        if (filteredSource !== source || filteredGuide !== guide ||
            filteredQuery != query || filteredHideNoGuide != hide ||
            filteredFavorites !== favorites || filteredFavoritesOnly != favoritesOnlyNow
        ) {
            filteredChannels = FavoriteChannels.filter(
                ChannelVisibility.filter(source, guide, query, hide),
                favorites,
                favoritesOnlyNow,
            )
            filteredSource = source
            filteredGuide = guide
            filteredQuery = query
            filteredHideNoGuide = hide
            filteredFavorites = favorites
            filteredFavoritesOnly = favoritesOnlyNow
        }
        val now = System.currentTimeMillis() / 1000
        if (guideWindowStart == 0L) {
            guideWindowStart = now - (now % guideStepSeconds)
        }
        updateTimeRail()
        channelAdapter.update(
            filteredChannels,
            guide,
            guideWindowStart,
            guideWindowStart + guideWindowSeconds,
            now,
            favorites,
        )
    }

    private fun shiftGuideWindow(deltaSeconds: Long) {
        guideWindowStart += deltaSeconds
        renderChannels()
    }

    private fun updateTimeRail() {
        if (!::timeRail.isInitialized || guideWindowStart == 0L) return
        val zone = ZoneId.systemDefault()
        val labels = (0..6).joinToString("     ") { halfHour ->
            timeFormatter.format(Instant.ofEpochSecond(guideWindowStart + halfHour * guideStepSeconds).atZone(zone))
        }
        timeRail.text = labels
    }

    private fun play(channel: Channel) {
        // A restricted group waits for the PIN; the channel that is playing keeps playing until it is accepted.
        if (ParentalPolicy.requiresPinForChannel(
                channel.name,
                channel.group,
                parentalStore.restrictedGroups(),
                parentalStore.restrictedChannels(),
                parentalUnlocked,
            )
        ) {
            requireParentalPin { play(channel) }
            return
        }
        if (multiviewUi.isEnabled) {
            playMultiview(channel)
            return
        }
        stopTimeshift(restoreLive = false)
        val headers = mutableMapOf<String, String>()
        channel.userAgent?.let { headers["User-Agent"] = it }
        channel.referer?.let { if (isHttpUrl(it)) headers["Referer"] = it }

        // Replacing the MediaItem on the same player avoids repeated decoder allocation.
        // A different provider header set requires a new data-source factory/player.
        val reusable = player?.takeIf {
            PlayerReusePolicy.canReuse(playerHeaders, headers, playingRecording = playingRecordingId != null)
        }
        val target = if (reusable != null) {
            reusable
        } else {
            releasePlayer()
            val evidence = FirstResponseRecorder()
            playbackEvidence = evidence
            val http = DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(12_000)
                .setReadTimeoutMs(15_000)
                .setAllowCrossProtocolRedirects(false)
                .setDefaultRequestProperties(headers)
            val sourceFactory = DefaultMediaSourceFactory(
                DefaultDataSource.Factory(applicationContext, http).setTransferListener(evidence),
            )
            val created = ExoPlayer.Builder(applicationContext)
                .setMediaSourceFactory(sourceFactory)
                .build()
                .apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                }
            player = created
            playerHeaders = headers.toMap()
            playerView.player = created
            created.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (player === created) {
                        updateKeepScreenOn(isPlaying)
                        if (isPlaying) observe(OnDeviceSelfTest.Event.PLAYBACK_STARTED)
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (player === created) {
                        clearPlaybackTimeout()
                        observe(OnDeviceSelfTest.Event.PLAYBACK_ERROR, error.errorCode.toLong())
                        showStatus(playbackFailureMessage(error, playbackEvidence))
                        streamReport = StreamDoctor.report(error.errorCode, evidenceOf(error, playbackEvidence))
                    }
                }
                override fun onRenderedFirstFrame() {
                    if (player === created) observe(OnDeviceSelfTest.Event.PLAYBACK_FIRST_FRAME)
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player !== created) return
                    when (playbackState) {
                        Player.STATE_READY -> {
                            clearPlaybackTimeout()
                            observe(OnDeviceSelfTest.Event.PLAYBACK_READY)
                            showStatus("Playing: " + (activeChannelName ?: "channel"))
                        }
                        // A one-shot timeout also covers rebuffering *after* playback started.
                        Player.STATE_BUFFERING -> if (created.playWhenReady) armPlaybackTimeout(created)
                        Player.STATE_ENDED -> clearPlaybackTimeout()
                    }
                }
            })
            created
        }

        activeChannelName = channel.name
        observe(OnDeviceSelfTest.Event.PLAYBACK_REQUESTED)
        playbackEvidence?.reset()
        target.setMediaItem(mediaItemFor(channel))
        armPlaybackTimeout(target)
        target.prepare()
        target.playWhenReady = true
        showStatus("Connecting: ${channel.name}")
    }

    private fun mediaItemFor(channel: Channel): MediaItem {
        val builder = MediaItem.Builder().setUri(channel.streamUrl)
        val path = channel.streamUrl.substringBefore('?').lowercase()
        if (path.endsWith(".m3u8")) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        if (path.endsWith(".mpd")) builder.setMimeType(MimeTypes.APPLICATION_MPD)
        return builder.build()
    }

    /** Explicit user opt-in. Enabling releases the Classic Cable player so only two tiles can decode. */
    private fun toggleMultiview() {
        if (multiviewUi.isEnabled) {
            disableMultiview()
            showStatus("Multiview off · Classic Cable")
        } else {
            releasePlayer()
            multiviewUi.enable()
            playerView.visibility = android.view.View.GONE
            tileRow.visibility = android.view.View.VISIBLE
            showStatus("Multiview on · select a channel, then focus a tile for sound")
        }
        multiviewButton.text = if (multiviewUi.isEnabled) "Multiview: on" else "Multiview: off"
        updateTileFocusIndicators()
    }

    /** Returns to the unchanged Classic Cable path and releases every tile decoder. */
    private fun disableMultiview() {
        tileController.stop()
        multiviewUi.disable()
        pendingTileChannel = null
        tileRow.visibility = android.view.View.GONE
        playerView.visibility = android.view.View.VISIBLE
        multiviewButton.text = "Multiview: off"
        updateTileFocusIndicators()
    }

    /** Lifecycle teardown: release every tile while keeping the user's opt-in choice for this session. */
    private fun stopMultiviewPlayers() {
        if (!::tileViews.isInitialized) return
        tileController.stop()
        multiviewUi.clearSlots()
        pendingTileChannel = null
        updateTileFocusIndicators()
    }

    /**
     * Builds one tile player. The slot is claimed before allocation and always released from
     * [SlotBoundTilePlayer.release], including when construction or volume setting fails, so a rapid
     * switch can never strand a decoder or a physical view.
     */
    private fun createTilePlayer(tileId: String): MultiviewPlayer {
        val channel = pendingTileChannel ?: error("Tile player requested without a channel")
        val slot = multiviewUi.acquireSlot(tileId)
        return try {
            val headers = mutableMapOf<String, String>()
            channel.userAgent?.let { headers["User-Agent"] = it }
            channel.referer?.let { if (isHttpUrl(it)) headers["Referer"] = it }
            val http = DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(12_000)
                .setReadTimeoutMs(15_000)
                .setAllowCrossProtocolRedirects(false)
                .setDefaultRequestProperties(headers)
            val player = ExoPlayer.Builder(applicationContext)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(DefaultDataSource.Factory(applicationContext, http)),
                )
                .build()
                .apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                    setMediaItem(mediaItemFor(channel))
                    prepare()
                    playWhenReady = true
                }
            SlotBoundTilePlayer(tileId, ExoPlayerMultiviewPlayer(player, tileViews[slot]))
        } catch (failure: Throwable) {
            multiviewUi.releaseSlot(tileId)
            throw failure
        }
    }

    /** Frees the physical view slot exactly once, even if the platform release itself throws. */
    private inner class SlotBoundTilePlayer(
        private val tileId: String,
        private val delegate: MultiviewPlayer,
    ) : MultiviewPlayer {
        override fun setVolume(volume: Float) = delegate.setVolume(volume)

        override fun release() {
            try {
                delegate.release()
            } finally {
                multiviewUi.releaseSlot(tileId)
            }
        }
    }

    /** Strict two-decoder selection: a third channel is refused instead of replacing a live tile. */
    private fun playMultiview(channel: Channel) {
        stopTimeshift(restoreLive = false)
        val tileId = MultiviewUiPolicy.tileIdFor(channel.storageKey)
        pendingTileChannel = channel
        try {
            val attempt = tileController.openWithinCapacity(tileId)
            when (attempt.result) {
                OpenResult.PRIMARY_OPENED, OpenResult.SECONDARY_OPENED, OpenResult.SECONDARY_REPLACED ->
                    showStatus(
                        "Tile: ${channel.name}" +
                            if (tileController.isMuted(tileId)) " · muted" else " · audible",
                    )
                OpenResult.ALREADY_OPEN -> showStatus("${channel.name} is already on a tile")
                OpenResult.INVALID_ID -> showStatus("Channel cannot be shown as a tile")
                OpenResult.CAPACITY_REFUSED -> showStatus("Two tiles are open · focus a tile to switch sound")
                OpenResult.CREATE_FAILED -> showStatus("Could not open video tile · sound unchanged")
            }
        } catch (failure: Throwable) {
            showStatus("Could not open video tile")
        } finally {
            pendingTileChannel = null
        }
        updateTileFocusIndicators()
    }

    /** D-pad OK / touch on a tile moves the single audible source to that tile. */
    private fun onTileClicked(slot: Int) {
        if (!multiviewUi.isEnabled) return
        val tileId = multiviewUi.tileAt(slot) ?: return
        when (tileController.focus(tileId)) {
            FocusResult.FOCUSED -> showStatus("Sound switched to the focused tile")
            FocusResult.ALREADY_AUDIBLE -> showStatus("This tile already has the sound")
            FocusResult.NOT_OPEN, FocusResult.INVALID_ID -> Unit
            FocusResult.RELEASED_ON_FAILURE -> showStatus("Audio switch failed · both tiles released")
        }
        updateTileFocusIndicators()
    }

    /** Accessibility labels and dimming identify the audible tile without exposing any URL. */
    private fun updateTileFocusIndicators() {
        if (!::tileViews.isInitialized) return
        val audible = tileController.audibleTileId
        tileViews.forEachIndexed { index, view ->
            val tileId = multiviewUi.tileAt(index)
            view.alpha = when {
                tileId == null -> 0.5f
                tileId == audible -> 1f
                else -> 0.85f
            }
            view.contentDescription = when {
                tileId == null -> "Video tile ${index + 1}, empty"
                tileId == audible -> "Video tile ${index + 1}, audible"
                else -> "Video tile ${index + 1}, muted, select for sound"
            }
        }
    }

    private fun recordFocusedProgram() {
        val channel = focusedChannel
        val program = focusedProgram
        if (channel == null || program == null) {
            showStatus("Focus a guide program first")
            return
        }
        val now = System.currentTimeMillis() / 1000
        if (now >= program.endEpochSeconds) {
            showStatus("That program has already ended")
            return
        }
        if (now < program.startEpochSeconds) {
            scheduleProgram(channel, program)
            return
        }
        val recordingId = channel.id.take(40)
            .replace(Regex("[^A-Za-z0-9._-]"), "_") +
            "-" + now + "-" + java.lang.Long.toUnsignedString(System.nanoTime(), 36)
        val intent = Intent(this, DvrRecordingService::class.java).apply {
            action = DvrRecordingService.ACTION_START
            putExtra(DvrRecordingService.EXTRA_ID, recordingId)
            putExtra(DvrRecordingService.EXTRA_TITLE, program.title)
            putExtra(DvrRecordingService.EXTRA_CHANNEL_ID, channel.id)
            putExtra(DvrRecordingService.EXTRA_URL, channel.streamUrl)
            channel.userAgent?.let { putExtra(DvrRecordingService.EXTRA_USER_AGENT, it) }
            channel.referer?.let { putExtra(DvrRecordingService.EXTRA_REFERER, it) }
            putExtra(DvrRecordingService.EXTRA_END_EPOCH_SECONDS, program.endEpochSeconds)
        }
        startRecordingWithNotificationPermission(intent)
        showStatus("Recording: " + program.title)
    }

    /** POST_NOTIFICATIONS gates the foreground recording notification on Android 13+. */
    private fun startRecordingWithNotificationPermission(intent: Intent) {
        if (postNotificationsGranted()) {
            startForegroundService(intent)
            return
        }
        pendingRecordingStart = intent
        requestPostNotificationsOnce()
    }

    private fun postNotificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** One prompt per process. A denial never crashes and never re-prompts. */
    private fun requestPostNotificationsOnce() {
        if (postNotificationsRequested) {
            showStatus("Enable notifications to see recording status")
            return
        }
        postNotificationsRequested = true
        requestPermissions(
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            postNotificationsRequestCode,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != postNotificationsRequestCode) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            pendingRecordingStart?.let { startForegroundService(it) }
        } else {
            showStatus("Notifications are off; enable them to see recording status")
        }
        pendingRecordingStart = null
    }


    /** What one scheduling request came to. Decided on the worker thread, reported on the UI thread. */
    private sealed class Reservation {
        class Scheduled(val mode: RecordingScheduler.Mode) : Reservation()
        class Conflict(val title: String) : Reservation()
        object AlreadyScheduled : Reservation()
        object NotReserved : Reservation()
        object SourceNotSaved : Reservation()
        class Failed(val reason: String) : Reservation()
    }

    /** At most this many programmes are reserved for one guide load, so a broad series cannot stall the worker. */
    private val maxSeriesReservations = 500

    private fun scheduleProgram(channel: Channel, program: GuideProgram) {
        worker.execute {
            val outcome = reserveRecording(channel, program)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showStatus(statusFor(outcome, program.title))
            }
        }
    }

    /** The status line for one reservation. */
    private fun statusFor(outcome: Reservation, title: String): String = when (outcome) {
        is Reservation.Conflict -> "Recording conflict with: " + outcome.title
        Reservation.AlreadyScheduled -> "Recording already scheduled"
        Reservation.NotReserved -> "Could not reserve DVR schedule"
        Reservation.SourceNotSaved -> "Could not securely save the recording source"
        is Reservation.Scheduled -> title + " · " + (
            if (outcome.mode == RecordingScheduler.Mode.EXACT) "scheduled"
            else "saved; enable Exact DVR timing before it can be armed")
        is Reservation.Failed -> "Could not schedule recording: " + outcome.reason
    }

    /**
     * Reserves one scheduled recording and arms it. Runs on the worker thread and shows nothing itself, so a manual
     * request and a series rule take exactly the same steps.
     */
    private fun reserveRecording(
        channel: Channel,
        program: GuideProgram,
        seriesRuleId: String? = null,
    ): Reservation {
        val safeChannel = channel.id.take(40).replace(Regex("[^A-Za-z0-9._-]"), "_")
        val id = "$safeChannel-${program.startEpochSeconds}"
        val sourceKey = "scheduled_recording.$id"
        val overlap = RecordingScheduleStore(this).use {
            it.findOverlap(id, program.startEpochSeconds, program.endEpochSeconds)
        }
        if (overlap != null) return Reservation.Conflict(overlap.title)
        val entry = RecordingScheduleEntry(
            id = id,
            title = program.title,
            channelId = channel.id,
            secureSourceKey = sourceKey,
            startEpochSeconds = program.startEpochSeconds,
            endEpochSeconds = program.endEpochSeconds,
            // A process death here must never rearm an unencrypted source.
            state = "PREPARING",
            exactAlarm = false,
            lastError = null,
            seriesRuleId = seriesRuleId,
        )
        val reservation = runCatching {
            RecordingScheduleStore(this).use { it.insertIfAbsent(entry) }
        }
        if (!reservation.getOrDefault(false)) {
            return if (reservation.isFailure) Reservation.NotReserved else Reservation.AlreadyScheduled
        }

        // Only the owner of the new row may write the deterministic source
        // key. A second scheduling request cannot overwrite its credentials.
        val saved = runCatching {
            ScheduledRecordingSecrets.save(
                secureSources, sourceKey,
                ScheduledRecordingSource(
                    channel.streamUrl, channel.userAgent, channel.referer,
                ),
            )
        }.getOrDefault(false)
        if (!saved) {
            runCatching {
                RecordingScheduleStore(this).use {
                    it.markFailed(id, "Unable to securely save recording source")
                }
                ScheduledRecordingSecrets.delete(secureSources, sourceKey)
            }
            return Reservation.SourceNotSaved
        }

        val result = runCatching {
            check(RecordingScheduleStore(this).use {
                it.markScheduledIfPreparing(id)
            }) { "DVR schedule reservation no longer available" }
            RecordingScheduler.schedule(this, entry.copy(state = "SCHEDULED"))
        }
        if (result.isFailure) {
            runCatching {
                RecordingScheduleStore(this).use {
                    it.markFailed(id,
                        result.exceptionOrNull()?.javaClass?.simpleName ?: "Schedule failure",
                    )
                }
                ScheduledRecordingSecrets.delete(secureSources, sourceKey)
            }
        }
        return result.fold(
            onSuccess = { Reservation.Scheduled(it) },
            onFailure = { Reservation.Failed(it.javaClass.simpleName) },
        )
    }

    /** Adds or removes the series rule for the focused programme's title on its guide channel. */
    private fun toggleSeriesRule() {
        val program = focusedProgram
        if (program == null) {
            showStatus("Focus a guide program first")
            return
        }
        val rule = SeriesRules.ruleFor(program.title, program.channelId)
        if (rule == null) {
            showStatus("This program has no title to match a series on")
            return
        }
        val snapshot = guide
        worker.execute {
            var added = false
            val message = runCatching {
                SeriesRuleStore(this).use { store ->
                    if (store.contains(rule)) {
                        val outcome = cancelSeriesRuleWithSchedules(
                            rule,
                            object : SeriesRuleRemovalSink {
                                override fun remove(rule: SeriesRule) = store.remove(rule)
                            },
                            object : SeriesScheduleCancellationSink {
                                override fun derivedFor(ruleId: String) =
                                    RecordingScheduleStore(this@MainActivity).use { it.derivedFor(ruleId) }

                                override fun cancel(id: String, secureSourceKey: String) {
                                    RecordingScheduler.cancel(this@MainActivity, id)
                                    RecordingScheduleStore(this@MainActivity).use { it.delete(id) }
                                    ScheduledRecordingSecrets.delete(secureSources, secureSourceKey)
                                }
                            },
                        )
                        "Series removed: " + program.title +
                            (if (outcome.schedulesCancelled == 0) "" else " (${outcome.schedulesCancelled} recordings cancelled)")
                    } else {
                        added = store.add(rule, System.currentTimeMillis() / 1000)
                        if (added) "Series added: " + program.title
                        else "Series list is full or could not be saved"
                    }
                }
            }.getOrDefault("Could not save the series rule")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showStatus(message)
                if (added) evaluateSeriesRules(snapshot)
            }
        }
    }

    /**
     * Schedules every programme in [snapshot] that a series rule names, on the worker thread. Each one goes through the
     * same reservation as a manual request, so repeats and conflicts are handled the same way. A programme whose guide
     * channel is not mapped to a playlist channel is skipped. Call from the UI thread.
     */
    private fun evaluateSeriesRules(snapshot: GuideSnapshot?) {
        if (snapshot == null) return
        val channelByGuide = HashMap<String, Channel>()
        for (channel in effectiveChannels()) {
            val guideId = channel.guideId ?: continue
            channelByGuide.putIfAbsent(guideId, channel)
        }
        worker.execute {
            val rules = runCatching { SeriesRuleStore(this).use { it.all() } }.getOrDefault(emptyList())
            if (rules.isEmpty()) return@execute
            val planned = SeriesRules.plan(rules, snapshot.programs, System.currentTimeMillis() / 1000)
                .take(maxSeriesReservations)
            var scheduled = 0
            var skipped = 0
            var failed = 0
            for (program in planned) {
                val channel = channelByGuide[program.channelId]
                if (channel == null) {
                    skipped++
                    continue
                }
                val ruleId = rules.firstOrNull { SeriesRules.matches(it, program) }?.id
                when (reserveRecording(channel, program, ruleId)) {
                    is Reservation.Scheduled -> scheduled++
                    is Reservation.Conflict, Reservation.AlreadyScheduled -> skipped++
                    else -> failed++
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showStatus("Series: $scheduled scheduled, $skipped already scheduled, in conflict or unmapped" +
                    (if (failed == 0) "" else ", $failed failed"))
            }
        }
    }


    private fun cancelFocusedSchedule() {
        val channel = focusedChannel
        val program = focusedProgram
        val now = System.currentTimeMillis() / 1000
        if (channel == null || program == null || program.startEpochSeconds <= now) {
            showStatus("Focus a future scheduled program first")
            return
        }
        val safeChannel = channel.id.take(40).replace(Regex("[^A-Za-z0-9._-]"), "_")
        val id = "$safeChannel-${program.startEpochSeconds}"
        val sourceKey = "scheduled_recording.$id"
        worker.execute {
            val existing = RecordingScheduleStore(this).use { it.get(id) }
            if (existing == null || existing.state != "SCHEDULED") {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) showStatus("No scheduled recording found for that program")
                }
                return@execute
            }
            RecordingScheduler.cancel(this, id)
            RecordingScheduleStore(this).use { it.delete(id) }
            ScheduledRecordingSecrets.delete(secureSources, sourceKey)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) showStatus("Scheduled recording cancelled: " + program.title)
            }
        }
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            showStatus("Exact DVR timing is already supported on this Android version")
            return
        }
        val alarmManager = getSystemService(AlarmManager::class.java)
        if (alarmManager.canScheduleExactAlarms()) {
            showStatus("Exact DVR timing is enabled")
            return
        }
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:$packageName"),
                ),
            )
        }.onFailure {
            showStatus("Open Android Alarms & reminders settings for TunerOS")
        }
    }

    private fun stopRecording() {
        startService(Intent(this, DvrRecordingService::class.java).apply {
            action = DvrRecordingService.ACTION_STOP
        })
        showStatus("Stopping recording…")
    }

    private fun toggleRecordings() {
        if (showingRecordings) {
            showingRecordings = false
            focusedRecording = null
            channelList.adapter = channelAdapter
            syncGuideClock()
            timeRail.visibility = android.view.View.VISIBLE
            renderChannels()
            showStatus("Guide")
            return
        }
        showingRecordings = true
        focusedRecording = null
        channelList.adapter = recordingAdapter
        syncGuideClock()
        timeRail.visibility = android.view.View.GONE
        showStatus("Loading recordings…")
        refreshRecordingLibrary()
    }

    private fun refreshRecordingLibrary(statusOverride: String? = null) {
        worker.execute {
            val items = RecordingCatalog(this).use { it.recent(100) }
            runOnUiThread {
                if (isFinishing || isDestroyed || !showingRecordings) return@runOnUiThread
                recordingAdapter.update(items)
                if (focusedRecording != null && items.none { it.id == focusedRecording?.id }) {
                    focusedRecording = null
                }
                showStatus(
                    statusOverride
                        ?: if (items.isEmpty()) "No recordings yet" else "Recordings: " + items.size,
                )
            }
        }
    }

    private fun toggleFocusedRecordingProtection() {
        if (!showingRecordings) {
            showStatus("Open Recordings and focus an item first")
            return
        }
        val entry = focusedRecording ?: run {
            showStatus("Focus a recording first")
            return
        }
        if (entry.state == "RECORDING") {
            showStatus("Stop the active recording before changing protection")
            return
        }
        val protect = !entry.isProtected
        worker.execute {
            val updated = RecordingCatalog(this).use { it.setProtected(entry.id, protect) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (updated == 1) {
                    focusedRecording = entry.copy(isProtected = protect)
                    refreshRecordingLibrary(
                        entry.title + if (protect) " · Protected" else " · Protection removed",
                    )
                } else {
                    showStatus("Recording protection update failed")
                }
            }
        }
    }

    private fun deleteFocusedRecording() {
        if (!showingRecordings) {
            showStatus("Open Recordings and focus an item first")
            return
        }
        val entry = focusedRecording ?: run {
            showStatus("Focus a recording first")
            return
        }
        if (entry.state == "RECORDING") {
            showStatus("Stop the active recording before deleting it")
            return
        }
        if (entry.isProtected) {
            showStatus("Remove protection before deleting: " + entry.title)
            return
        }

        if (playingRecordingId == entry.id) releasePlayer()
        worker.execute {
            val result = RecordingLocationAccess.delete(this, entry.storageLocation)
            val mediaRemoved = result == RecordingLocationAccess.DeleteResult.DELETED ||
                result == RecordingLocationAccess.DeleteResult.MISSING
            val rowDeleted = if (mediaRemoved) {
                RecordingCatalog(this).use { it.delete(entry.id) == 1 }
            } else {
                false
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    mediaRemoved && rowDeleted -> {
                        focusedRecording = null
                        refreshRecordingLibrary("Deleted recording: " + entry.title)
                    }
                    result == RecordingLocationAccess.DeleteResult.INVALID ->
                        showStatus("Refusing to delete a recording outside approved TunerOS storage")
                    else ->
                        showStatus("Could not delete recording: " + entry.title)
                }
            }
        }
    }

    /** The dialog the app most recently showed for a PIN or a group, so the device checks can answer it. */
    private var activeDialog: AlertDialog? = null
    @Volatile private var uiChecksRunning = false
    private val uiCheckPrefs = "tuneros-ui-checks-parental"
    private val uiCheckReport = "tuneros-ui-report.txt"
    private val pinSavedStatus = "Parental PIN saved: restricted groups need it"

    /**
     * Debug builds only. Drives the parental PIN dialogs and the playback gate on this device: sets a PIN, restricts a group,
     * then plays an unrestricted and a restricted test clip. The PIN and groups use a scratch store and the channels are test
     * clips, so your PIN, groups, favorites, playlist and recordings are not read or changed. Playback stops when the checks
     * end. Results go to the status line and to tuneros-ui-report.txt.
     */
    private fun runDeviceUiChecks() {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0 || uiChecksRunning) return
        uiChecksRunning = true
        showStatus("Device checks are running. Playback stops when they finish.")
        Thread({ deviceUiChecksBody() }, "tuneros-device-checks").start()
    }

    private fun deviceUiChecksBody() {
        val lines = mutableListOf<String>()
        fun record(check: String, passed: Boolean, detail: String) {
            lines += (if (passed) "PASS" else "FAIL") + "\t" + check + "\t" + detail
        }
        val news = uiCheckChannel("News Two", "News")
        val adult = uiCheckChannel("Adult One", "Adult")
        val newsThree = uiCheckChannel("News Three", "News")
        var savedUnlocked = false
        try {
            onUi {
                savedUnlocked = parentalUnlocked
                applicationContext.getSharedPreferences(uiCheckPrefs, MODE_PRIVATE).edit().clear().commit()
                parentalStoreOverride = ParentalControlsStore(this, uiCheckPrefs)
                parentalUnlocked = false
            }

            onUi { openParentalPin() }
            record("ui-pin-dialog-opens", waitForScreen(15_000) { showingDialogWith("Save") }, "the set-PIN dialog opens")
            onUi {
                typeIntoActiveDialog("1234")
                confirmActiveDialog()
            }
            val pinStored = waitForScreen(30_000) { parentalStoreOverride?.hasPin() == true }
            val pinStatus = onUiText { currentStatusText() }
            record("ui-pin-saved", pinStored, "a 4-digit PIN is saved from the dialog (status shown: $pinStatus)")

            onUi { restrictGroupPrompt(restricted = true) }
            record("ui-restrict-dialog-opens", waitForScreen(15_000) { showingDialogWith("Save") }, "the restrict-group dialog opens")
            onUi {
                typeIntoActiveDialog("Adult")
                confirmActiveDialog()
            }
            val groupStored = waitForScreen(30_000) {
                parentalStoreOverride?.restrictedGroups()?.contains("adult") == true
            }
            val groupStatus = onUiText { currentStatusText() }
            record("ui-group-restricted", groupStored, "the Adult group is restricted from the dialog (status shown: $groupStatus)")

            onUi {
                parentalUnlocked = false
                play(news)
            }
            val newsPlays = waitForScreen(60_000) { currentStatusText() == "Playing: News Two" }
            val newsPrompted = onUiBool { showingDialogWith("Unlock") }
            record("ui-unrestricted-plays", newsPlays && !newsPrompted, "an unrestricted channel plays without asking for the PIN")

            onUi { play(adult) }
            record("ui-restricted-asks-for-pin", waitForScreen(20_000) { showingDialogWith("Unlock") }, "a channel in the restricted group asks for the PIN")
            onUi {
                typeIntoActiveDialog("0000")
                confirmActiveDialog()
            }
            val refused = waitForScreen(20_000) { currentStatusText() == "Wrong PIN: 4 tries left" }
            val playedWrong = onUiBool { currentStatusText() == "Playing: Adult One" }
            record("ui-wrong-pin-refused", refused && !playedWrong, "a wrong PIN shows the tries left and the channel does not play")

            onUi { play(adult) }
            val askedAgain = waitForScreen(20_000) { showingDialogWith("Unlock") }
            onUi {
                typeIntoActiveDialog("1234")
                confirmActiveDialog()
            }
            val plays = waitForScreen(60_000) { currentStatusText() == "Playing: Adult One" }
            record("ui-right-pin-plays", askedAgain && plays, "the right PIN starts the restricted channel")
            onUi {
                parentalUnlocked = true
                restrictChannelPrompt(restricted = true)
            }
            val channelDialog = waitForScreen(15_000) { showingDialogWith("Save") }
            onUi {
                typeIntoActiveDialog("News Three")
                confirmActiveDialog()
            }
            val channelStored = waitForScreen(15_000) { currentStatusText() == "Channel restricted" }
            record("ui-channel-restricted", channelDialog && channelStored, "a single channel is restricted from the app's dialog")
            onUi {
                parentalUnlocked = false
                play(newsThree)
            }
            val channelAsks = waitForScreen(20_000) { showingDialogWith("Unlock") }
            record("ui-restricted-channel-asks-for-pin", channelAsks, "a restricted channel asks for the PIN although its group is not restricted")
            onUi { activeDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.performClick() }
            waitForScreen(15_000) { activeDialog?.isShowing != true }
            // The parental checks leave a test clip playing, and the player's own controls then hold focus.
            // Stop playback so the focus checks start from the app's button row.
            onUi { releasePlayer() }
            Thread.sleep(500)
            DeviceFocusChecks(this, screenDriver()) { check, passed, detail -> record(check, passed, detail) }.run()
            runRestoreDialogCheck { check, passed, detail -> record(check, passed, detail) }
            runChannelRowRingCheck { check, passed, detail -> record(check, passed, detail) }
            GuideFocusChecks(this, screenDriver(), guideFocusDriver()) { check, passed, detail -> record(check, passed, detail) }.run()
        } catch (error: Exception) {
            record("ui-checks-error", false, error.javaClass.simpleName)
        } finally {
            onUi {
                releasePlayer()
                activeDialog?.dismiss()
                parentalStoreOverride = null
                parentalUnlocked = savedUnlocked
            }
            applicationContext.deleteSharedPreferences(uiCheckPrefs)
            val failed = lines.count { it.startsWith("FAIL") }
            File(filesDir, uiCheckReport).writeText(lines.joinToString("\n", postfix = "\n"))
            onUi { showStatus("Device checks: ${lines.size - failed} PASS, $failed FAIL. Report: $uiCheckReport") }
            uiChecksRunning = false
        }
    }

    /** Screen access for the focus checks: every call reaches the UI thread, or runs there. */
    private fun screenDriver(): ScreenDriver = object : ScreenDriver {
        override fun onUi(block: () -> Unit) = this@MainActivity.onUi(block)
        override fun onUiBool(block: () -> Boolean): Boolean = this@MainActivity.onUiBool(block)
        override fun waitForScreen(timeoutMillis: Long, condition: () -> Boolean): Boolean =
            this@MainActivity.waitForScreen(timeoutMillis, condition)
        override fun activeDialog(): AlertDialog? = this@MainActivity.activeDialog
        override fun parentalSessionUnlocked(): Boolean = this@MainActivity.onUiBool { parentalUnlocked }
        override fun setParentalSessionUnlocked(unlocked: Boolean) = this@MainActivity.onUi { parentalUnlocked = unlocked }
    }

    /** Guide access for the guide focus checks: the app's own guide list and adapter. Every call runs on the UI thread. */
    private fun guideFocusDriver(): GuideFocusDriver = object : GuideFocusDriver {
        override fun guideList(): ListView = channelList

        override fun showGuideRows(
            rows: List<Channel>,
            snapshot: GuideSnapshot,
            fromEpochSeconds: Long,
            toEpochSeconds: Long,
            nowEpochSeconds: Long,
        ) {
            channelAdapter.update(rows, snapshot, fromEpochSeconds, toEpochSeconds, nowEpochSeconds, emptySet())
            // The first row goes to the top of the list, so it is laid out even when the list is shorter than two rows.
            channelList.setSelectionFromTop(0, 0)
        }

        override fun windowStartEpochSeconds(): Long = guideWindowStart

        override fun restoreChannelList(windowStartEpochSeconds: Long) {
            guideWindowStart = windowStartEpochSeconds
            renderChannels()
        }

        override fun windowShiftCount(): Int = guideWindowShiftCount

        override fun lastWindowShiftDirection(): Int = lastGuideWindowShift
    }

    /**
     * Debug builds only. Opens the restore confirmation with a fixture and checks that it names the counts. Then it cancels,
     * and cancelling must leave the favorites, guide mappings, series rules, restricted groups and restricted channels
     * as they were.
     */
    private fun runRestoreDialogCheck(report: (String, Boolean, String) -> Unit) {
        val fixture = BackupContents(
            favorites = setOf("ui-check-one", "ui-check-two"),
            guideMappings = mapOf("ui-check-one" to "ui-check-guide"),
            seriesRules = listOf(SeriesRule("ui check show", "ui-check-one")),
            restrictedGroups = setOf("ui-check-group"),
            restrictedChannels = setOf("ui-check-channel"),
        )
        val before = onUiText { restoreStateText() }
        onUi { confirmRestore(fixture) }
        val shown = waitForScreen(15_000) { showingDialogWith("Restore") }
        val message = onUiText { dialogMessageText() }
        val counted = listOf(
            "2 favorites", "1 guide mappings", "1 series rules", "1 restricted groups", "1 restricted channels",
        ).all { message.contains(it) }
        report("ui-restore-dialog-counts", shown && counted, "the restore dialog names the counts it would replace")
        onUi { activeDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.performClick() }
        val closed = waitForScreen(15_000) { activeDialog?.isShowing != true }
        val after = onUiText { restoreStateText() }
        report(
            "ui-restore-cancel-changes-nothing",
            closed && before == after,
            "cancelling the restore changes no favorites, mappings, series rules, restricted groups or restricted channels",
        )
    }

    /**
     * Debug builds only. Shows two channel rows, focuses the first channel cell and checks that the cell draws the focus
     * ring. The cell is made focusable by touch only for the request, because the emulator starts in touch mode.
     */
    private fun runChannelRowRingCheck(report: (String, Boolean, String) -> Unit) {
        val rows = listOf(uiCheckChannel("Ring One", "News"), uiCheckChannel("Ring Two", "News"))
        onUi {
            val now = System.currentTimeMillis() / 1000L
            channelAdapter.update(rows, null, now, now + 3_600L, now, emptySet())
        }
        val rendered = waitForScreen(15_000) { channelCell("Ring One") != null }
        onUi {
            channelCell("Ring One")?.let { cell ->
                val touchFocusable = cell.isFocusableInTouchMode
                cell.isFocusableInTouchMode = true
                cell.requestFocus()
                cell.isFocusableInTouchMode = touchFocusable
            }
        }
        val ringed = waitForScreen(10_000) { channelCellRingShown("Ring One") }
        report("focus-ring-on-channel-row", rendered && ringed, "a focused channel cell draws the focus ring")
        onUi { renderChannels() }
    }

    /** Runs on the UI thread: the guide's channel cell that shows [name], or null while it is not on screen. */
    private fun channelCell(name: String): TextView? = findFocusableTextContaining(channelList, name)

    /** Runs on the UI thread: whether that cell has focus and draws the focus ring. */
    private fun channelCellRingShown(name: String): Boolean {
        val cell = channelCell(name) ?: return false
        return cell.hasFocus() && cell.foreground?.state?.contains(android.R.attr.state_focused) == true
    }

    private fun findFocusableTextContaining(view: View, fragment: String): TextView? {
        if (view is TextView && view.isFocusable && view.text?.contains(fragment) == true) return view
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) {
                findFocusableTextContaining(view.getChildAt(index), fragment)?.let { return it }
            }
        }
        return null
    }

    /** Runs on the UI thread: the restore dialog's message text, or an empty string when it is not showing. */
    private fun dialogMessageText(): String {
        val decor = activeDialog?.window?.decorView ?: return ""
        return findTextContaining(decor, "Replace the favorites")
    }

    private fun findTextContaining(view: View, fragment: String): String {
        if (view is TextView && view.text?.contains(fragment) == true) return view.text.toString()
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findTextContaining(view.getChildAt(index), fragment)
                if (found.isNotEmpty()) return found
            }
        }
        return ""
    }

    /** Runs on the UI thread: the stored state a restore would replace, as text, to compare before and after a cancel. */
    private fun restoreStateText(): String {
        val series = SeriesRuleStore(this).use { store ->
            store.all().map { it.titleKey + "|" + (it.channelId ?: "") }.sorted().joinToString(";")
        }
        return listOf(
            favoriteStore.load().sorted().joinToString(","),
            guideMappingStore.load().toSortedMap().toString(),
            series,
            parentalStore.restrictedGroups().sorted().joinToString(","),
            parentalStore.restrictedChannels().sorted().joinToString(","),
        ).joinToString("#")
    }

    private fun uiCheckChannel(name: String, group: String): Channel = Channel(
        id = "ui-check-" + name.lowercase().replace(' ', '-'),
        name = name,
        streamUrl = "asset:///ui-test.mp4",
        group = group,
    )

    private fun currentStatusText(): String = status.text.toString()

    private fun showingDialogWith(positiveLabel: String): Boolean {
        val dialog = activeDialog ?: return false
        return dialog.isShowing && dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.text?.toString() == positiveLabel
    }

    private fun typeIntoActiveDialog(value: String) {
        val decor = activeDialog?.window?.decorView ?: return
        findEditText(decor)?.setText(value)
    }

    private fun confirmActiveDialog() {
        activeDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
    }

    private fun findEditText(view: View): EditText? {
        if (view is EditText) return view
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) {
                findEditText(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    /** Runs [block] on the UI thread and waits for it, so the test thread reads and changes the screen safely. */
    private fun onUi(block: () -> Unit) {
        val done = CountDownLatch(1)
        runOnUiThread {
            try {
                block()
            } finally {
                done.countDown()
            }
        }
        done.await(10, TimeUnit.SECONDS)
    }

    private fun onUiBool(block: () -> Boolean): Boolean {
        val done = CountDownLatch(1)
        var result = false
        runOnUiThread {
            try {
                result = block()
            } finally {
                done.countDown()
            }
        }
        done.await(10, TimeUnit.SECONDS)
        return result
    }

    /** Runs [block] on the UI thread and returns the text it produced. */
    private fun onUiText(block: () -> String): String {
        val done = CountDownLatch(1)
        var result = ""
        runOnUiThread {
            try {
                result = block()
            } finally {
                done.countDown()
            }
        }
        done.await(10, TimeUnit.SECONDS)
        return result
    }

    private fun waitForScreen(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (onUiBool(condition)) return true
            Thread.sleep(300)
        }
        return false
    }

    private fun playRecording(entry: RecordingCatalogEntry) {
        if (multiviewUi.isEnabled) {
            showStatus("Turn off Multiview to play a recording")
            return
        }
        // A recording waits for the PIN under the rule for its channel. An unknown channel waits while any group is restricted.
        val channel = channels.firstOrNull { it.id == entry.channelId }
        val restricted = parentalStore.restrictedGroups()
        val channelRestricted = channel != null && ParentalPolicy.requiresPinForChannel(
            channel.name,
            channel.group,
            restricted,
            parentalStore.restrictedChannels(),
            parentalUnlocked,
        )
        if (channelRestricted || ParentalPolicy.requiresPinForRecording(channel?.group, channel != null, restricted, parentalUnlocked)) {
            requireParentalPin { playRecording(entry) }
            return
        }
        stopTimeshift(restoreLive = false)
        if (entry.state != "COMPLETED") {
            showStatus("Only completed recordings can be played")
            return
        }
        showStatus("Opening recording: " + entry.title)
        worker.execute {
            val uri = RecordingLocationAccess.playableUri(this, entry.storageLocation)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (uri == null) {
                    showStatus("Recording is missing or access to its storage was lost")
                    return@runOnUiThread
                }
                startRecordingPlayback(entry, uri)
            }
        }
    }

    private fun startRecordingPlayback(entry: RecordingCatalogEntry, uri: Uri) {
        releasePlayer()
        val newPlayer = ExoPlayer.Builder(applicationContext).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
        }
        player = newPlayer
        playingRecordingId = entry.id
        playerView.player = newPlayer
        newPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== newPlayer) return
                updateKeepScreenOn(isPlaying)
                if (isPlaying) observe(OnDeviceSelfTest.Event.RECORDING_PLAYBACK_STARTED)
            }
            override fun onRenderedFirstFrame() {
                if (player === newPlayer) {
                    observe(OnDeviceSelfTest.Event.RECORDING_PLAYBACK_FIRST_FRAME)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (player === newPlayer) {
                    clearPlaybackTimeout()
                    observe(OnDeviceSelfTest.Event.RECORDING_PLAYBACK_ERROR, error.errorCode.toLong())
                    showStatus(playbackFailureMessage(error, null))
                }
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== newPlayer) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        clearPlaybackTimeout()
                        observe(OnDeviceSelfTest.Event.RECORDING_PLAYBACK_READY)
                        showStatus("Playing recording: " + entry.title)
                    }
                    Player.STATE_BUFFERING -> if (newPlayer.playWhenReady) armPlaybackTimeout(newPlayer)
                    Player.STATE_ENDED -> clearPlaybackTimeout()
                }
            }
        })
        observe(OnDeviceSelfTest.Event.RECORDING_PLAYBACK_REQUESTED)
        newPlayer.setMediaItem(MediaItem.fromUri(uri))
        armPlaybackTimeout(newPlayer)
        newPlayer.prepare()
        newPlayer.playWhenReady = true
    }

    private fun chooseRecordingStorage() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }
        runCatching {
            startActivityForResult(intent, recordingTreeRequestCode)
        }.onFailure {
            showStatus("This device does not provide a folder picker for external recording storage")
        }
    }

    private fun useInternalRecordingStorage() {
        if (recordingDestinations.clear()) {
            showStatus("Recording storage: TunerOS internal app storage")
        } else {
            showStatus("Could not change recording storage")
        }
    }

    /**
     * Asks where to save the backup. The file holds favorites, guide mappings, series rules, restricted groups and
     * channels, and nothing else.
     */
    private fun exportBackup() {
        runCatching {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, "tuneros-backup.txt"),
                backupExportRequestCode,
            )
        }.onFailure { showStatus("This device does not provide a file picker for the backup") }
    }

    /** Asks which backup file to restore. Nothing changes until the file has been checked and confirmed. */
    private fun restoreBackup() {
        runCatching {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"),
                backupRestoreRequestCode,
            )
        }.onFailure { showStatus("This device does not provide a file picker for the backup") }
    }

    private fun handleBackupResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            showStatus("No backup file was selected")
            return
        }
        if (requestCode == backupExportRequestCode) {
            worker.execute {
                val saved = runCatching {
                    val text = SeriesRuleStore(this).use { series ->
                        BackupRestore(favoriteStore, guideMappingStore, series, parentalStore).exportText()
                    }
                    val output = contentResolver.openOutputStream(uri) ?: error("no output stream")
                    output.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }.isSuccess
                runOnUiThread {
                    showStatus(
                        if (saved) "Backup saved: favorites, guide mappings, series rules, restricted groups and channels"
                        else "The backup could not be saved",
                    )
                }
            }
            return
        }
        worker.execute {
            val parsed = runCatching {
                val text = contentResolver.openInputStream(uri)?.use { BackupRestore.readBounded(it) }
                    ?: error("no input stream")
                TunerBackup.decode(text)
            }
            runOnUiThread {
                parsed.fold(
                    onSuccess = { contents -> confirmRestore(contents) },
                    onFailure = { error ->
                        // Refusals carry fixed messages from the format; any other failure is named by its type only.
                        val reason = if (error is IllegalArgumentException) error.message else error.javaClass.simpleName
                        showStatus("The backup was refused: $reason")
                    },
                )
            }
        }
    }

    private fun confirmRestore(contents: BackupContents) {
        activeDialog = AlertDialog.Builder(this)
            .setTitle("Restore backup?")
            .setMessage(
                "Replace the favorites, guide mappings, series rules, restricted groups and restricted channels with " +
                    "${contents.favorites.size} favorites, ${contents.guideMappings.size} guide mappings, " +
                    "${contents.seriesRules.size} series rules, ${contents.restrictedGroups.size} restricted groups " +
                    "and ${contents.restrictedChannels.size} restricted channels?",
            )
            .setPositiveButton("Restore") { _, _ ->
                worker.execute {
                    val restored = runCatching {
                        SeriesRuleStore(this).use { series ->
                            BackupRestore(favoriteStore, guideMappingStore, series, parentalStore).apply(contents)
                        }
                    }.isSuccess
                    runOnUiThread {
                        favorites = favoriteStore.load()
                        guideMappings = guideMappingStore.load()
                        renderChannels()
                        showStatus(if (restored) "Backup restored" else "The backup could not be restored")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == backupExportRequestCode || requestCode == backupRestoreRequestCode) {
            handleBackupResult(requestCode, resultCode, data)
            return
        }
        if (requestCode == recordingTreeRequestCode && (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            android.util.Log.i(
                "TunerOSRecording",
                "folder picker returned code=$resultCode hasData=${data != null} flags=${data?.flags ?: 0}",
            )
        }
        if (requestCode != recordingTreeRequestCode || resultCode != RESULT_OK) return
        val resultData = data ?: run {
            showStatus("No recording folder was selected")
            return
        }
        val treeUri = resultData.data ?: run {
            showStatus("No recording folder was selected")
            return
        }
        val grantFlags = resultData.flags and (
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        val requiredGrantFlags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (grantFlags and requiredGrantFlags != requiredGrantFlags) {
            showStatus("The selected recording folder must allow both reading and writing")
            return
        }

        val info = SafStorageInspector.inspect(this, treeUri)
        if (info == null) {
            showStatus(
                "Choose writable local shared, SD, or USB storage that reports free space",
            )
            return
        }
        if (info.availableBytes < RecordingPolicy.DEFAULT_MIN_FREE_BYTES) {
            showStatus("Selected storage does not have the required 512 MiB safety reserve")
            return
        }

        val persisted = runCatching {
            contentResolver.takePersistableUriPermission(treeUri, grantFlags)
            recordingDestinations.saveTreeUri(treeUri)
        }.getOrDefault(false)
        if (!persisted) {
            showStatus("Could not retain access to the selected recording folder")
            return
        }

        val freeGiB = info.availableBytes / (1024.0 * 1024.0 * 1024.0)
        showStatus(
            "Recording storage selected: " +
                (info.rootTitle ?: "external storage") +
                " · " + String.format("%.1f GiB free", freeGiB),
        )
    }

    private fun clearPlaybackTimeout() {
        playbackTimeout?.let { uiHandler.removeCallbacks(it) }
        playbackTimeout = null
    }

    private fun armPlaybackTimeout(target: ExoPlayer) {
        clearPlaybackTimeout()
        val timeout = Runnable {
            if (player === target && target.playbackState != Player.STATE_READY) {
                val recorded = playingRecordingId != null
                observe(
                    if (recorded) OnDeviceSelfTest.Event.RECORDING_PLAYBACK_TIMEOUT
                    else OnDeviceSelfTest.Event.PLAYBACK_TIMEOUT,
                    30_000L,
                )
                showStatus("Stream Doctor: playback not ready after 30 seconds")
            }
        }
        playbackTimeout = timeout
        uiHandler.postDelayed(timeout, 30_000L)
    }

    private fun updateKeepScreenOn(isPlaying: Boolean) {
        if (isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Starts or stops a timeshift of the live channel in the player. While it runs, the player plays the recorded window. */
    private fun toggleTimeshift() {
        if (timeshift == null) startTimeshift() else stopTimeshift(restoreLive = true)
    }

    private fun startTimeshift() {
        val livePlayer = player ?: run {
            showStatus("Play a live channel before starting a timeshift")
            return
        }
        val liveUri = livePlayer.currentMediaItem?.localConfiguration?.uri?.toString()
        if (liveUri == null || !(liveUri.startsWith("http://") || liveUri.startsWith("https://"))) {
            showStatus("Timeshift needs a live http or https channel")
            return
        }
        val headers = playerHeaders.orEmpty()
        val recorder = TimeshiftRecorder(
            directory = java.io.File(cacheDir, "timeshift"),
            maxSegments = timeshiftWindowSegments(),
            userAgent = headers["User-Agent"],
            referer = headers["Referer"],
        )
        timeshift = recorder
        timeshiftLiveUri = liveUri
        recorder.start(liveUri)
        showStatus("Timeshift starting: the picture switches to the recorded window in a few seconds")
        awaitTimeshiftStart(recorder, livePlayer, System.currentTimeMillis() + TimeshiftRecorder.STARTUP_DEADLINE_MILLIS)
    }

    /** Waits until a few segments are listed, then switches the same player to the ring's local playlist. */
    private fun awaitTimeshiftStart(recorder: TimeshiftRecorder, livePlayer: ExoPlayer, deadlineMillis: Long) {
        if (timeshift !== recorder || player !== livePlayer) return
        val state = recorder.state
        if (state is TimeshiftRecorder.State.Stopped || state is TimeshiftRecorder.State.Failed) {
            stopTimeshift(restoreLive = true)
            showStatus("Timeshift stopped: ${describeTimeshift(state)}")
            return
        }
        if (recorder.completedSegments < TimeshiftRecorder.STARTUP_SEGMENTS) {
            if (System.currentTimeMillis() > deadlineMillis) {
                stopTimeshift(restoreLive = true)
                showStatus("Timeshift did not start: no segments were recorded in time")
                return
            }
            uiHandler.postDelayed({ awaitTimeshiftStart(recorder, livePlayer, deadlineMillis) }, 500L)
            return
        }
        livePlayer.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(recorder.playlist).toString()))
        livePlayer.prepare()
        livePlayer.playWhenReady = true
        showStatus("Timeshift on: Back and Live move inside the recorded window")
    }

    /**
     * Ends the timeshift. With [restoreLive], the player first returns to the live channel, and then the recorder stops and
     * deletes its ring. Without it, the caller is about to replace the player's source and needs no restore.
     */
    private fun stopTimeshift(restoreLive: Boolean) {
        val recorder = timeshift ?: return
        val liveUri = timeshiftLiveUri
        timeshift = null
        timeshiftLiveUri = null
        val livePlayer = player
        if (restoreLive && livePlayer != null && liveUri != null && isShowingRing(livePlayer)) {
            livePlayer.setMediaItem(MediaItem.fromUri(liveUri))
            livePlayer.prepare()
            livePlayer.playWhenReady = true
        }
        recorder.stop()
    }

    private fun timeshiftBack() {
        val livePlayer = player
        if (timeshift == null || livePlayer == null || !isShowingRing(livePlayer)) {
            showStatus("Turn timeshift on first")
            return
        }
        livePlayer.seekTo(maxOf(0L, livePlayer.currentPosition - TimeshiftRecorder.BACK_MILLIS))
        showStatus("Back ${TimeshiftRecorder.BACK_MILLIS / 1000} seconds in the recorded window")
    }

    private fun timeshiftLive() {
        val livePlayer = player
        if (timeshift == null || livePlayer == null || !isShowingRing(livePlayer)) {
            showStatus("Turn timeshift on first")
            return
        }
        livePlayer.seekToDefaultPosition()
        showStatus("Live in the recorded window")
    }

    private fun isShowingRing(livePlayer: ExoPlayer?): Boolean =
        livePlayer?.currentMediaItem?.localConfiguration?.uri?.scheme == "file"

    private fun isLiveHttp(livePlayer: ExoPlayer?): Boolean {
        val scheme = livePlayer?.currentMediaItem?.localConfiguration?.uri?.scheme
        return scheme == "http" || scheme == "https"
    }

    private fun describeTimeshift(state: TimeshiftRecorder.State): String = when (state) {
        is TimeshiftRecorder.State.Stopped -> "stopped (${state.reason})"
        is TimeshiftRecorder.State.Failed -> "failed (${state.error})"
        else -> "running"
    }

    /** The window in segments. A debug extra can shorten it so a CI run fills it quickly; release builds ignore it. */
    private fun timeshiftWindowSegments(): Int {
        val requested = intent?.getIntExtra("tuneros.debug.timeshift_segments", 0) ?: 0
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return if (debuggable && requested > 0) requested.coerceIn(2, 900) else TimeshiftRecorder.DEFAULT_MAX_SEGMENTS
    }

    private fun releasePlayer() {
        stopTimeshift(restoreLive = false)
        clearPlaybackTimeout()
        updateKeepScreenOn(false)
        playerView.player = null
        player?.release()
        player = null
        playerHeaders = null
        playbackEvidence = null
        activeChannelName = null
        playingRecordingId = null
    }

    /**
     * No provider URL, response body or exception message is exposed. The detail is limited to an HTTP
     * status, a validated media type and a fixed transport label.
     */
    private fun playbackFailureMessage(error: PlaybackException, firstResponse: FirstResponseRecorder?): String {
        val diagnosis = StreamDoctor.diagnose(error.errorCode)
        val base = "Stream Doctor (${error.errorCode}): ${diagnosis.issue}. ${diagnosis.nextStep}"
        val detail = StreamDoctor.describe(evidenceOf(error, firstResponse))
        return if (detail.isEmpty()) base else "$base. Detail: $detail"
    }

    /** Opens the Stream Doctor report for the failure on the status line. The user chooses whether to share it. */
    private fun showStreamReport() {
        val report = streamReport ?: return
        AlertDialog.Builder(this)
            .setTitle("Stream Doctor report")
            .setMessage(report)
            .setPositiveButton("Close", null)
            .setNeutralButton("Share report") { _, _ -> shareText(report, "Share Stream Doctor report") }
            .show()
    }

    private fun showStatus(value: String) {
        status.text = value
        streamReport = null
    }

    /**
     * Programme-info dialog for the focused programme, on the existing dialog surface. The
     * description is bounded by [GuideProgramDetailPolicy]; nothing is persisted or logged.
     */
    private fun showFocusedProgramDetails() {
        val channel = focusedChannel
        val program = focusedProgram
        if (channel == null || program == null) {
            showStatus(channel?.name ?: "No programme focused")
            return
        }
        val zone = ZoneId.systemDefault()
        val formatter = DateTimeFormatter.ofPattern("d MMM h:mm a")
        val start = formatter.format(Instant.ofEpochSecond(program.startEpochSeconds).atZone(zone))
        val end = formatter.format(Instant.ofEpochSecond(program.endEpochSeconds).atZone(zone))
        val message = GuideProgramDetailPolicy.detailText(channel.name, program, "$start – $end")
        activeDialog = AlertDialog.Builder(this)
            .setTitle("Programme details")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun isHttpUrl(value: String): Boolean = runCatching { SourceDownloader.checkedUrl(value) }.isSuccess
    override fun onStart() {
        super.onStart()
        activityStarted = true
        syncGuideClock()
    }
    override fun onPause() {
        // Backgrounding frees the muted decoder first; onStop releases everything deterministically.
        if (multiviewUi.isEnabled) {
            tileController.pause()
            updateTileFocusIndicators()
        }
        super.onPause()
    }
    override fun onStop() {
        activityStarted = false
        uiHandler.removeCallbacks(clockRefresh)
        super.onStop()
        releasePlayer()
        stopMultiviewPlayers()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(
            STATE_SEARCH,
            if (::search.isInitialized) search.text.toString().take(256) else "",
        )
        outState.putLong(STATE_WINDOW, guideWindowStart)
        FocusAnchorState.save(outState, focusedChannel, focusedProgram)
        super.onSaveInstanceState(outState)
    }

    override fun onRetainNonConfigurationInstance(): Any? {
        val query = if (::search.isInitialized) search.text.toString() else ""
        if (channels.isEmpty() && guide == null && guideWindowStart == 0L && query.isEmpty()) {
            return null
        }
        return RetainedGuideState(
            channels = channels,
            guide = guide,
            guideWindowStart = guideWindowStart,
            searchQuery = query,
        )
    }

    override fun onDestroy() {
        playlistEpoch.incrementAndGet()
        guideEpoch.incrementAndGet()
        uiHandler.removeCallbacks(clockRefresh)
        uiHandler.removeCallbacks(searchRefresh)
        worker.shutdownNow()
        releasePlayer()
        stopMultiviewPlayers()
        super.onDestroy()
    }
}
