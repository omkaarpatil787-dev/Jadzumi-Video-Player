package com.jadzumi.video

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.*
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.ui.AspectRatioFrameLayout
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.Locale
import android.net.Uri

data class ChapterMarker(
    val timeMs: Long,
    val title: String,
    val fraction: Float
)

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
enum class AspectRatioMode(val id: String, val displayName: String, val resizeMode: Int, val forcedRatio: Float? = null) {
    FIT("fit", "Fit to screen (Letterbox)", AspectRatioFrameLayout.RESIZE_MODE_FIT, null),
    ZOOM("zoom", "Crop to fill (Zoom)", AspectRatioFrameLayout.RESIZE_MODE_ZOOM, null),
    FILL("fill", "Stretch to fill", AspectRatioFrameLayout.RESIZE_MODE_FILL, null),
    RATIO_16_9("16_9", "16:9 Widescreen", AspectRatioFrameLayout.RESIZE_MODE_FIT, 16f / 9f),
    RATIO_4_3("4_3", "4:3 Classic TV", AspectRatioFrameLayout.RESIZE_MODE_FIT, 4f / 3f),
    RATIO_21_9("21_9", "21:9 CinemaScope", AspectRatioFrameLayout.RESIZE_MODE_FIT, 21f / 9f)
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class PlaybackController(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("playback", 0)
    var player by mutableStateOf<ExoPlayer?>(null); private set
    private var session: MediaSession? = null
    var video by mutableStateOf<LocalVideo?>(null); private set
    var fullscreen by mutableStateOf(false)
    var inPip by mutableStateOf(false)
    var playing by mutableStateOf(false); private set
    var playRequested by mutableStateOf(false); private set
    var buffering by mutableStateOf(false); private set
    var position by mutableLongStateOf(0); private set
    var duration by mutableLongStateOf(0); private set
    var error by mutableStateOf<String?>(null); private set
    var speed by mutableFloatStateOf(1f); private set
    var aspectMode by mutableStateOf(AspectRatioMode.FIT)
    var resizeMode by mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT)
    var aspect by mutableFloatStateOf(16f / 9f); private set

    fun setAspectRatioMode(mode: AspectRatioMode) {
        aspectMode = mode
        resizeMode = mode.resizeMode
    }
    var locked by mutableStateOf(false)
    var seekable by mutableStateOf(false); private set

    var audioTracks by mutableStateOf<List<AudioTrackInfo>>(emptyList()); private set
    var subtitleTracks by mutableStateOf<List<SubtitleTrackInfo>>(emptyList()); private set
    var isHdr by mutableStateOf(false); private set
    var hdrFlavor by mutableStateOf<String?>(null); private set
    var hdrShadowBoost by mutableStateOf(prefs.getBoolean("hdr_shadow_boost", false)); private set
    var videoCodecBadge by mutableStateOf<String?>(null); private set

    var runtimeVideoDecoder by mutableStateOf<DecoderInspection?>(null); private set
    var runtimeAudioDecoder by mutableStateOf<DecoderInspection?>(null); private set
    var runtimeVideoFormat by mutableStateOf<VideoInspection?>(null); private set
    var runtimeAudioTracks by mutableStateOf<List<AudioInspection>>(emptyList()); private set
    var runtimeSubtitleTracks by mutableStateOf<List<SubtitleInspection>>(emptyList()); private set
    var runtimeAudioFormat by mutableStateOf<AudioInspection?>(null); private set

    // Chapters & External Subtitles
    var chapters by mutableStateOf<List<ChapterMarker>>(emptyList()); private set
    var externalSubtitles by mutableStateOf<List<MediaItem.SubtitleConfiguration>>(emptyList()); private set

    // Milestone 5A: Queue, Next Episode Continuity & Autoplay
    var currentQueue by mutableStateOf<List<LocalVideo>>(emptyList()); private set
    var nextEpisodeCountdown by mutableStateOf<Int?>(null); private set
    var countdownDismissedForVideo by mutableStateOf<String?>(null); private set

    val nextEpisode: LocalVideo?
        get() {
            val current = video ?: return null
            if (currentQueue.isNotEmpty()) {
                val idx = currentQueue.indexOfFirst { it.identity == current.identity }
                if (idx != -1 && idx + 1 < currentQueue.size) {
                    return currentQueue[idx + 1]
                }
            }
            return null
        }

    // Display During Playback Overlay Controls
    var showRemainingTime by mutableStateOf(prefs.getBoolean("show_remaining_time", false))
        private set
    var showPlayerClock by mutableStateOf(prefs.getBoolean("show_player_clock", true))
        private set
    var showBatteryPercentage by mutableStateOf(prefs.getBoolean("show_battery_pct", true))
        private set
    var displayDuringPlaybackOpacity by mutableFloatStateOf(
        prefs.getFloat("display_playback_opacity", 0.85f).coerceIn(0.2f, 1.0f)
    )
        private set
    var displayDuringPlaybackStyle by mutableStateOf(
        prefs.getString("display_playback_style", "glass") ?: "glass"
    )
        private set
    var displayDuringPlaybackPosition by mutableStateOf(
        prefs.getString("display_playback_position", "top_right") ?: "top_right"
    )
        private set

    val displayDuringPlaybackSummary: String
        get() {
            val list = mutableListOf<String>()
            if (showRemainingTime) list.add("Remaining Time")
            if (showPlayerClock) list.add("Clock")
            if (showBatteryPercentage) list.add("Battery Percentage")
            val styleName = when (displayDuringPlaybackStyle) {
                "text" -> "Pure Text"
                "hairline" -> "Hairline"
                else -> "Frosted Glass"
            }
            val posName = when (displayDuringPlaybackPosition) {
                "top_left" -> "Top Left"
                "bottom_left" -> "Bottom Left"
                else -> "Top Right"
            }
            val itemsStr = if (list.isEmpty()) "None" else list.joinToString(", ")
            return "$itemsStr · ${(displayDuringPlaybackOpacity * 100).toInt()}% · $styleName · $posName"
        }

    fun updateDisplayDuringPlayback(
        remaining: Boolean,
        clock: Boolean,
        battery: Boolean,
        opacity: Float = displayDuringPlaybackOpacity,
        style: String = displayDuringPlaybackStyle,
        position: String = displayDuringPlaybackPosition
    ) {
        showRemainingTime = remaining
        showPlayerClock = clock
        showBatteryPercentage = battery
        displayDuringPlaybackOpacity = opacity.coerceIn(0.2f, 1.0f)
        displayDuringPlaybackStyle = style
        displayDuringPlaybackPosition = position
        prefs.edit {
            putBoolean("show_remaining_time", remaining)
            putBoolean("show_player_clock", clock)
            putBoolean("show_battery_pct", battery)
            putFloat("display_playback_opacity", displayDuringPlaybackOpacity)
            putString("display_playback_style", style)
            putString("display_playback_position", position)
        }
    }

    // Milestone 4 Privacy & Playback Settings
    var backgroundAudioEnabled by mutableStateOf(prefs.getBoolean("bg_audio", false))
    var brightnessBoost by mutableStateOf(prefs.getBoolean("brightness_boost", false))
    var rememberProgress by mutableStateOf(prefs.getBoolean("remember_progress", true))
    var saveTrackPrefs by mutableStateOf(prefs.getBoolean("save_track_prefs", true))
    var swipeGesturesEnabled by mutableStateOf(prefs.getBoolean("swipe_gestures", true))
    var seekIncrementSeconds by mutableIntStateOf(prefs.getInt("seek_seconds", 10))
    var audioDelayMs by mutableLongStateOf(prefs.getLong("audio_delay", 0L))
    var subtitleDelayMs by mutableLongStateOf(prefs.getLong("sub_delay", 0L))
    var nightModeVoiceBoost by mutableStateOf(prefs.getBoolean("night_mode", false))

    // HDR Profile & AMOLED Shadow Clarifier Controls
    var hdrProfileMode by mutableStateOf(
        runCatching {
            val saved = prefs.getString("hdr_profile_mode", "auto") ?: "auto"
            HdrProfileMode.entries.find { it.id == saved } ?: HdrProfileMode.AUTO
        }.getOrDefault(HdrProfileMode.AUTO)
    ); private set
    var hdrShadowClarifierLevel by mutableFloatStateOf(0f); private set // 0f = Off (Native), 0.25f = Mild (+25%), 0.50f = High (+50%)

    // GPU Video Enhancer & Color Studio
    var videoEnhancerProfile by mutableStateOf(
        ColorEnhancementProfile.fromName(prefs.getString("video_enhancer_profile", ColorEnhancementProfile.NATURAL.name))
    ); private set

    var videoEnhancerParams by mutableStateOf(
        ColorStudioParams(
            contrast = prefs.getFloat("video_enhancer_contrast", 1.0f),
            shadowLift = prefs.getFloat("video_enhancer_shadow", 0.0f),
            saturation = prefs.getFloat("video_enhancer_saturation", 1.0f),
            vibrance = prefs.getFloat("video_enhancer_vibrance", 0.0f),
            amoledDeepBlack = prefs.getBoolean("video_enhancer_amoled", false)
        )
    ); private set

