package com.alexaplayer.data.youtube

import android.content.Context
import android.os.Build
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.alexaplayer.core.model.Song
import com.alexaplayer.core.model.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs

/** Raised when yt-dlp reports a failure; the message is already human readable. */
class YoutubeException(message: String) : Exception(message)

/** A hit from YouTube search. Streams are resolved lazily, only when someone taps a row. */
data class YoutubeTrack(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationMs: Long,
    val thumbnailUrl: String,
    val views: Long?,
)

/** Search hit list plus an optional note explaining an empty response. */
data class SearchOutcome(
    val results: List<YoutubeTrack>,
    val note: String = "",
)

/** The short lived (a few hours) audio URL handed to Media3. */
data class ResolvedStream(
    val videoId: String,
    val url: String,
    val title: String,
    val channel: String,
    val durationMs: Long,
    val thumbnailUrl: String,
    val headers: Map<String, String> = emptyMap(),
)

/** A video-only stream plus an optional separate audio track, for on-the-fly merging. */
data class ResolvedDash(
    val videoUrl: String,
    val audioUrl: String?,
    val title: String,
    val thumbnailUrl: String,
)

/** Preview metadata for a link pasted into the Downloader, fetched without downloading. */
data class FetchedMedia(
    val url: String,
    val title: String,
    val uploader: String,
    val thumbnailUrl: String,
    val durationMs: Long,
    val isVideo: Boolean,
    val heights: List<Int>,
)

/** A finished download: absolute path on disk plus what kind of file it is. */
data class DownloadResult(
    val path: String,
    val title: String,
    val ext: String,
)

/** Progress of one live download; polled from the UI thread via a coroutine. */
data class DownloadProgress(
    val status: String,
    val downloaded: Long,
    val total: Long,
    val path: String? = null,
)

/** One in-progress download tracked by the view model with a progress percent. */
data class ActiveDownload(
    val token: String,
    val kind: String,
    val title: String,
    val percent: Int,
    val done: Boolean,
    val path: String? = null,
    val failed: Boolean = false,
)

/**
 * Thin wrapper over the bundled yt-dlp. Python does the hard work (signature deciphering
 * changes every few months), Kotlin only ever sees JSON, so a yt-dlp upgrade can never
 * break a Compose signature.
 */
class YoutubeBridge(context: Context) {

    private val appContext: Context = context.applicationContext

    /**
     * The runtime has to sit on the Android platform before py objects exist; without this
     * Chaquopy throws "Cannot use Generic Platform on Android". Initialised unconditionally,
     * with explicit types (Chaquopy's generic getModule needs the target type spelled out,
     * otherwise Kotlin can't infer it inside a lazy initializer).
     */
    private val python: Python
    private val module: com.chaquo.python.PyObject

    init {
        Python.start(AndroidPlatform(appContext))
        python = Python.getInstance()
        module = python.getModule("ytmusic")
    }

