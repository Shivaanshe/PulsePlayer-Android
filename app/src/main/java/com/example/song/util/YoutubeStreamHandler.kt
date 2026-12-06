package com.example.song.util

import android.util.Log
import com.example.song.SongApplication
import com.example.song.data.model.StreamingItem
import com.example.song.data.model.StreamInfo
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object YoutubeStreamHandler {
    private const val TAG = "YoutubeStreamHandler"
    val ytDlMutex = Mutex()
    private val cancelledProcessIds = ConcurrentHashMap.newKeySet<String>()

    fun cancelProcess(processId: String) {
        cancelledProcessIds.add(processId)
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (_: Exception) {}
    }

    fun isProcessCancelled(processId: String): Boolean {
        return cancelledProcessIds.contains(processId)
    }

    fun clearProcessCancellation(processId: String) {
        cancelledProcessIds.remove(processId)
    }

    fun hasSufficientStorage(): Boolean {
        return try {
            val cacheDir = SongApplication.getInstance().cacheDir
            val usableSpace = cacheDir.usableSpace
            if (usableSpace < 50 * 1024 * 1024L) {
                Log.w(TAG, "Low storage detected (<50MB available: ${usableSpace / (1024 * 1024)}MB). Aborting yt-dlp execution.")
                false
            } else {
                true
            }
        } catch (e: Exception) {
            true
        }
    }

    suspend fun getMetadata(url: String): List<StreamingItem> = withContext(Dispatchers.IO) {
        if (!hasSufficientStorage()) return@withContext emptyList()
        try {
            val sanitizedUrl = url.removePrefix("pulse_placeholder:").trim()
            val isPlaylist = sanitizedUrl.contains("list=") || sanitizedUrl.contains("/playlist/")
            
            PulseLogger.updateTask("Initializing Engine...")
            
            val request = YoutubeDLRequest(sanitizedUrl).apply {
                addOption("--no-check-certificate")
                addOption("--rm-cache-dir") 
                addOption("--extractor-args", "youtube:player_client=android,mweb")
                addOption("--socket-timeout", "15")
                
                if (isPlaylist) {
                    addOption("--dump-single-json")
                    addOption("--flat-playlist")
                    // Cap at 50 tracks only for auto-generated YouTube Mix / Radio / Remix playlists (list=RD..., list=UL...)
                    val isMixOrRemixPlaylist = sanitizedUrl.contains("list=RD", ignoreCase = true) ||
                            sanitizedUrl.contains("list=UL", ignoreCase = true)
                    if (isMixOrRemixPlaylist) {
                        addOption("--playlist-end", "50")
                    }
                } else {
                    addOption("--dump-json")
                    addOption("--no-playlist")
                }
            }
            
            val response = YoutubeDL.getInstance().execute(request, UUID.randomUUID().toString())
            val output = response.out
            
            val items = mutableListOf<StreamingItem>()
            
            if (isPlaylist) {
                try {
                    val fullJson = JSONObject(output)
                    val playlistItem = StreamingItem(
                        youtubeUrl = sanitizedUrl,
                        title = fullJson.optString("title", "YouTube Playlist"),
                        artist = fullJson.optString("uploader", "YouTube"),
                        thumbnailUrl = fullJson.optString("thumbnail"),
                        isPlaylist = true
                    )
                    items.add(playlistItem)
                    
                    val entries = fullJson.optJSONArray("entries")
                    if (entries != null) {
                        for (i in 0 until entries.length()) {
                            parseJsonToStreamingItem(entries.getJSONObject(i), playlistItem)?.let { items.add(it) }
                        }
                    }

                    // Fallback: If playlist has no cover, use the first song's cover
                    if (playlistItem.thumbnailUrl.isNullOrEmpty()) {
                        val firstSongThumb = items.find { !it.isPlaylist }?.thumbnailUrl
                        if (!firstSongThumb.isNullOrEmpty()) {
                            items[0] = items[0].copy(thumbnailUrl = firstSongThumb)
                        }
                    }

                    PulseLogger.log("Extracted Collection: ${playlistItem.title} (${items.size - 1} items)")
                } catch (e: Exception) {
                    // Fallback if structured parse fails
                    output.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                        try {
                            val json = JSONObject(line)
                            parseJsonToStreamingItem(json, null)?.let { items.add(it) }
                        } catch (_: Exception) {}
                    }
                }
            } else {
                output.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                    try {
                        val json = JSONObject(line)
                        parseJsonToStreamingItem(json, null)?.let { items.add(it) }
                    } catch (_: Exception) {}
                }
            }
            return@withContext items
        } catch (e: Exception) {
            throw e
        }
    }

    private fun parseJsonToStreamingItem(json: JSONObject, playlist: StreamingItem?): StreamingItem? {
        val id = json.optString("id")
        val title = json.optString("title")
        val webUrl = json.optString("webpage_url")
        if (id.isEmpty() && title.isEmpty()) return null

        var thumb = json.optString("thumbnail")
        if (thumb.isEmpty()) {
            val thumbnails = json.optJSONArray("thumbnails")
            if (thumbnails != null && thumbnails.length() > 0) {
                thumb = thumbnails.getJSONObject(thumbnails.length() - 1).optString("url")
            }
        }
        
        // Final fallback for YouTube: construct high quality thumb from ID
        if (thumb.isEmpty() && id.isNotEmpty()) {
            thumb = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        }

        return StreamingItem(
            youtubeUrl = if (webUrl.isNotEmpty()) webUrl else "https://www.youtube.com/watch?v=$id",
            title = if (title.isEmpty()) "Unknown Title" else title,
            artist = json.optString("uploader", playlist?.artist ?: "Unknown Artist"),
            thumbnailUrl = thumb.ifEmpty { playlist?.thumbnailUrl },
            isPlaylist = false,
            parentPlaylistUrl = playlist?.youtubeUrl,
            duration = json.optLong("duration", 0L) * 1000L
        )
    }

    private suspend fun resolveSearchToId(query: String, processId: String): String? = withContext(Dispatchers.IO) {
        if (!hasSufficientStorage()) return@withContext null
        val cleanQuery = query.removePrefix("pulse_placeholder:")
                              .replace("ytsearch1:", "", ignoreCase = true)
                              .replace("official audio", "", ignoreCase = true)
                              .trim()
        
        PulseLogger.log("Searching YouTube: $cleanQuery")
        val finalQuery = "ytsearch1:$cleanQuery"

        var attempts = 0
        while (attempts < 2) {
            coroutineContext.ensureActive()
            if (isProcessCancelled(processId)) {
                throw CancellationException("Process $processId was preempted")
            }
            attempts++
            try {
                val startTime = System.currentTimeMillis()
                val request = YoutubeDLRequest(finalQuery).apply {
                    addOption("--get-id")
                    addOption("--extractor-args", "youtube:player_client=android,mweb")
                    addOption("--no-playlist")
                    addOption("--no-check-certificate")
                    addOption("--force-ipv4")
                    addOption("--socket-timeout", "15")
                }
                
                val response = try {
                    YoutubeDL.getInstance().execute(request, processId)
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    if (isProcessCancelled(processId)) {
                        throw CancellationException("Process $processId was preempted")
                    }
                    val duration = System.currentTimeMillis() - startTime
                    Log.w(TAG, "Search attempt $attempts failed for '$cleanQuery' after ${duration}ms: ${e.message}")
                    null
                }
                
                if (response != null) {
                    val duration = System.currentTimeMillis() - startTime
                    Log.d(TAG, "Search attempt $attempts completed in ${duration}ms")
                }
                coroutineContext.ensureActive()
                if (isProcessCancelled(processId)) {
                    throw CancellationException("Process $processId was preempted")
                }
                val id = response?.out?.trim()?.lineSequence()?.firstOrNull { it.isNotBlank() }
                if (!id.isNullOrEmpty()) {
                    return@withContext id
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Search attempt $attempts failed for query '$cleanQuery'", e)
            }
            if (attempts < 2) {
                coroutineContext.ensureActive()
                if (isProcessCancelled(processId)) {
                    throw CancellationException("Process $processId was preempted")
                }
                delay((attempts * 2000L) + (500L..1500L).random())
            }
        }
        null
    }

    suspend fun getStreamInfo(youtubeUrl: String, processId: String): StreamInfo? = withContext(Dispatchers.IO) {
        if (!hasSufficientStorage()) return@withContext null
        try {
            coroutineContext.ensureActive()
            if (isProcessCancelled(processId)) {
                throw CancellationException("Process $processId was preempted")
            }

            val isDirectUrl = youtubeUrl.startsWith("http://", ignoreCase = true) || 
                              youtubeUrl.startsWith("https://", ignoreCase = true) || 
                              youtubeUrl.contains("youtube.com", ignoreCase = true) || 
                              youtubeUrl.contains("youtu.be", ignoreCase = true)

            val isSearch = !isDirectUrl || youtubeUrl.contains("ytsearch1:") || youtubeUrl.startsWith("pulse_placeholder:")
            
            val actualUrl = if (isSearch) {
                val cleanQuery = youtubeUrl.removePrefix("pulse_placeholder:")
                    .replace("ytsearch1:", "", ignoreCase = true)
                    .replace("official audio", "", ignoreCase = true)
                    .trim()
                "ytsearch1:$cleanQuery"
            } else {
                youtubeUrl
            }

            if (actualUrl.isBlank()) return@withContext null

            val clientConfigs = listOf(
                "android,mweb",
                "mweb",
                "android_vr",
                "web"
            )

            for (clients in clientConfigs) {
                var attempts = 0
                while (attempts < 2) {
                    coroutineContext.ensureActive()
                    if (isProcessCancelled(processId)) {
                        throw CancellationException("Process $processId was preempted")
                    }
                    attempts++
                    try {
                        val request = YoutubeDLRequest(actualUrl).apply {
                            addOption("-f", "bestaudio/ba/b")
                            addOption("--dump-json")
                            addOption("--extractor-args", "youtube:player_client=$clients")
                            if (isSearch) {
                                addOption("--no-playlist")
                                addOption("--playlist-items", "1")
                            }
                            addOption("--no-check-certificate")
                            addOption("--force-ipv4")
                            addOption("--socket-timeout", "15")
                        }
                        
                        val startTime = System.currentTimeMillis()
                        val response = try {
                            YoutubeDL.getInstance().execute(request, processId)
                        } catch (e: Exception) {
                            coroutineContext.ensureActive()
                            if (isProcessCancelled(processId)) {
                                throw CancellationException("Process $processId was preempted")
                            }
                            val duration = System.currentTimeMillis() - startTime
                            val msg = e.message ?: ""
                            Log.w(TAG, "Client [$clients] attempt $attempts failed for $actualUrl after ${duration}ms: $msg")
                            PulseLogger.log("Client [$clients] failed (${duration}ms): ${msg.take(50)}")
                            
                            val isPermanentError = msg.contains("account associated with this video has been terminated", ignoreCase = true) ||
                                                   msg.contains("Video unavailable", ignoreCase = true) ||
                                                   msg.contains("This video is not available", ignoreCase = true) ||
                                                   msg.contains("Private video", ignoreCase = true) ||
                                                   msg.contains("copyright", ignoreCase = true)
                            
                            if (isPermanentError) {
                                Log.e(TAG, "Permanent YouTube error detected: $msg. Aborting resolution for $actualUrl.")
                                return@withContext null
                            }
                            
                            null
                        }
                        
                        if (response != null) {
                            val duration = System.currentTimeMillis() - startTime
                            Log.d(TAG, "Client [$clients] attempt $attempts completed in ${duration}ms")
                        }

                        coroutineContext.ensureActive()
                        if (isProcessCancelled(processId)) {
                            throw CancellationException("Process $processId was preempted")
                        }

                        val out = response?.out
                        if (!out.isNullOrEmpty()) {
                            val json = JSONObject(out)
                            val directUrl = json.optString("url")
                            
                            Log.d(TAG, "Client [$clients] attempt $attempts succeeded | directUrlEmpty=${directUrl.isEmpty()}")
                            
                            val headers = mutableMapOf<String, String>()
                            
                            // Critical: YouTube requires specific User-Agent for certain clients
                            val jsonHeaders = json.optJSONObject("http_headers")
                            if (jsonHeaders != null) {
                                jsonHeaders.keys().forEach { key -> headers[key] = jsonHeaders.getString(key) }
                            }
                            
                            // Fallback User-Agent if missing
                            if (!headers.containsKey("User-Agent") && !headers.containsKey("user-agent")) {
                                headers["User-Agent"] = "com.google.android.youtube/19.29.37 (Linux; U; Android 14; en_US; Pixel 8 Build/AP2A.240705.004) gzip"
                            }
                            
                            var thumb = json.optString("thumbnail")
                            if (thumb.isEmpty()) {
                                val thumbnails = json.optJSONArray("thumbnails")
                                if (thumbnails != null && thumbnails.length() > 0) {
                                    thumb = thumbnails.getJSONObject(thumbnails.length() - 1).optString("url")
                                }
                            }
                            
                            if (directUrl.isNotEmpty()) {
                                return@withContext StreamInfo(url = directUrl, headers = headers, videoId = json.optString("id"), thumbnailUrl = thumb.ifEmpty { null })
                            } else {
                                Log.w(TAG, "Client [$clients] succeeded but directUrl was empty")
                                PulseLogger.log("Client [$clients] returned empty audio URL")
                            }
                        } else {
                            Log.w(TAG, "Client [$clients] returned null or empty output (outEmpty=true)")
                            PulseLogger.log("Client [$clients] returned no data")
                            if (isSearch) {
                                Log.w(TAG, "Search query returned empty output, aborting early.")
                                return@withContext null
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Stream info attempt $attempts ($clients) failed with exception: ${e.message}", e)
                    }
                    if (attempts < 2) {
                        coroutineContext.ensureActive()
                        if (isProcessCancelled(processId)) {
                            throw CancellationException("Process $processId was preempted")
                        }
                        delay((attempts * 2000L) + (500L..1500L).random())
                    }
                }
            }
            return@withContext null
        } finally {
            clearProcessCancellation(processId)
        }
    }

    suspend fun searchYouTube(query: String, maxResults: Int = 5, maxDurationSeconds: Int? = null): List<StreamingItem> = withContext(Dispatchers.IO) {
        if (!hasSufficientStorage()) return@withContext emptyList()
        try {
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty()) return@withContext emptyList()

            val searchQuery = "ytsearch$maxResults:$cleanQuery"
            val request = YoutubeDLRequest(searchQuery).apply {
                addOption("--dump-json")
                addOption("--flat-playlist")
                addOption("--no-playlist")
                addOption("--no-check-certificate")
                addOption("--socket-timeout", "15")
                addOption("--extractor-args", "youtube:player_client=android,mweb")
                if (maxDurationSeconds != null) {
                    addOption("--match-filter", "duration < $maxDurationSeconds")
                }
            }

            val response = YoutubeDL.getInstance().execute(request, UUID.randomUUID().toString())
            val output = response.out
            val items = mutableListOf<StreamingItem>()

            output.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                try {
                    val json = JSONObject(line)
                    parseJsonToStreamingItem(json, null)?.let { items.add(it) }
                } catch (_: Exception) {}
            }

            return@withContext items
        } catch (e: Exception) {
            Log.e(TAG, "Search failed: ${e.localizedMessage}", e)
            CrashTracker.recordException(e, "YouTube search failed", mapOf("query" to query))
            return@withContext emptyList()
        }
    }
}