    // Audio Channel Mixing (Default: Stereo for full dialogue headroom & Dolby Atmos compatibility)
    var audioChannelMode by mutableStateOf(
        AudioChannelMode.fromName(prefs.getString("audio_channel_mode", AudioChannelMode.STEREO.name))
    ); private set

    private var loudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    val spatialAudioEngine = SpatialAudioEngine(application)
    val dualSubtitleStudio = DualSubtitleStudio(application)
    val watchDb = WatchIntelligenceDatabase(application)
    val lipSyncProcessor = LipSyncAudioProcessor()
    private val channelMixingProcessor = ChannelMixingAudioProcessor()
    var externalAudioUris by mutableStateOf<List<Uri>>(emptyList()); private set
    private var preferSoftwareFallback = false
    private var currentMediaSourceFactory: DefaultMediaSourceFactory? = null

    var spatial3DMode by mutableStateOf(Spatial3DMode.fromId(prefs.getString("spatial_3d_mode", "off")))
        private set
    var isDocked by mutableStateOf(false)
        private set
    var historyVersion by mutableIntStateOf(0); private set

    private val channelId = "playback_channel"
    private val notificationId = 1001
    private val notificationManager = application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private var completed by mutableStateOf(false)
    private var suspendedPosition = 0L
    private var mediaItemAssigned = false
    private var pollCount = 0
    var matchRefreshRate by mutableStateOf(prefs.getBoolean("match_refresh_rate", false)); private set