    suspend fun search(query: String, limit: Int = 25): SearchOutcome =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("search", query, limit))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)

            val items = payload.optJSONArray("results") ?: return@withContext SearchOutcome(emptyList())
            val tracks = buildList {
                for (i in 0 until items.length()) {
                    val entry = items.getJSONObject(i)
                    val id = entry.optString("id")
                    if (id.isBlank()) continue
                    add(
                        YoutubeTrack(
                            videoId = id,
                            title = entry.optString("title"),
                            channel = entry.optString("channel"),
                            durationMs = entry.optLong("duration").secondsToMillis(),
                            thumbnailUrl = entry.optString("thumbnail"),
                            views = entry.optLong("view_count").takeIf { !entry.isNull("view_count") },
                        ),
                    )
                }
            }
            SearchOutcome(results = tracks, note = payload.optString("note"))
        }

    /** YouTube query autocomplete for the search field. Never throws: an empty list is fine. */
    suspend fun suggest(query: String): List<String> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext emptyList()
            val payload = runCatching { JSONObject(call("suggest", query)) }.getOrNull()
                ?: return@withContext emptyList()
            val items = payload.optJSONArray("suggestions") ?: return@withContext emptyList()
            (0 until items.length()).mapNotNull { i ->
                items.optString(i).takeIf { it.isNotBlank() }
            }
        }

    suspend fun resolve(videoId: String, maxHeight: Int): ResolvedStream =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("resolve", videoId, maxHeight))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)

            val url = payload.optString("url")
            if (url.isBlank()) throw YoutubeException("No playable audio stream")

            ResolvedStream(
                videoId = videoId,
                url = url,
                title = payload.optString("title"),
                channel = payload.optString("channel"),
                durationMs = payload.optLong("duration").secondsToMillis(),
                thumbnailUrl = payload.optString("thumbnail"),
                headers = payload.optJSONObject("headers")?.toStringMap() ?: emptyMap(),
            )
        }

    /** Re-resolve after a 403, skipping the client whose signed URL just failed. */
    suspend fun resolveRetry(videoId: String, maxHeight: Int, failedClient: String): ResolvedStream =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("resolve_retry", videoId, maxHeight, failedClient))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)

            val url = payload.optString("url")
            if (url.isBlank()) throw YoutubeException("No playable audio stream")

            ResolvedStream(
                videoId = videoId,
                url = url,
                title = payload.optString("title"),
                channel = payload.optString("channel"),
                durationMs = payload.optLong("duration").secondsToMillis(),
                thumbnailUrl = payload.optString("thumbnail"),
                headers = payload.optJSONObject("headers")?.toStringMap() ?: emptyMap(),
            )
        }

    /**
     * A video-only + audio-only pair for the full-screen player, so resolutions above the
     * 720p muxed ceiling (1080p, 1440p, 4K) can be merged and actually displayed.
     */
    suspend fun resolveVideoDash(videoId: String, maxHeight: Int): ResolvedDash =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("resolve_video_dash", videoId, maxHeight))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)
            val videoUrl = payload.optString("video_url")
            if (videoUrl.isBlank()) throw YoutubeException("No playable video stream")
            val videoHeaders = payload.optJSONObject("video_headers")?.toStringMap() ?: emptyMap()
            val audioUrl = payload.optString("audio_url").takeIf { it.isNotBlank() && it != videoUrl }
            val audioHeaders = payload.optJSONObject("audio_headers")?.toStringMap() ?: emptyMap()
            com.alexaplayer.playback.StreamHeaders.put(videoUrl, videoHeaders)
            if (audioUrl != null) com.alexaplayer.playback.StreamHeaders.put(audioUrl, audioHeaders)
            ResolvedDash(
                videoUrl = videoUrl,
                audioUrl = audioUrl,
                title = payload.optString("title"),
                thumbnailUrl = payload.optString("thumbnail"),
            )
        }

    /**
     * A playable stream pair for any pasted link (YouTube, Instagram, ...). Video-only +
     * audio-only when the site separates them, a single muxed URL otherwise.
     */
    suspend fun resolveUrl(url: String, maxHeight: Int): ResolvedDash =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("resolve_url", url, maxHeight))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)
            val videoUrl = payload.optString("video_url")
            if (videoUrl.isBlank()) throw YoutubeException("No playable stream")
            val videoHeaders = payload.optJSONObject("video_headers")?.toStringMap() ?: emptyMap()
            val audioUrl = payload.optString("audio_url").takeIf { it.isNotBlank() && it != videoUrl }
            val audioHeaders = payload.optJSONObject("audio_headers")?.toStringMap() ?: emptyMap()
            com.alexaplayer.playback.StreamHeaders.put(videoUrl, videoHeaders)
            if (audioUrl != null) com.alexaplayer.playback.StreamHeaders.put(audioUrl, audioHeaders)
            ResolvedDash(
                videoUrl = videoUrl,
                audioUrl = audioUrl,
                title = payload.optString("title"),
                thumbnailUrl = payload.optString("thumbnail"),
            )
        }

    /** Metadata only (title, thumbnail, duration, available heights) for a pasted link. */
    suspend fun fetch(url: String): FetchedMedia =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("fetch", url))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)
            val heightsJson = payload.optJSONArray("heights")
            val heights = buildList {
                if (heightsJson != null) {
                    for (i in 0 until heightsJson.length()) add(heightsJson.optInt(i))
                }
            }
            FetchedMedia(
                url = payload.optString("url"),
                title = payload.optString("title"),
                uploader = payload.optString("uploader"),
                thumbnailUrl = payload.optString("thumbnail"),
                durationMs = payload.optLong("duration").secondsToMillis(),
                isVideo = payload.optBoolean("is_video"),
                heights = heights,
            )
        }

    /** Video songs play as a muxed mp4, streamed into the full-screen player. */
    suspend fun resolveVideo(videoId: String, maxHeight: Int): ResolvedStream =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("resolve_video", videoId, maxHeight))
            val error = payload.optString("error")
            if (error.isNotEmpty()) throw YoutubeException(error)

            val url = payload.optString("url")
            if (url.isBlank()) throw YoutubeException("No playable video stream")

            ResolvedStream(
                videoId = videoId,
                url = url,
                title = payload.optString("title"),
                channel = payload.optString("channel"),
                durationMs = payload.optLong("duration").secondsToMillis(),
                thumbnailUrl = payload.optString("thumbnail"),
                headers = payload.optJSONObject("headers")?.toStringMap() ?: emptyMap(),
            )
        }

    /**
     * Downloads land in a private cache first, then await publication to public storage.
     * yt-dlp writes here because the cache needs no permission; [publishToStorage] then moves
     * the finished file to a folder the user can actually see.
     */
    private val tempDownloadDir: java.io.File
        get() = java.io.File(appContext.applicationContext.cacheDir, "downloads")

    suspend fun download(videoId: String, kind: String, token: String, maxHeight: Int): DownloadResult =
        withContext(Dispatchers.IO) {
            tempDownloadDir.mkdirs()
            val payload = JSONObject(call("download", videoId, kind, token, tempDownloadDir.absolutePath, maxHeight))
            finishDownload(payload)
        }

    /** Downloads an arbitrary pasted link (YouTube, Instagram, ...) and publishes it. */
    suspend fun downloadUrl(url: String, kind: String, token: String, maxHeight: Int): DownloadResult =
        withContext(Dispatchers.IO) {
            tempDownloadDir.mkdirs()
            val payload = JSONObject(call("download_url", url, kind, token, tempDownloadDir.absolutePath, maxHeight))
            finishDownload(payload)
        }

    /**
     * Turns a python download payload into a published file. yt-dlp hands back a separate
     * video+audio pair for anything above the muxed ceiling, so those get welded together
     * with ffmpeg before publication; everything else is already a single file.
     */
    private fun finishDownload(payload: JSONObject): DownloadResult {
        val error = payload.optString("error")
        if (error.isNotEmpty()) throw YoutubeException(error)

        val title = payload.optString("title")
        val declaredExt = payload.optString("ext")
        val file = if (payload.optBoolean("merge")) {
            val video = java.io.File(payload.optString("video_path"))
            val audio = java.io.File(payload.optString("audio_path"))
            mergeAv(video, audio, title)
        } else {
            java.io.File(payload.optString("path"))
        }
        if (!file.exists() || file.length() <= 0L) throw YoutubeException("Download produced no file")

        val ext = file.extension.ifBlank { declaredExt }
        val published = publishToStorage(file, title, ext)
        return DownloadResult(path = published.absolutePath, title = title, ext = ext)
    }

    /**
     * Remuxes a video-only file and an audio-only file into one playable file without
     * re-encoding. MP4 first (widest gallery support); Matroska as a fallback for tracks
     * MP4 refuses, e.g. Opus audio. On any failure the untouched video file is returned so
     * the download still succeeds.
     */
    private fun mergeAv(video: java.io.File, audio: java.io.File, title: String): java.io.File {
        if (!video.exists() || !audio.exists() || video.absolutePath == audio.absolutePath) return video
        val base = safeName(title).ifBlank { "video" }
        val dir = video.parentFile ?: tempDownloadDir
        val mp4 = java.io.File(dir, "$base-merged.mp4")
        if (runFfmpegMerge(video, audio, mp4)) return mp4
        val mkv = java.io.File(dir, "$base-merged.mkv")
        if (runFfmpegMerge(video, audio, mkv)) return mkv
        return video
    }

    private fun runFfmpegMerge(video: java.io.File, audio: java.io.File, out: java.io.File): Boolean =
        runCatching {
            out.delete()
            val command = "-y -i \"${video.absolutePath}\" -i \"${audio.absolutePath}\"" +
                " -map 0:v:0 -map 1:a:0 -c copy \"${out.absolutePath}\""
            val session = FFmpegKit.execute(command)
            ReturnCode.isSuccess(session.returnCode) && out.exists() && out.length() > 0L
        }.getOrDefault(false)

    /**
     * Puts a finished download where the user can find it: MediaStore Downloads on API 29+
     * (visible in Files > Downloads/AlexaPlayer), the legacy public Download folder below
     * that (permission handled by the manifest for API <= 28).
     */
    private fun publishToStorage(source: java.io.File, title: String, ext: String): java.io.File {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mime = when (ext.lowercase()) {
                "mp4", "m4v" -> "video/mp4"
                "webm" -> "video/webm"
                "mp3" -> "audio/mpeg"
                "m4a", "aac" -> "audio/mp4"
                "webma", "ogg" -> "audio/webm"
                else -> "application/octet-stream"
            }
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, "${safeName(title)}.$ext")
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                put(
                    android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS + "/AlexaPlayer",
                )
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = appContext.applicationContext.contentResolver
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                }
                values.clear()
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return source
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = java.io.File(
                android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS,
                ),
                "AlexaPlayer",
            )
            if (dir.isDirectory || dir.mkdirs()) {
                val dest = java.io.File(dir, "${safeName(title)}.$ext")
                source.inputStream().use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                return dest
            }
        }
        return source
    }

    private fun safeName(title: String): String =
        title.replace(Regex("[^A-Za-z0-9 _()-]+"), "").trim().ifBlank { "song" }

    /** Poll this every ~500ms while a download runs; null means "not downloadable yet". */
    suspend fun downloadProgress(token: String): DownloadProgress =
        withContext(Dispatchers.IO) {
            val payload = JSONObject(call("download_progress", token))
            DownloadProgress(
                status = payload.optString("status"),
                downloaded = payload.optLong("downloaded"),
                total = payload.optLong("total"),
                path = payload.optString("path").takeIf { it.isNotBlank() },
            )
        }

    /** Queues are keyed by Long, so synthetic rows live in a negative id space of their own. */
    fun toSong(stream: ResolvedStream): Song {
        com.alexaplayer.playback.StreamHeaders.put(stream.url, stream.headers)
        val id = syntheticId(stream.videoId)
        com.alexaplayer.playback.StreamIds.put(id, stream.videoId)
        val now = System.currentTimeMillis() / 1000
        return Song(
            id = syntheticId(stream.videoId),
            title = stream.title,
            artist = stream.channel,
            album = "YouTube",
            albumId = 0L,
            artistId = 0L,
            durationMs = stream.durationMs,
            trackNumber = 0,
            year = 0,
            uri = stream.url,
            artworkUri = stream.thumbnailUrl.takeIf { it.isNotBlank() },
            dateAdded = now,
            dateModified = now,
            sizeBytes = 0L,
            mimeType = "audio/mp4",
            source = Source.STREAM,
        )
    }

    private fun call(name: String, vararg args: Any?): String =
        runCatching { module.callAttr(name, *args).toString() }
            .getOrElse { throw YoutubeException(it.message ?: "Extraction failed") }

    private fun org.json.JSONObject.toStringMap(): Map<String, String> {
        val map = linkedMapOf<String, String>()
        keys().forEach { key -> optString(key).takeIf { it.isNotBlank() }?.let { map[key] = it } }
        return map
    }

    private fun Long.secondsToMillis(): Long = if (this <= 0L) 0L else this * 1000

    companion object {
        /**
         * Media ids must stay negative so the playback service never treats a stream as a
         * database row when it writes "last played" back. +1 keeps it off zero.
         */
        fun syntheticId(videoId: String): Long = -(abs(videoId.hashCode()).toLong() + 1L)
    }
}
