package com.jadzumi.video

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Protocol classification for media resources handled by the playback engine.
 */
enum class StreamProtocol(val displayName: String, val isAdaptive: Boolean) {
    LOCAL_CONTENT("Local Content", false),
    LOCAL_FILE("Local File", false),
    DIRECT_HTTP("HTTP Progressive Stream", false),
    HLS("HLS Adaptive Stream", true),
    DASH("MPEG-DASH Adaptive Stream", true),
    UNKNOWN("Network Stream", false)
}

/**
 * Persisted local stream history item with zero cloud tracking.
 */
data class RecentStreamItem(
    val url: String,
    val title: String,
    val timestamp: Long,
    val protocol: StreamProtocol
)

/**
 * Jadzumi REX (Robust Execution) Playback Engine Foundation.
 *
 * Provides:
 * 1. Stream protocol and MIME type auto-detection for HTTP/HTTPS, MP4, MKV, WebM, HLS (.m3u8), and DASH (.mpd).
 * 2. Safe URI resolution across content, file, and network schemes.
 * 3. Network error recovery classification (e.g. behind live window, timeout recovery).
 * 4. True HDR vs 10-bit SDR keyword sanitization preventing false-positive tone-mapping.
 * 5. Private, on-device Direct Stream history management stored in local SharedPreferences.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object RexPlaybackEngine {

    private const val PREFS_NAME = "jadzumi_direct_stream_history"
    private const val KEY_HISTORY = "recent_streams"
    private const val MAX_HISTORY_ITEMS = 20

    /**
     * Determines the media stream protocol from the URI string.
     */
    fun detectProtocol(uriStr: String): StreamProtocol {
        val trimmed = uriStr.trim()
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return StreamProtocol.UNKNOWN
        val scheme = uri.scheme?.lowercase(Locale.US) ?: ""

        if (scheme == "content") return StreamProtocol.LOCAL_CONTENT
        if (scheme == "file") return StreamProtocol.LOCAL_FILE

        if (scheme == "http" || scheme == "https") {
            val path = uri.path?.lowercase(Locale.US) ?: ""
            val fullUrl = trimmed.lowercase(Locale.US)

            if (path.endsWith(".m3u8") || fullUrl.contains(".m3u8") || fullUrl.contains("application/x-mpegurl")) {
                return StreamProtocol.HLS
            }
            if (path.endsWith(".mpd") || fullUrl.contains(".mpd") || fullUrl.contains("application/dash+xml")) {
                return StreamProtocol.DASH
            }
            return StreamProtocol.DIRECT_HTTP
        }

        return StreamProtocol.UNKNOWN
    }

    /**
     * Maps the URI string to the canonical Media3 / ExoPlayer MIME type.
     */
    fun detectMimeType(uriStr: String): String? {
        val trimmed = uriStr.trim()
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val path = uri.path?.lowercase(Locale.US) ?: ""
        val fullUrl = trimmed.lowercase(Locale.US)

        return when {
            path.endsWith(".m3u8") || fullUrl.contains(".m3u8") || fullUrl.contains("application/x-mpegurl") ->
                MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") || fullUrl.contains(".mpd") || fullUrl.contains("application/dash+xml") ->
                MimeTypes.APPLICATION_MPD
            path.endsWith(".mp4") || path.endsWith(".m4v") || fullUrl.contains(".mp4?") ->
                MimeTypes.VIDEO_MP4
            path.endsWith(".mkv") || fullUrl.contains(".mkv?") ->
                MimeTypes.VIDEO_MATROSKA
            path.endsWith(".webm") || fullUrl.contains(".webm?") ->
                MimeTypes.VIDEO_WEBM
            path.endsWith(".ts") || fullUrl.contains(".ts?") ->
                MimeTypes.VIDEO_MP2T
            path.endsWith(".avi") ->
                MimeTypes.VIDEO_AVI
            path.endsWith(".mov") ->
                "video/quicktime"
            else -> null
        }
    }

    /**
     * Builds a configured Media3 MediaItem with detected MIME type and metadata.
     */
    fun createMediaItem(
        video: LocalVideo,
        externalSubtitles: List<MediaItem.SubtitleConfiguration> = emptyList()
    ): MediaItem {
        val detectedMime = detectMimeType(video.uri)
        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(video.title)
            .setDisplayTitle(video.title)
            .setArtist("Jadzumi Cinema Player")
            .build()

        val builder = MediaItem.Builder()
            .setUri(video.uri)
            .setMediaId(video.identity)
            .setMediaMetadata(mediaMetadata)
            .setSubtitleConfigurations(externalSubtitles)

        if (detectedMime != null) {
            builder.setMimeType(detectedMime)
        }

        return builder.build()
    }

    /**
     * Strictly verifies whether a file/stream name contains genuine HDR / Dolby Vision indicators.
     * Prevents ordinary 10-bit SDR content (e.g. 2160p remuxes, anime) from being misclassified as HDR.
     */
    fun sanitizeHdrKeywordMatch(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (lower.contains("hdr10+") || lower.contains("hdr10plus") || lower.contains("hdr10")) return true
        if (lower.contains("dovi") || lower.contains("dolby vision") || lower.contains("dolbyvision")) return true
        if (lower.contains("hlg")) return true
        val regex = Regex("""\b(hdr|dv)\b""", RegexOption.IGNORE_CASE)
        return regex.containsMatchIn(lower)
    }

    /**
     * Determines whether a playback error is recoverable via seek-to-live-edge or retry.
     */
    fun isLiveWindowError(exception: PlaybackException): Boolean {
        return exception.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
    }

    /**
     * Retrieves recent direct streams stored on-device.
     */
    fun getRecentStreams(context: Context): List<RecentStreamItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_HISTORY, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<RecentStreamItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val url = obj.getString("url")
                val title = obj.optString("title", "")
                val timestamp = obj.optLong("timestamp", 0L)
                val protocolName = obj.optString("protocol", StreamProtocol.UNKNOWN.name)
                val protocol = runCatching { StreamProtocol.valueOf(protocolName) }.getOrDefault(detectProtocol(url))
                list.add(RecentStreamItem(url, title, timestamp, protocol))
            }
            list
        }.getOrDefault(emptyList())
    }

    /**
     * Adds or updates a stream in recent history (max 20 entries, LIFO).
     */
    fun saveRecentStream(context: Context, url: String, title: String? = null) {
        if (url.isBlank()) return
        val trimmedUrl = url.trim()
        val current = getRecentStreams(context).toMutableList()
        current.removeAll { it.url.equals(trimmedUrl, ignoreCase = true) }

        val displayTitle = if (!title.isNullOrBlank()) {
            title.trim()
        } else {
            trimmedUrl.substringAfterLast('/').substringBefore('?').ifBlank { "Direct Stream" }
        }

        val item = RecentStreamItem(
            url = trimmedUrl,
            title = displayTitle,
            timestamp = System.currentTimeMillis(),
            protocol = detectProtocol(trimmedUrl)
        )
        current.add(0, item)

        val limited = if (current.size > MAX_HISTORY_ITEMS) current.take(MAX_HISTORY_ITEMS) else current
        persistStreams(context, limited)
    }

    /**
     * Removes an individual stream from local history.
     */
    fun removeRecentStream(context: Context, url: String) {
        val current = getRecentStreams(context).toMutableList()
        current.removeAll { it.url.equals(url.trim(), ignoreCase = true) }
        persistStreams(context, current)
    }

    /**
     * Completely wipes local direct stream history.
     */
    fun clearRecentStreams(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit { remove(KEY_HISTORY) }
    }

    private fun persistStreams(context: Context, list: List<RecentStreamItem>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject()
            obj.put("url", item.url)
            obj.put("title", item.title)
            obj.put("timestamp", item.timestamp)
            obj.put("protocol", item.protocol.name)
            arr.put(obj)
        }
        prefs.edit { putString(KEY_HISTORY, arr.toString()) }
    }
}