    fun updateRefreshMatching(enabled: Boolean) {
        matchRefreshRate = enabled
        prefs.edit().putBoolean("match_refresh_rate", enabled).apply()
        player?.setVideoChangeFrameRateStrategy(if (enabled) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
    }

    var autoplayNext by mutableStateOf(prefs.getBoolean("autoplay_next", true)); private set
    var continuationPrompt by mutableStateOf<LocalVideo?>(null); private set
    var continuationMessage by mutableStateOf(""); private set
    private var nextCountdownJob: Job? = null
    private var endedHandledFor: String? = null
    var sleepPlan by mutableStateOf<SleepPlan?>(null); private set
    var sleepRemainingSeconds by mutableLongStateOf(0L); private set
    private var fadedPlayer: ExoPlayer? = null
    private var volumeBeforeFade: Float? = null
    init {
        lipSyncProcessor.setDelayMs(audioDelayMs.coerceAtLeast(0L))
        createNotificationChannel()
        viewModelScope.launch {
            while (true) {
                delay(500)
                processSleepTimer()
                player?.let { p ->
                    if (mediaItemAssigned) position = p.currentPosition.coerceAtLeast(0)
                    val currentDur = p.duration.takeIf { it > 0 } ?: video?.duration?.takeIf { it > 0 } ?: 0
                    if (currentDur > 0) {
                        if (duration != currentDur) updateChapters(currentDur)
                        duration = currentDur
                    }
                    if (++pollCount % 10 == 0) save()

                    // Smart Hybrid Binge Engine: Auto-Skip Intro & Outro / Credit Detection
                    val v = video
                    if (v != null) {
                        val isEpisode = v.episode != null || EpisodePatterns.parse(v.name) != null
                        val isAnime = (v.parentDir?.contains("anime", ignoreCase = true) == true) ||
                                      (v.folder?.contains("anime", ignoreCase = true) == true) ||
                                      v.name.contains("Anime", ignoreCase = true)
                        if (isEpisode || isAnime) {
                            val binge = BingeManager.getSettings(getApplication(), BingeManager.resolveSeriesKey(v.name))
                            if (binge.autoSkipIntro && p.isPlaying && position in 1_000L..15_000L && position < binge.introSkipSeconds * 1000L) {
                                seekTo(binge.introSkipSeconds * 1000L)
                            }
                            val remaining = currentDur - position

                            // Tier 1: Deterministic Chapter Metadata Check
                            val creditChapter = chapters.firstOrNull { ch ->
                                ch.timeMs >= currentDur * 0.85f &&
                                (ch.title.contains("credit", ignoreCase = true) ||
                                 ch.title.contains("ending", ignoreCase = true) ||
                                 ch.title.contains("outro", ignoreCase = true) ||
                                 ch.title.contains("ed", ignoreCase = true) ||
                                 ch.title.contains("staff", ignoreCase = true))
                            }

                            // Calculate smart credit window
                            val smartOutroMs: Long = when {
                                creditChapter != null -> (currentDur - creditChapter.timeMs).coerceIn(10_000L, 300_000L)
                                isAnime && currentDur > 180_000L -> 90_000L // Tier 2: Anime 90-second ED rule
                                else -> (binge.outroSkipSeconds * 1000L).coerceAtLeast((currentDur * 0.08f).toLong().coerceIn(30_000L, 90_000L)) // Tier 4: Fallback
                            }

                            if (currentDur > 120_000L && remaining in 1_000L..smartOutroMs) {
                                if (binge.autoSkipOutro && p.isPlaying && endedHandledFor != v.identity) {
                                    endedHandledFor = v.identity
                                    playNextEpisode()
                                } else if (!binge.autoSkipOutro && nextEpisode != null && nextEpisodeCountdown == null && countdownDismissedForVideo != v.identity) {
                                    startNextEpisodeCountdown(v, (remaining / 1000L).toInt().coerceIn(3, 15))
                                }
                            }
                        }
                    }


                }
            }
        }
    }

    private fun updateChapters(dur: Long) {
        if (dur <= 60_000L) {
            chapters = emptyList()
            return
        }
        val creditLeadMs = when {
            dur >= 70 * 60_000L -> 110_000L
            dur >= 35 * 60_000L -> 80_000L
            else -> 60_000L
        }.coerceAtMost(dur / 3)
        val creditPos = dur - creditLeadMs

        val list = mutableListOf<ChapterMarker>()
        val numIntervals = if (dur > 60 * 60_000L) 5 else 3
        for (i in 1..numIntervals) {
            val time = (dur * i) / (numIntervals + 1)
            if (time < creditPos - 20_000L) {
                list.add(ChapterMarker(time, "Jump point $i", time.toFloat() / dur.toFloat()))
            }
        }
        if (creditPos > 30_000L) {
            list.add(ChapterMarker(creditPos, "Estimated credits", creditPos.toFloat() / dur.toFloat()))
        }
        chapters = list
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Media Playback Controls",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows player controls on lock screen and notification shade"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val s = session ?: return
        val v = video ?: return
        val app = getApplication<Application>()

        val openIntent = PendingIntent.getActivity(
            app, 0,
            Intent(app, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(app, channelId)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(v.title)
            .setContentText("Jadzumi Cinema Player")
            .setContentIntent(openIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(s))
            .build()

        try {
            notificationManager.notify(notificationId, notification)
        } catch (_: SecurityException) { }
    }

    private fun cancelNotification() {
        notificationManager.cancel(notificationId)
    }

    private fun key(v: LocalVideo): String = MessageDigest.getInstance("SHA-256")
        .digest(v.identity.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun persistedPosition(v: LocalVideo): Long {
        if (!rememberProgress) return 0L
        val k = key(v)
        val rec = watchDb.getProgress(k)
        if (rec != null) {
            return resumePosition(rec.positionMs, v.duration, rec.isCompleted)
        }
        val legacyPos = prefs.getLong(k, 0L)
        val legacyDone = prefs.getBoolean("$k.done", false)
        if (legacyPos > 0L) {
            watchDb.saveProgress(k, legacyPos, v.duration, legacyDone)
        }
        return resumePosition(legacyPos, v.duration, legacyDone)
    }

    fun savedPosition(v: LocalVideo): Long {
        @Suppress("UNUSED_EXPRESSION")
        historyVersion
        if (!rememberProgress) return 0L
        if (video?.identity == v.identity) return resumePosition(position, duration.takeIf { it > 0 } ?: v.duration, completed)
        return persistedPosition(v)
    }

    fun setBackgroundAudio(enabled: Boolean) {
        backgroundAudioEnabled = enabled
        prefs.edit { putBoolean("bg_audio", enabled) }
    }

    fun updateRememberProgress(enabled: Boolean) {
        rememberProgress = enabled
        prefs.edit { putBoolean("remember_progress", enabled) }
    }

    fun updateSaveTrackPrefs(enabled: Boolean) {
        saveTrackPrefs = enabled
        prefs.edit { putBoolean("save_track_prefs", enabled) }
    }

    fun updateSwipeGestures(enabled: Boolean) {
        swipeGesturesEnabled = enabled
        prefs.edit { putBoolean("swipe_gestures", enabled) }
    }

    fun updateBrightnessBoost(enabled: Boolean) {
        brightnessBoost = enabled
        prefs.edit { putBoolean("brightness_boost", enabled) }
    }

    fun updateSeekSeconds(seconds: Int) {
        seekIncrementSeconds = seconds.coerceIn(5, 60)
        prefs.edit { putInt("seek_seconds", seekIncrementSeconds) }
    }

    fun updateNightMode(enabled: Boolean) {
        nightModeVoiceBoost = enabled
        prefs.edit { putBoolean("night_mode", enabled) }
        applyNightMode()
    }

    fun applyNightMode() {
        try {
            val sessionId = player?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
            if (nightModeVoiceBoost && sessionId != C.AUDIO_SESSION_ID_UNSET && sessionId != 0) {
                if (loudnessEnhancer == null) {
                    loudnessEnhancer = android.media.audiofx.LoudnessEnhancer(sessionId)
                }
                loudnessEnhancer?.setTargetGain(600)
                loudnessEnhancer?.enabled = true
            } else {
                loudnessEnhancer?.enabled = false
                loudnessEnhancer?.release()
                loudnessEnhancer = null
            }
        } catch (_: Exception) {}
    }

    fun applySpatialAudio() {
        val sessionId = player?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
        spatialAudioEngine.attach(sessionId, spatial3DMode)
    }

    fun setSpatial3D(mode: Spatial3DMode) {
        spatial3DMode = mode
        prefs.edit().putString("spatial_3d_mode", mode.id).apply()
        applySpatialAudio()
    }

    fun dock() {
        isDocked = true
    }

    fun undock() {
        isDocked = false
    }

    fun selectSecondarySubtitle(track: SubtitleTrackInfo?, uri: Uri? = null) {
        viewModelScope.launch {
            dualSubtitleStudio.loadSecondaryTrack(track, uri)
        }
    }

    fun autoSyncSubtitles(): Boolean {
        val offset = dualSubtitleStudio.calculateAcousticAutoSyncOffset(position)
        if (offset != 0L) {
            updateSubtitleDelay(offset)
            return true
        }
        return false
    }

    // --- GPU Video Enhancer & Color Studio Methods ---

    fun updateColorProfile(profile: ColorEnhancementProfile) {
        videoEnhancerProfile = profile
        if (profile != ColorEnhancementProfile.CUSTOM) {
            videoEnhancerParams = profile.params
        }
        prefs.edit()
            .putString("video_enhancer_profile", profile.name)
            .putFloat("video_enhancer_contrast", videoEnhancerParams.contrast)
            .putFloat("video_enhancer_shadow", videoEnhancerParams.shadowLift)
            .putFloat("video_enhancer_saturation", videoEnhancerParams.saturation)
            .putFloat("video_enhancer_vibrance", videoEnhancerParams.vibrance)
            .putBoolean("video_enhancer_amoled", videoEnhancerParams.amoledDeepBlack)
            .apply()
        applyVideoEffects()
    }

    fun updateColorParams(params: ColorStudioParams) {
        videoEnhancerProfile = ColorEnhancementProfile.CUSTOM
        videoEnhancerParams = params
        prefs.edit()
            .putString("video_enhancer_profile", ColorEnhancementProfile.CUSTOM.name)
            .putFloat("video_enhancer_contrast", params.contrast)
            .putFloat("video_enhancer_shadow", params.shadowLift)
            .putFloat("video_enhancer_saturation", params.saturation)
            .putFloat("video_enhancer_vibrance", params.vibrance)
            .putBoolean("video_enhancer_amoled", params.amoledDeepBlack)
            .apply()
        applyVideoEffects()
    }

    fun resetColorStudio() {
        videoEnhancerProfile = ColorEnhancementProfile.NATURAL
        videoEnhancerParams = ColorStudioParams.NEUTRAL
        prefs.edit()
            .putString("video_enhancer_profile", ColorEnhancementProfile.NATURAL.name)
            .putFloat("video_enhancer_contrast", 1.0f)
            .putFloat("video_enhancer_shadow", 0.0f)
            .putFloat("video_enhancer_saturation", 1.0f)
            .putFloat("video_enhancer_vibrance", 0.0f)
            .putBoolean("video_enhancer_amoled", false)
            .apply()
        applyVideoEffects()
    }

    fun toggleHdrShadowBoost() {
        val next = !hdrShadowBoost
        hdrShadowBoost = next
        prefs.edit().putBoolean("hdr_shadow_boost", next).apply()
        videoEnhancerParams = if (next) {
            videoEnhancerParams.copy(shadowLift = 0.50f)
        } else {
            videoEnhancerParams.copy(shadowLift = 0.0f)
        }
        applyVideoEffects()
    }

    fun applyVideoEffects() {
        val p = player ?: return
        try {
            // Rule: When HDR is active, or format is 10-bit/BT.2020, or Natural profile is chosen, or parameters are neutral,
            // strictly pass emptyList() to preserve 100% zero-copy, untouched SurfaceView playback and eliminate
            // intermediate OpenGL SDR conversion that causes shadow posterization and banding artifacts.
            val format = p.videoFormat
            val streamIsHdr = isHdr || (format != null && isHdrFormat(format))
            if (streamIsHdr || videoEnhancerProfile == ColorEnhancementProfile.NATURAL || videoEnhancerParams.isNeutral()) {
                p.setVideoEffects(emptyList())
            } else {
                p.setVideoEffects(listOf(VideoEnhancerEffect(videoEnhancerParams)))
            }
        } catch (_: Exception) {
            // Graceful fallback to default playback without throwing or disrupting audio
            p.setVideoEffects(emptyList())
        }
    }

    // --- Audio Channel Mixing & External Audio ---

    private fun hasMultichannelOutputDevice(): Boolean {
        return try {
            val am = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_HDMI ||
                    dev.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                    dev.type == AudioDeviceInfo.TYPE_HDMI_EARC ||
                    dev.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
        } catch (_: Exception) { false }
    }

    private fun configureChannelMixingMatrices(mode: AudioChannelMode) {
        val effectiveDownmixMode = if (mode == AudioChannelMode.AUTO_SAFE) {
            if (hasMultichannelOutputDevice()) AudioChannelMode.AUTO else AudioChannelMode.STEREO
        } else mode

        when (effectiveDownmixMode) {
            AudioChannelMode.AUTO, AudioChannelMode.AUTO_SAFE -> {
                // Identity passthrough: clear custom matrices so native channels flow untouched
                channelMixingProcessor.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2))
                channelMixingProcessor.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(6, 6))
                channelMixingProcessor.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(8, 8))
            }
            AudioChannelMode.STEREO -> {
                // ITU-R BS.775 5.1 (FL, FR, FC, LFE, SL, SR) -> 2.0 (L, R) with dialogue presence
                val c = 0.707f
                val s = 0.707f
                val lfe = 0.45f
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(2, 2, floatArrayOf(1f, 0f, 0f, 1f))
                )
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(
                        6, 2,
                        floatArrayOf(
                            1f, 0f,     // FL
                            0f, 1f,     // FR
                            c, c,       // FC
                            lfe, lfe,   // LFE
                            s, 0f,      // SL
                            0f, s       // SR
                        )
                    )
                )
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(
                        8, 2,
                        floatArrayOf(
                            1f, 0f,     // FL
                            0f, 1f,     // FR
                            c, c,       // FC
                            lfe, lfe,   // LFE
                            s, 0f,      // BL
                            0f, s,      // BR
                            s, 0f,      // SL
                            0f, s       // SR
                        )
                    )
                )
            }
            AudioChannelMode.REVERSED_STEREO -> {
                val c = 0.707f
                val s = 0.707f
                val lfe = 0.45f
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(2, 2, floatArrayOf(0f, 1f, 1f, 0f))
                )
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(
                        6, 2,
                        floatArrayOf(
                            0f, 1f,
                            1f, 0f,
                            c, c,
                            lfe, lfe,
                            0f, s,
                            s, 0f
                        )
                    )
                )
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(
                        8, 2,
                        floatArrayOf(
                            0f, 1f,
                            1f, 0f,
                            c, c,
                            lfe, lfe,
                            0f, s,
                            s, 0f,
                            0f, s,
                            s, 0f
                        )
                    )
                )
            }
            AudioChannelMode.MONO -> {
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(2, 1, floatArrayOf(0.5f, 0.5f))
                )
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(6, 1, floatArrayOf(0.45f, 0.45f, 0.707f, 0.25f, 0.35f, 0.35f))
                )
                channelMixingProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix(8, 1, floatArrayOf(0.40f, 0.40f, 0.707f, 0.25f, 0.30f, 0.30f, 0.30f, 0.30f))
                )
            }
        }
    }

    fun updateAudioChannelMode(mode: AudioChannelMode) {
        audioChannelMode = mode
        prefs.edit().putString("audio_channel_mode", mode.name).apply()
        applyAudioChannelMode()
    }

    fun applyAudioChannelMode() {
        configureChannelMixingMatrices(audioChannelMode)
        val p = player ?: return
        try {
            // Always allow ExoPlayer to select the best source track (e.g. 5.1/7.1 DDP) and let
            // ChannelMixingAudioProcessor handle downmixing cleanly instead of dropping tracks.
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setMaxAudioChannelCount(Int.MAX_VALUE)
                .build()
        } catch (_: Exception) {}
    }

    fun addExternalAudioTrack(uri: Uri) {
        if (externalAudioUris.contains(uri)) return
        externalAudioUris = externalAudioUris + uri
        val v = video ?: return
        val p = player ?: return
        val factory = currentMediaSourceFactory ?: return
        try {
            val savedPos = p.currentPosition.coerceAtLeast(0L)
            val wasPlaying = p.playWhenReady
            val baseItem = RexPlaybackEngine.createMediaItem(v, externalSubtitles)
            val merged = buildMergedMediaSource(factory, baseItem)
            p.setMediaSource(merged)
            p.prepare()
            if (savedPos > 0L) p.seekTo(savedPos)
            p.playWhenReady = wasPlaying
        } catch (_: Exception) {}
    }

    private fun buildMergedMediaSource(factory: DefaultMediaSourceFactory, baseItem: MediaItem): MediaSource {
        val baseSource = factory.createMediaSource(baseItem)
        if (externalAudioUris.isEmpty()) return baseSource
        val extraAudioSources = externalAudioUris.map { audioUri ->
            factory.createMediaSource(MediaItem.fromUri(audioUri))
        }
        return MergingMediaSource(baseSource, *extraAudioSources.toTypedArray())
    }

    fun inspectActiveAudioStream(): ActiveAudioStreamInfo {
        val v = video
        val container = AudioStudioHelper.detectContainer(v?.uri, v?.name)
        val audioFmt = runtimeAudioFormat
        val activeTrack = audioTracks.firstOrNull { it.isSelected }

        val codecName = when {
            activeTrack != null && activeTrack.codec.isNotBlank() -> activeTrack.codec
            audioFmt?.mime != null -> formatAudioCodec(audioFmt.mime)
            else -> "Not reported"
        }

        val channelLayout = AudioStudioHelper.formatChannelLayout(audioFmt?.channels)
        val sampleRate = AudioStudioHelper.formatSampleRate(audioFmt?.sampleRate)
        val bitDepth = AudioStudioHelper.formatBitDepth(null, audioFmt?.mime)

        val (decName, decEngine) = AudioStudioHelper.formatDecoderEngine(
            runtimeAudioDecoder?.name,
            runtimeAudioDecoder?.hardware
        )

        val outputChannels = when (audioChannelMode) {
            AudioChannelMode.STEREO -> "Stereo (2.0 downmix)"
            AudioChannelMode.REVERSED_STEREO -> "Reversed Stereo (2.0)"
            AudioChannelMode.MONO -> "Mono (1.0 downmix)"
            AudioChannelMode.AUTO_SAFE -> if (hasMultichannelOutputDevice()) "Multichannel (HDMI/USB)" else "Stereo (Auto Safe)"
            AudioChannelMode.AUTO -> if ((audioFmt?.channels ?: 2) > 2) "Multichannel (${audioFmt?.channels} ch direct)" else "Stereo (2 channels)"
        }

        val outputSampleRate = sampleRate
        val outputEncoding = "PCM 16-bit"

        val processingList = mutableListOf(audioChannelMode.title)
        if (nightModeVoiceBoost) {
            processingList.add("Night Mode (Dynamic Compression)")
        }
        if (audioDelayMs != 0L) {
            processingList.add("Lip-Sync (${audioDelayMs}ms)")
        }

        return ActiveAudioStreamInfo(
            container = container,
            sourceCodec = codecName,
            sourceChannels = channelLayout,
            sourceSampleRate = sampleRate,
            sourceBitDepth = bitDepth,
            activeDecoder = decName,
            decoderEngine = decEngine,
            playerOutputChannels = outputChannels,
            playerOutputSampleRate = outputSampleRate,
            playerOutputEncoding = outputEncoding,
            activeProcessing = processingList
        )
    }

    fun updateAudioDelay(deltaMs: Long) {
        audioDelayMs = (audioDelayMs + deltaMs).coerceIn(-500L, 500L)
        lipSyncProcessor.setDelayMs(audioDelayMs.coerceAtLeast(0L))
        prefs.edit { putLong("audio_delay", audioDelayMs) }
    }

    fun resetAudioDelay() {
        audioDelayMs = 0L
        lipSyncProcessor.setDelayMs(0L)
        prefs.edit { putLong("audio_delay", 0L) }
    }

    fun updateSubtitleDelay(deltaMs: Long) {
        subtitleDelayMs = (subtitleDelayMs + deltaMs).coerceIn(-10_000L, 10_000L)
        prefs.edit { putLong("sub_delay", subtitleDelayMs) }
        applySubtitleDelay()
    }

    fun resetSubtitleDelay() {
        subtitleDelayMs = 0L
        prefs.edit { putLong("sub_delay", 0L) }
        applySubtitleDelay()
    }

    fun applySubtitleDelay() {
        val p = player ?: return
        try {
            val method = p.javaClass.methods.firstOrNull { it.name == "setSubtitleDelayMilliseconds" }
                ?: Class.forName("io.github.anilbeesetti.nextlib.media3ext.renderer.SubtitleDelayKt")
                    .methods.firstOrNull { it.name == "setSubtitleDelayMilliseconds" }
            if (method != null) {
                if (method.parameterCount == 2) {
                    method.invoke(null, p, subtitleDelayMs)
                } else if (method.parameterCount == 1) {
                    method.invoke(p, subtitleDelayMs)
                }
            }
        } catch (_: Exception) {}
    }

    fun clearWatchHistory() {
        watchDb.clearAll()
        // Remove only hashed viewing records. Clearing history must preserve consent/settings.
        prefs.edit { prefs.all.keys.filter(::isWatchHistoryKey).forEach { remove(it) } }
        suspendedPosition = 0L
        historyVersion++
    }

    fun markEpisodeWatched(v: LocalVideo, watched: Boolean) {
        val k = key(v)
        val dur = v.duration.takeIf { it > 0 } ?: 1000L
        if (watched) {
            watchDb.saveProgress(k, dur, dur, true)
            prefs.edit {
                putLong(k, dur)
                putBoolean("$k.done", true)
            }
        } else {
            watchDb.removeRecord(k)
            prefs.edit {
                remove(k)
                remove("$k.done")
            }
        }
        historyVersion++
    }

    fun markSeasonWatched(videos: List<LocalVideo>, watched: Boolean) {
        videos.forEach { v ->
            val k = key(v)
            val dur = v.duration.takeIf { it > 0 } ?: 1000L
            if (watched) watchDb.saveProgress(k, dur, dur, true) else watchDb.removeRecord(k)
        }
        prefs.edit {
            videos.forEach { v ->
                val k = key(v)
                val dur = v.duration.takeIf { it > 0 } ?: 1000L
                if (watched) {
                    putLong(k, dur)
                    putBoolean("$k.done", true)
                } else {
                    remove(k)
                    remove("$k.done")
                }
            }
        }
        historyVersion++
    }

    fun markVideosWatched(videos: List<LocalVideo>, watched: Boolean) {
        videos.forEach { v ->
            val k = key(v)
            val dur = v.duration.takeIf { it > 0 } ?: 1000L
            if (watched) watchDb.saveProgress(k, dur, dur, true) else watchDb.removeRecord(k)
        }
        prefs.edit {
            videos.forEach { v ->
                val k = key(v)
                val dur = v.duration.takeIf { it > 0 } ?: 1000L
                if (watched) {
                    putLong(k, dur)
                    putBoolean("$k.done", true)
                } else {
                    remove(k)
                    remove("$k.done")
                }
            }
        }
        historyVersion++
    }

    fun clearProgress(videos: List<LocalVideo>) {
        videos.forEach { v -> watchDb.removeRecord(key(v)) }
        prefs.edit {
            videos.forEach { v ->
                val k = key(v)
                remove(k)
                remove("$k.done")
            }
        }
        historyVersion++
    }

    fun isWatched(v: LocalVideo): Boolean {
        @Suppress("UNUSED_EXPRESSION")
        historyVersion
        if (!rememberProgress) return false
        val k = key(v)
        val rec = watchDb.getProgress(k)
        val done = rec?.isCompleted ?: (prefs.getBoolean(k + ".done", false) || (video?.identity == v.identity && completed))
        val pos = rec?.positionMs ?: savedPosition(v)
        return watchHistoryIsComplete(pos, v.duration, done)
    }

    fun isInProgress(v: LocalVideo): Boolean = !isWatched(v) && savedPosition(v) > 0L

    fun addExternalSubtitle(uri: Uri, label: String = "External Subtitle") {
        val uriStr = (if (label != "External Subtitle") label else uri.toString()).lowercase(Locale.ROOT)
        val mimeType = when {
            uriStr.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            uriStr.endsWith(".ass") || uriStr.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        val config = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mimeType)
            .setLabel(label)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        externalSubtitles = externalSubtitles + config

        val p = player ?: return
        val v = video ?: return
        val curPos = p.currentPosition
        val isPlay = p.isPlaying
        val mediaItem = RexPlaybackEngine.createMediaItem(v, externalSubtitles)
        p.setMediaItem(mediaItem)
        p.prepare()
        if (curPos > 0) p.seekTo(curPos)
        if (isPlay) p.play()
    }

    fun dismissNextEpisodeCountdown() {
        nextCountdownJob?.cancel(); nextCountdownJob = null
        continuationPrompt = null
        nextEpisodeCountdown = null
        countdownDismissedForVideo = video?.identity
    }

    fun updateAutoplayNext(enabled: Boolean) {
        autoplayNext = enabled
        prefs.edit { putBoolean("autoplay_next", enabled) }
        if (!enabled) {
            nextCountdownJob?.cancel(); nextCountdownJob = null
            nextEpisodeCountdown = null
        }
    }

    fun stepFrameForward() {
        val p = player ?: return
        val fps = runtimeVideoFormat?.frameRate?.takeIf { it > 5.0 && it.isFinite() } ?: 24.0
        val frameMs = (1000.0 / fps).toLong().coerceIn(16L, 100L)
        if (p.isPlaying) p.pause()
        p.setSeekParameters(SeekParameters.EXACT)
        val target = (p.currentPosition + frameMs).coerceAtMost(duration)
        p.seekTo(target)
        position = target
    }

    fun stepFrameBackward() {
        val p = player ?: return
        val fps = runtimeVideoFormat?.frameRate?.takeIf { it > 5.0 && it.isFinite() } ?: 24.0
        val frameMs = (1000.0 / fps).toLong().coerceIn(16L, 100L)
        if (p.isPlaying) p.pause()
        p.setSeekParameters(SeekParameters.EXACT)
        val target = (p.currentPosition - frameMs).coerceAtLeast(0L)
        p.seekTo(target)
        position = target
    }

    fun preloadNextEpisode(candidate: LocalVideo? = nextEpisode) {
        val next = candidate ?: return
        val p = player ?: return
        if (p.mediaItemCount == 1) {
            try {
                val nextItem = androidx.media3.common.MediaItem.fromUri(next.uri)
                p.addMediaItem(nextItem)
            } catch (_: Exception) {}
        }
    }

    fun playNextEpisode() {
        val next = nextEpisode ?: return
        val current = video ?: return
        val warning = episodeContinuationWarning(current.name, next.name)
        if (warning != null) {
            nextCountdownJob?.cancel(); nextCountdownJob = null; nextEpisodeCountdown = null
            continuationMessage = warning; continuationPrompt = next
        } else confirmNextEpisode(next)
    }

    fun confirmNextEpisode(next: LocalVideo? = continuationPrompt) {
        val candidate = next ?: return
        val queue = currentQueue
        nextCountdownJob?.cancel(); nextCountdownJob = null
        continuationPrompt = null; nextEpisodeCountdown = null
        open(candidate, queue)
    }

    private fun handleEpisodeEnd(allowAuto: Boolean = true) {
        val current = video ?: return
        if (endedHandledFor == current.identity) return
        endedHandledFor = current.identity
        val plan = sleepPlan
        if (plan != null && plan.mode != SleepMode.TIMER) {
            val remaining = episodesAfterEnd(plan)
            if (remaining == 0) {
                cancelSleep(); player?.pause(); dismissNextEpisodeCountdown(); return
            }
            sleepPlan = plan.copy(episodes = remaining)
        }
        if (plan?.mode == SleepMode.TIMER && android.os.SystemClock.elapsedRealtime() >= plan.deadlineMs) {
            processSleepTimer(); return
        }
        val next = nextEpisode ?: return
        if (countdownDismissedForVideo == current.identity) return
        val warning = episodeContinuationWarning(current.name, next.name)
        if (!allowAuto || !autoplayNext || warning != null) {
            continuationMessage = warning ?: if (allowAuto) "Ready for the next episode?" else "Playback stopped near the end. Continue with the next file?"
            continuationPrompt = next
            return
        }
        nextCountdownJob?.cancel()
        nextCountdownJob = viewModelScope.launch {
            for (seconds in 12 downTo 1) {
                if (video?.identity != current.identity) return@launch
                nextEpisodeCountdown = seconds
                delay(1000)
            }
            nextEpisodeCountdown = null
            confirmNextEpisode(next)
        }
    }

    private fun seriesKey(suffix: String): String? {
        val name = video?.name ?: return null
        val series = EpisodePatterns.parse(name)?.seriesTitle ?: return null
        val token = MessageDigest.getInstance("SHA-256").digest(normalizedSeriesName(series).toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "series_${token}_$suffix"
    }

    private fun applySavedTrackLanguages(p: ExoPlayer) {
        if (!saveTrackPrefs) return
        val audio = seriesKey("audio")?.let { prefs.getString(it, null) } ?: prefs.getString("preferred_audio_lang", null)
        val subtitle = seriesKey("subtitle")?.let { prefs.getString(it, null) } ?: prefs.getString("preferred_sub_lang", null)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(preferredLanguageTag(audio))
            .setPreferredTextLanguage(preferredLanguageTag(subtitle))
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitle == "none")
            .build()
    }

    fun startSleep(minutes: Int) {
        cancelSleep()
        sleepPlan = SleepPlan(SleepMode.TIMER, sleepDeadline(android.os.SystemClock.elapsedRealtime(), minutes))
        processSleepTimer()
    }
    fun sleepAfterEpisodes(count: Int = 1) {
        require(count in 1..10)
        cancelSleep()
        if (count == 1 && player?.playbackState == Player.STATE_ENDED) {
            player?.pause(); dismissNextEpisodeCountdown(); return
        }
        sleepPlan = SleepPlan(if (count == 1) SleepMode.END_CURRENT else SleepMode.EPISODES, episodes = count)
    }
    private fun restoreSleepVolume() {
        val previous = volumeBeforeFade
        if (previous != null) fadedPlayer?.let { runCatching { it.volume = previous } }
        fadedPlayer = null; volumeBeforeFade = null
    }
    fun cancelSleep() {
        restoreSleepVolume(); sleepPlan = null; sleepRemainingSeconds = 0
    }
    private fun processSleepTimer(): Boolean {
        val plan = sleepPlan ?: return false
        if (plan.mode != SleepMode.TIMER) return false
        val remaining = (plan.deadlineMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
        sleepRemainingSeconds = (remaining + 999) / 1000
        val p = player
        if (remaining == 0L) {
            p?.pause(); cancelSleep(); dismissNextEpisodeCountdown(); return true
        }
        if (p != null && remaining < 10_000 && p.isPlaying) {
            if (fadedPlayer !== p) { restoreSleepVolume(); fadedPlayer = p; volumeBeforeFade = p.volume }
            p.volume = (volumeBeforeFade ?: 1f) * sleepFadeFactor(remaining)
        }
        return false
    }

    fun startNextEpisodeCountdown(current: LocalVideo, durationSec: Int = 10) {
        if (nextCountdownJob != null || countdownDismissedForVideo == current.identity) return
        val next = nextEpisode ?: return
        val warning = episodeContinuationWarning(current.name, next.name)
        if (warning != null) return
        preloadNextEpisode(next)
        nextCountdownJob = viewModelScope.launch {
            for (seconds in durationSec downTo 1) {
                if (video?.identity != current.identity) return@launch
                nextEpisodeCountdown = seconds
                delay(1000)
            }
            nextEpisodeCountdown = null
            if (autoplayNext) {
                confirmNextEpisode(next)
            }
        }
    }

    fun open(v: LocalVideo, queue: List<LocalVideo> = emptyList()) {
        nextCountdownJob?.cancel(); nextCountdownJob = null; continuationPrompt = null; endedHandledFor = null
        if (queue.isNotEmpty()) {
            currentQueue = queue
        } else {
            // Automatically discover sibling episodes if part of a TV series
            val app = getApplication<Application>() as? JadzumiApplication
            val allVideos = app?.library?.state?.value?.videos ?: emptyList()
            val info = EpisodePatterns.parse(v.name)
            if (info != null && allVideos.isNotEmpty()) {
                val seriesEpisodes = allVideos.mapNotNull { candidate ->
                    if (candidate.episode == null) return@mapNotNull null
                    val other = EpisodePatterns.parse(candidate.name)
                    if (other != null && normalizedSeriesName(other.seriesTitle) == normalizedSeriesName(info.seriesTitle)) {
                        candidate to other
                    } else null
                }.sortedWith(compareBy<Pair<LocalVideo, SeriesEpisodeInfo>> { if (it.second.season == 0) Int.MAX_VALUE else it.second.season }.thenBy { it.second.episode }).map { it.first }
                currentQueue = if (seriesEpisodes.isNotEmpty()) seriesEpisodes else listOf(v)
            } else if (currentQueue.none { it.identity == v.identity }) {
                currentQueue = listOf(v)
            }
        }

        nextEpisodeCountdown = null
        countdownDismissedForVideo = null
        if (video?.identity != v.identity) {
            externalSubtitles = emptyList()
            chapters = emptyList()
        }

        if (video?.identity == v.identity && player != null) {
            fullscreen = true; locked = false; inPip = false
            if (error != null) retry() else {
                val p = player ?: return
                if (p.playbackState == Player.STATE_ENDED) { completed = false; p.seekTo(0) }
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                p.play()
            }
            return
        }
        release()
        video = v; fullscreen = true; locked = false; inPip = false; error = null; completed = false; aspect = 16f / 9f; aspectMode = AspectRatioMode.FIT; resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        isHdr = when (hdrProfileMode) {
            HdrProfileMode.SDR_TONEMAPPED -> false
            HdrProfileMode.DOLBY_VISION, HdrProfileMode.HDR10_PLUS, HdrProfileMode.HDR10 -> true
            HdrProfileMode.AUTO -> v.name.let {
                it.contains("hdr10", ignoreCase = true) ||
                it.contains("dovi", ignoreCase = true) ||
                it.contains("dolby vision", ignoreCase = true) ||
                it.contains("hlg", ignoreCase = true) ||
                Regex("""\bhdr\b""", RegexOption.IGNORE_CASE).containsMatchIn(it)
            }
        }
        hdrFlavor = if (isHdr) detectHdrFlavor(null, v.name) else null
        externalAudioUris = emptyList()
        preferSoftwareFallback = false
        position = persistedPosition(v); suspendedPosition = position; duration = v.duration
        prepare(autoplay = true)
    }

    private fun inspectedVideo(format: Format): VideoInspection = VideoInspection(
        mime = format.sampleMimeType,
        width = format.width.takeIf { it > 0 }, height = format.height.takeIf { it > 0 },
        frameRate = format.frameRate.toDouble().takeIf { it.isFinite() && it > 0 },
        colorStandard = format.colorInfo?.colorSpace?.takeIf { it > 0 },
        colorTransfer = format.colorInfo?.colorTransfer?.takeIf { it > 0 },
        colorRange = format.colorInfo?.colorRange?.takeIf { it > 0 },
        bitDepth = format.colorInfo?.lumaBitdepth?.takeIf { it in 8..16 }
    )

    private fun recordDecoder(source: ExoPlayer, name: String, videoDecoder: Boolean) {
        if (player !== source) return
        val initial = DecoderInspection(name,
            if (name.startsWith("ffmpeg", ignoreCase = true)) DecoderHardware.SOFTWARE else DecoderHardware.NOT_REPORTED)
        if (videoDecoder) runtimeVideoDecoder = initial else runtimeAudioDecoder = initial
        if (initial.hardware == DecoderHardware.SOFTWARE || Build.VERSION.SDK_INT < 29) return
        viewModelScope.launch {
            val kind = withContext(Dispatchers.Default) {
                if (Build.VERSION.SDK_INT < 29) return@withContext DecoderHardware.NOT_REPORTED
                runCatching {
                    val codec = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
                        .firstOrNull { !it.isEncoder && it.name.equals(name, ignoreCase = true) }
                    when {
                        codec?.isSoftwareOnly == true -> DecoderHardware.SOFTWARE
                        codec?.isHardwareAccelerated == true -> DecoderHardware.HARDWARE
                        else -> DecoderHardware.NOT_REPORTED
                    }
                }.getOrDefault(DecoderHardware.NOT_REPORTED)
            }
            if (player !== source) return@launch
            if (videoDecoder && runtimeVideoDecoder?.name == name) runtimeVideoDecoder = DecoderInspection(name, kind)
            if (!videoDecoder && runtimeAudioDecoder?.name == name) runtimeAudioDecoder = DecoderInspection(name, kind)
        }
    }

    private fun prepare(autoplay: Boolean) {
        val v = video ?: return
        if (player != null) return
        mediaItemAssigned = false
        try {
            val streamUri = v.uri.toUri()
            val scheme = streamUri.scheme?.lowercase(Locale.US) ?: ""
            val isHttp = scheme == "http" || scheme == "https"
            val app = getApplication<Application>()
            val extractorsFactory = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setConstantBitrateSeekingAlwaysEnabled(true)
                .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)

            val okHttpClient = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(java.time.Duration.ofSeconds(15))
                .readTimeout(java.time.Duration.ofSeconds(20))
                .build()

            val httpDataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
                .setUserAgent("JadzumiPlayer/3.2.0")

            val dataSourceFactory = DefaultDataSource.Factory(app, httpDataSourceFactory)
            val source = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            currentMediaSourceFactory = source

            val cinemaLoadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
                .setBackBuffer(10_000, true)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()

            configureChannelMixingMatrices(audioChannelMode)

            val renderersFactory = object : NextRenderersFactory(app) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean
                ): AudioSink {
                    return DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(arrayOf(channelMixingProcessor, lipSyncProcessor))
                        .build()
                }
            }
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(
                    if (preferSoftwareFallback) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                )
                .setMediaCodecSelector(HdrCodecSelector.create(app, hdrProfileMode))

            val p = ExoPlayer.Builder(app, renderersFactory)
                .setMediaSourceFactory(source)
                .setLoadControl(cinemaLoadControl)
                .build()
            p.setVideoChangeFrameRateStrategy(if (matchRefreshRate) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            player = p
            p.playbackParameters = androidx.media3.common.PlaybackParameters(speed, 1.0f)
            applySubtitleDelay()
            lipSyncProcessor.setDelayMs(audioDelayMs.coerceAtLeast(0L))
            applyAudioChannelMode()
            applyVideoEffects()

            p.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                    recordDecoder(p, decoderName, true)
                }
                override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                    recordDecoder(p, decoderName, false)
                }
                override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
                    if (player === p) {
                        runtimeVideoFormat = inspectedVideo(format)
                    }
                }
                override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
                    if (player === p) {
                        runtimeAudioFormat = AudioInspection(format.sampleMimeType,
                            format.channelCount.takeIf { it > 0 }, format.sampleRate.takeIf { it > 0 }, format.language)
                    }
                }
                override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                    if (player === p && runtimeVideoDecoder?.name == decoderName) {
                        runtimeVideoDecoder = null
                    }
                }
                override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                    if (player === p && runtimeAudioDecoder?.name == decoderName) {
                        runtimeAudioDecoder = null
                    }
                }
            })

            p.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            p.setWakeMode(C.WAKE_MODE_LOCAL)

            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            p.setHandleAudioBecomingNoisy(true)

            p.addListener(object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    if (nightModeVoiceBoost) applyNightMode()
                    applySpatialAudio()
                }

                override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                    val v = video ?: return
                    val curDur = duration
                    val curPos = position
                    if (curDur > 120_000L && curPos >= curDur * 0.90f) {
                        val cueText = cueGroup.cues.joinToString(" ") { it.text?.toString().orEmpty() }.lowercase()
                        val keywords = listOf("directed by", "starring", "written by", "executive producer", "theme song", "cast", "produced by", "music by", "created by")
                        if (keywords.any { cueText.contains(it) }) {
                            if (nextEpisode != null && nextEpisodeCountdown == null && countdownDismissedForVideo != v.identity) {
                                startNextEpisodeCountdown(v, 10)
                            }
                        }
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (this@PlaybackController.player !== p) return
                    updateTracks(tracks)
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    if (this@PlaybackController.player !== player) return
                    playing = player.isPlaying
                    buffering = player.playbackState == Player.STATE_BUFFERING
                    playRequested = (player.playWhenReady &&
                        player.playbackState != Player.STATE_ENDED &&
                        player.playbackState != Player.STATE_IDLE &&
                        player.playerError == null)
                    speed = player.playbackParameters.speed
                    if (player.isPlaying) { completed = false; endedHandledFor = null }
                    seekable = player.isCurrentMediaItemSeekable || duration > 0

                    val size = player.videoSize
                    if (size.width > 0 && size.height > 0) {
                        val ratio = size.width * size.pixelWidthHeightRatio / size.height
                        if (ratio.isFinite() && ratio > 0f) aspect = ratio
                    }

                    if (events.contains(Player.EVENT_TRACKS_CHANGED)) {
                        updateTracks(player.currentTracks)
                    }

                    val format = player.videoFormat
                    if (format != null) {
                        runtimeVideoFormat = inspectedVideo(format)
                        val colorInfo = format.colorInfo
                        val formatIsHdr = isHdrFormat(format)
                        val isExplicitSdr = (colorInfo != null && colorInfo.colorTransfer == C.COLOR_TRANSFER_SDR) ||
                                (colorInfo != null && colorInfo.colorSpace == C.COLOR_SPACE_BT709 && !formatIsHdr)
                        val newHdr = if (isExplicitSdr) false else formatIsHdr
                        hdrFlavor = if (newHdr) detectHdrFlavor(format, video?.name) else null
                        if (isHdr != newHdr) {
                            isHdr = newHdr
                            applyVideoEffects()
                        }
                        videoCodecBadge = measuredVideoBadge(
                            format.sampleMimeType, format.width, format.height, isHdr
                        )
                    }

                    if (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING) {
                        error = null
                    }
                    if (player.playbackState == Player.STATE_ENDED) {
                        completed = true
                        position = 0L
                        playing = false
                        playRequested = false
                        save()
                        handleEpisodeEnd()
                    } else if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) || events.contains(Player.EVENT_POSITION_DISCONTINUITY)) {
                        save()
                    }

                    updateNotification()
                }

                override fun onPlayerError(exception: PlaybackException) {
                    if (player !== p) return
                    val curPos = p.currentPosition
                    val dur = p.duration.takeIf { it > 0 } ?: duration
                    val isNearEnd = dur > 0 && (curPos >= dur - 2500L || position >= dur - 2500L || (dur > 10000L && curPos.toFloat() / dur >= 0.98f))
                    if (isNearEnd && (
                        exception.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                        exception.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
                        exception.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                    )) {
                        completed = true
                        position = 0L
                        playing = false
                        playRequested = false
                        buffering = false
                        error = null
                        p.pause()
                        save()
                        cancelNotification()
                        handleEpisodeEnd(allowAuto = false)
                        return
                    }

                    if (exception.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        p.seekToDefaultPosition()
                        p.prepare()
                        p.play()
                        return
                    }

                    if (exception.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                        exception.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                    ) {
                        if (audioChannelMode != AudioChannelMode.STEREO) {
                            updateAudioChannelMode(AudioChannelMode.STEREO)
                            error = null
                            if (curPos > 0) p.seekTo(curPos)
                            p.prepare()
                            p.play()
                            return
                        }
                    }

                    if (exception.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        exception.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
                    ) {
                        if (!preferSoftwareFallback) {
                            preferSoftwareFallback = true
                            val resumePos = curPos.coerceAtLeast(0L)
                            release()
                            suspendedPosition = resumePos
                            prepare(autoplay = true)
                            return
                        }
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .build()
                        error = null
                        p.prepare()
                        p.play()
                        return
                    }

                    if (exception.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                        exception.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                    ) {
                        error = "Network stream connection failed. Check your internet connection or stream URL."
                        playing = false; playRequested = false; buffering = false; save()
                        cancelNotification()
                        return
                    }

                    error = "Could not play this file (${exception.errorCodeName}). Verify folder access or check if this codec requires fallback."
                    playing = false; playRequested = false; buffering = false; save()
                    cancelNotification()
                }
            })

            val mediaItem = RexPlaybackEngine.createMediaItem(v, externalSubtitles)

            applySavedTrackLanguages(p)
            p.setMediaSource(buildMergedMediaSource(source, mediaItem))
            p.prepare()
            if (nightModeVoiceBoost) applyNightMode()
            applySpatialAudio()
            if (suspendedPosition > 0 && rememberProgress) {
                p.seekTo(suspendedPosition)
            }
            mediaItemAssigned = true
            p.setPlaybackSpeed(speed)

            val rewindCmd = SessionCommand("ACTION_REWIND_10", Bundle.EMPTY)
            val forwardCmd = SessionCommand("ACTION_FORWARD_10", Bundle.EMPTY)

            val sessionCallback = object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(rewindCmd)
                        .add(forwardCmd)
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .build()
                }

                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    val delta = seekIncrementSeconds * 1000L
                    when (customCommand.customAction) {
                        "ACTION_REWIND_10" -> skip(-delta)
                        "ACTION_FORWARD_10" -> skip(delta)
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }

            val rewindButton = CommandButton.Builder()
                .setDisplayName("Back ${seekIncrementSeconds}s")
                .setIconResId(android.R.drawable.ic_media_previous)
                .setSessionCommand(rewindCmd)
                .build()

            val forwardButton = CommandButton.Builder()
                .setDisplayName("Forward ${seekIncrementSeconds}s")
                .setIconResId(android.R.drawable.ic_media_next)
                .setSessionCommand(forwardCmd)
                .build()

            session = MediaSession.Builder(app, p)
                .setCallback(sessionCallback)
                .setCustomLayout(listOf(rewindButton, forwardButton))
                .build()

            if (autoplay && !processSleepTimer()) p.play()
            updateNotification()
        } catch (_: Exception) {
            error = "Could not initialize media session or renderer."
            release()
        }
    }

    fun isHdrFormat(format: Format?): Boolean {
        if (format == null) return false
        val mime = format.sampleMimeType ?: ""
        if (mime.contains("dolby-vision", ignoreCase = true)) return true
        val codecs = format.codecs ?: ""
        if (codecs.startsWith("dvh", ignoreCase = true) ||
            codecs.startsWith("dvhe", ignoreCase = true) ||
            codecs.startsWith("dva", ignoreCase = true) ||
            codecs.startsWith("dav", ignoreCase = true)
        ) return true

        val colorInfo = format.colorInfo
        // An explicit SDR color transfer is definitively not HDR for non-DV streams
        if (colorInfo != null && colorInfo.colorTransfer == C.COLOR_TRANSFER_SDR) return false

        if (colorInfo == null) {
            val codecsLower = codecs.lowercase(Locale.US)
            val nameLower = video?.name?.lowercase(Locale.US) ?: ""
            val is10BitCodec = codecsLower.contains("hvc1.2") || codecsLower.contains("hev1.2") ||
                    codecsLower.contains("vp09.02") || codecsLower.contains("av01.0.10m")
            val hasHdrKeyword = RexPlaybackEngine.sanitizeHdrKeywordMatch(nameLower)
            return is10BitCodec && hasHdrKeyword
        }
        val transfer = colorInfo.colorTransfer
        if (transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG) return true
        if (colorInfo.colorSpace == C.COLOR_SPACE_BT2020 && transfer != C.COLOR_TRANSFER_SDR) return true
        if (colorInfo.hdrStaticInfo != null) return true
        return false
    }

    fun isHdrFormat(colorTransfer: Int): Boolean {
        return colorTransfer == C.COLOR_TRANSFER_ST2084 || colorTransfer == C.COLOR_TRANSFER_HLG
    }

    fun detectHdrFlavor(format: Format?, videoName: String?): String? {
        if (hdrProfileMode != HdrProfileMode.AUTO) {
            return when (hdrProfileMode) {
                HdrProfileMode.DOLBY_VISION -> "Dolby Vision"
                HdrProfileMode.HDR10_PLUS -> "HDR10+"
                HdrProfileMode.HDR10 -> "HDR10"
                HdrProfileMode.SDR_TONEMAPPED -> "SDR Tone-Mapped"
                HdrProfileMode.AUTO -> null
            }
        }

        val name = videoName?.lowercase(Locale.US) ?: ""
        val mime = format?.sampleMimeType ?: ""
        val codecs = format?.codecs?.lowercase(Locale.US) ?: ""

        val hasDvName = name.contains("dovi") || name.contains("dolby vision") ||
                Regex("""\b(dv|dovi)\b""", RegexOption.IGNORE_CASE).containsMatchIn(name)
        val isDv = mime.contains("dolby-vision", ignoreCase = true) ||
                codecs.startsWith("dvh") || codecs.startsWith("dvhe") || codecs.startsWith("dva") ||
                hasDvName

        val isHdr10Plus = name.contains("hdr10+") || name.contains("hdr10plus") || name.contains("hdr10_plus")

        if (isDv) {
            val app = getApplication<Application>()
            val dvSupported = HdrCodecSelector.isDolbyVisionDisplaySupported(app)
            return if (dvSupported) "Dolby Vision" else if (isHdr10Plus) "HDR10+ (DV Hybrid)" else "Dolby Vision (Auto Tonemap)"
        }

        val colorInfo = format?.colorInfo
        val transfer = colorInfo?.colorTransfer ?: -1
        val colorSpace = colorInfo?.colorSpace ?: -1

        // Strict SDR rejection: If stream declares SDR transfer or BT.709 with non-HDR transfer, it is strictly SDR!
        if (transfer == C.COLOR_TRANSFER_SDR || (colorSpace == C.COLOR_SPACE_BT709 && transfer != C.COLOR_TRANSFER_ST2084 && transfer != C.COLOR_TRANSFER_HLG)) {
            return null
        }
        if (format != null && !isHdrFormat(format)) {
            return null
        }

        if (isHdr10Plus) return "HDR10+"
        if (transfer == C.COLOR_TRANSFER_ST2084 || name.contains("hdr10") || Regex("""\bhdr10\b""", RegexOption.IGNORE_CASE).containsMatchIn(name)) return "HDR10"
        if (transfer == C.COLOR_TRANSFER_HLG || name.contains("hlg")) return "HLG"
        if (colorInfo?.colorSpace == C.COLOR_SPACE_BT2020 && transfer != C.COLOR_TRANSFER_SDR) return "HDR"
        return null
    }

    private fun updateTracks(tracks: Tracks) {
        val audioList = mutableListOf<AudioTrackInfo>()
        val subList = mutableListOf<SubtitleTrackInfo>()
        val inspectedAudio = mutableListOf<AudioInspection>()
        val inspectedSubtitles = mutableListOf<SubtitleInspection>()

        for (g in 0 until tracks.groups.size) {
            val group = tracks.groups[g]
            val type = group.type
            for (t in 0 until group.length) {
                val f = group.getTrackFormat(t)
                val lang = f.language
                val langDisplay = if (lang != null) Locale.forLanguageTag(lang).displayLanguage.ifBlank { "Unknown" } else "Unknown"
                when (type) {
                    C.TRACK_TYPE_AUDIO -> {
                        val mime = f.sampleMimeType ?: f.containerMimeType
                        inspectedAudio.add(AudioInspection(mime, f.channelCount.takeIf { it > 0 }, f.sampleRate.takeIf { it > 0 }, f.language))
                        val name = f.label ?: if (langDisplay != "Unknown") langDisplay else "Audio Track ${audioList.size + 1}"
                        audioList += AudioTrackInfo(
                            id = "$g:$t",
                            groupIndex = g,
                            trackIndex = t,
                            label = name,
                            language = langDisplay,
                            codec = formatAudioCodec(mime),
                            channels = formatChannelLayout(f.channelCount),
                            isSelected = group.isTrackSelected(t),
                            bitrate = f.bitrate,
                            sampleRate = f.sampleRate,
                            isDefault = (f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
                        )
                    }
                    C.TRACK_TYPE_TEXT -> {
                        (f.sampleMimeType ?: f.containerMimeType)?.let { inspectedSubtitles.add(SubtitleInspection(it, f.language)) }
                        val name = f.label ?: if (langDisplay != "Unknown") langDisplay else "Subtitle ${subList.size + 1}"
                        subList += SubtitleTrackInfo(
                            id = "$g:$t",
                            groupIndex = g,
                            trackIndex = t,
                            label = name,
                            language = langDisplay,
                            format = formatSubtitleFormat(f.sampleMimeType ?: f.containerMimeType),
                            isSelected = group.isTrackSelected(t)
                        )
                    }
                }
            }
        }
        audioTracks = audioList
        subtitleTracks = subList
        runtimeAudioTracks = inspectedAudio
        runtimeSubtitleTracks = inspectedSubtitles
    }

    fun selectAudioTrack(track: AudioTrackInfo) {
        val p = player ?: return
        val group = p.currentTracks.groups.getOrNull(track.groupIndex) ?: return
        if (track.trackIndex !in 0 until group.length) return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex))
            .build()
        if (saveTrackPrefs) {
            val language = preferredLanguageTag(group.getTrackFormat(track.trackIndex).language) ?: "auto"
            prefs.edit { putString("preferred_audio_lang", language); seriesKey("audio")?.let { putString(it, language) } }
        }
    }

    fun selectSubtitleTrack(track: SubtitleTrackInfo?) {
        val p = player ?: return
        if (track == null) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            if (saveTrackPrefs) prefs.edit { putString("preferred_sub_lang", "none"); seriesKey("subtitle")?.let { putString(it, "none") } }
        } else {
            val group = p.currentTracks.groups.getOrNull(track.groupIndex) ?: return
            if (track.trackIndex !in 0 until group.length) return
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex))
                .build()
            if (saveTrackPrefs) {
                val language = preferredLanguageTag(group.getTrackFormat(track.trackIndex).language) ?: "auto"
                prefs.edit { putString("preferred_sub_lang", language); seriesKey("subtitle")?.let { putString(it, language) } }
            }
        }
    }

    fun toggle() {
        if (error != null) { retry(); return }
        if (player == null) { prepare(true); return }
        val p = player ?: return
        if (p.playbackState == Player.STATE_IDLE) { p.prepare(); p.play() }
        else if (p.playbackState == Player.STATE_ENDED) { completed = false; p.seekTo(0); p.play() }
        else if (p.playWhenReady) p.pause() else p.play()
        save()
        updateNotification()
    }

    fun setHdrProfile(mode: HdrProfileMode) {
        if (hdrProfileMode == mode) return
        hdrProfileMode = mode
        prefs.edit().putString("hdr_profile_mode", mode.id).apply()
        val v = video ?: return
        val curPos = player?.currentPosition ?: position
        val wasPlaying = playing
        release()
        video = v; fullscreen = true; locked = false; error = null; completed = false; aspect = 16f / 9f; aspectMode = AspectRatioMode.FIT; resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        isHdr = when (mode) {
            HdrProfileMode.SDR_TONEMAPPED -> false
            HdrProfileMode.DOLBY_VISION, HdrProfileMode.HDR10_PLUS, HdrProfileMode.HDR10 -> true
            HdrProfileMode.AUTO -> v.name.let {
                it.contains("hdr10", ignoreCase = true) ||
                it.contains("dovi", ignoreCase = true) ||
                it.contains("dolby vision", ignoreCase = true) ||
                it.contains("hlg", ignoreCase = true) ||
                Regex("""\b(hdr|dv)\b""", RegexOption.IGNORE_CASE).containsMatchIn(it)
            }
        }
        hdrFlavor = detectHdrFlavor(null, v.name)
        position = curPos; suspendedPosition = curPos; duration = v.duration
        prepare(autoplay = wasPlaying)
        if (curPos > 0) {
            player?.seekTo(curPos)
        }
    }

    fun setHdrShadowClarifier(level: Float) {
        hdrShadowClarifierLevel = level
        if (hdrProfileMode == HdrProfileMode.SDR_TONEMAPPED) {
            updateColorParams(videoEnhancerParams.copy(shadowLift = level))
        }
    }

    fun seekTo(value: Long) {
        if (seekable) {
            nextCountdownJob?.cancel(); nextCountdownJob = null; nextEpisodeCountdown = null
            continuationPrompt = null; endedHandledFor = null
            completed = false
            player?.seekTo(boundedPosition(value, duration))
            position = boundedPosition(value, duration)
            save()
            updateNotification()
        }
    }

    fun seekToSubtitle(value: Long) {
        val p = player ?: return
        if (!seekable) return
        val previous = p.seekParameters
        p.setSeekParameters(SeekParameters.EXACT)
        seekTo(value)
        p.setSeekParameters(previous)
    }

    fun skip(delta: Long) = seekTo(seekPosition(player?.currentPosition ?: position, delta, duration))
    fun changeSpeed(value: Float) {
        if (value.isFinite()) {
            speed = value.coerceIn(0.25f, 3f)
            player?.playbackParameters = androidx.media3.common.PlaybackParameters(speed, 1.0f)
        }
    }

    fun retry() { save(); release(); error = null; prepare(true) }

    fun flushProgress() = save()

    fun refreshHistory() { historyVersion++ }

    private fun save() {
        val v = video ?: return
        if (!rememberProgress) return
        val pos = if (mediaItemAssigned) player?.currentPosition?.coerceAtLeast(0) ?: position else position
        position = pos; suspendedPosition = pos
        val k = key(v)
        watchDb.saveProgress(k, pos, v.duration, completed)
        prefs.edit { putLong(k, pos); putBoolean(k + ".done", completed) }
    }

    fun pauseForBackground() {
        if (!backgroundAudioEnabled) {
            save()
            release()
            cancelNotification()
        }
    }

    fun restoreVisible() { if (video != null && player == null && error == null) prepare(false) }
    fun close() {
        cancelSleep(); dismissNextEpisodeCountdown()
        release()
        cancelNotification()
        video = null; fullscreen = false; locked = false; error = null
        position = 0; duration = 0; completed = false
        audioTracks = emptyList(); subtitleTracks = emptyList()
        currentQueue = emptyList()
        nextEpisodeCountdown = null
        chapters = emptyList()
        externalSubtitles = emptyList()
    }

    private fun release() {
        restoreSleepVolume()
        save()
        try {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
            loudnessEnhancer = null
        } catch (_: Exception) {}
        spatialAudioEngine.release()
        viewModelScope.launch { dualSubtitleStudio.loadSecondaryTrack(null) }
        isDocked = false
        val oldPlayer = player
        player = null; mediaItemAssigned = false
        runtimeVideoDecoder = null; runtimeAudioDecoder = null
        runtimeVideoFormat = null; runtimeAudioFormat = null
        runtimeAudioTracks = emptyList(); runtimeSubtitleTracks = emptyList()
        session?.release(); session = null
        oldPlayer?.release()
        playing = false; playRequested = false; buffering = false; seekable = false
        audioTracks = emptyList(); subtitleTracks = emptyList()
    }

    override fun onCleared() {
        release()
        cancelNotification()
        super.onCleared()
    }
}
