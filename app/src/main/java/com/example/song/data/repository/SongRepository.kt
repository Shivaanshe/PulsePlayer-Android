package com.example.song.data.repository

import com.example.song.data.dao.StreamingDao
import com.example.song.data.model.StreamingItem
import com.example.song.data.api.ITunesService
import com.example.song.data.api.SpotifyService
import com.example.song.data.dao.PlaylistDao
import com.example.song.data.dao.SongDao
import com.example.song.data.database.AppDatabase
import com.example.song.data.model.Playlist
import com.example.song.data.model.PlaylistSongCrossRef
import com.example.song.data.model.Song
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.net.URL
import java.util.UUID
import android.util.Log
import com.example.song.SongApplication
import com.example.song.util.YoutubeStreamHandler
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class SongRepository(
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao,
    private val streamingDao: StreamingDao,
    private val baseDir: File
) {
    private val iTunesService: ITunesService by lazy {
        Retrofit.Builder()
            .baseUrl("https://itunes.apple.com/")
            .client(SongApplication.getInstance().okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ITunesService::class.java)
    }

    private val spotifyService: SpotifyService by lazy {
        Retrofit.Builder()
            .baseUrl("https://open.spotify.com/")
            .client(SongApplication.getInstance().okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(SpotifyService::class.java)
    }

    val spotifyCrawlDao: com.example.song.data.dao.SpotifyCrawlDao by lazy {
        AppDatabase.getDatabase(SongApplication.getInstance()).spotifyCrawlDao()
    }

    private val _artworkUpdates = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Int, String>>(
        replay = 0, 
        extraBufferCapacity = 16, 
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val artworkUpdates: kotlinx.coroutines.flow.SharedFlow<Pair<Int, String>> = _artworkUpdates.asSharedFlow()

    val spotifyCrawlPipeline: com.example.song.data.crawler.SpotifyCrawlPipeline by lazy {
        com.example.song.data.crawler.SpotifyCrawlPipeline(
            spotifyCrawlDao,
            SongApplication.getInstance().okHttpClient
        )
    }

    suspend fun convertSpotifyCrawlToStreamingItems(playlistId: String): List<StreamingItem> = withContext(Dispatchers.IO) {
        val tracks = spotifyCrawlDao.getTracksForPlaylistSync(playlistId)
        val playlistMeta = spotifyCrawlDao.getPlaylist(playlistId)
        val playlistTitle = playlistMeta?.title ?: "Spotify Playlist"
        val playlistUrl = "https://open.spotify.com/playlist/$playlistId"
        val rawFirstCover = tracks.firstOrNull { !it.thumbnailUrl.isNullOrEmpty() }?.thumbnailUrl ?: ""
        val firstCover = rawFirstCover.replace("00004851", "0000b273").replace("00001e02", "0000b273")

        val items = mutableListOf<StreamingItem>()
        items.add(
            StreamingItem(
                youtubeUrl = playlistUrl,
                title = playlistTitle,
                artist = "Spotify",
                thumbnailUrl = firstCover,
                isPlaylist = true
            )
        )

        tracks.forEach { track ->
            val query = "${track.title} ${track.artists}".trim()
            val ytSearchUrl = if (!track.ytVideoId.isNullOrEmpty()) {
                "https://www.youtube.com/watch?v=${track.ytVideoId}"
            } else {
                "ytsearch1:$query"
            }

            val trackArt = (track.thumbnailUrl ?: firstCover)
                .replace("00004851", "0000b273")
                .replace("00001e02", "0000b273")

            items.add(
                StreamingItem(
                    youtubeUrl = ytSearchUrl,
                    title = track.title,
                    artist = track.artists,
                    thumbnailUrl = trackArt,
                    isPlaylist = false,
                    parentPlaylistUrl = playlistUrl,
                    duration = track.durationMs ?: 0L
                )
            )
        }

        items
    }

    private var downloadJob: Job? = null
    private var currentRequestId: String? = null

    val allSongs: Flow<List<Song>> = songDao.getAllSongs()
    val allPlaylists: Flow<List<Playlist>> = playlistDao.getAllPlaylists()
    
    val favoriteSongs: Flow<List<Song>> = combine(
        songDao.getFavoriteSongs(),
        streamingDao.getFavoriteItems()
    ) { local, streaming ->
        val mappedStreaming = streaming.map { item ->
            Song(
                id = 1_000_000 + item.id, // Offset ID for streaming items
                title = item.title,
                artist = item.artist ?: "YouTube",
                audioUri = item.youtubeUrl,
                imageUrl = item.thumbnailUrl,
                isFavorite = item.isFavorite,
                duration = item.duration,
                position = item.position
            )
        }
        (local + mappedStreaming).sortedWith(compareBy({ it.position }, { -it.id }))
    }

    val topLevelStreamingItems: Flow<List<StreamingItem>> = streamingDao.getAllTopLevelItems()
    val allStreamingSongs: Flow<List<StreamingItem>> = streamingDao.getAllSingleStreamingSongs()
    val allSongIdsInPlaylists: Flow<List<Int>> = playlistDao.getAllSongIdsInPlaylists()

    suspend fun scanAndRestoreSongs() = withContext(Dispatchers.IO) {
        cleanUpDuplicateSingleSongs()
        val folders = listOf(File(baseDir, "Music"), File(baseDir, "DownloadedMusic"))
        val existingUris = songDao.getAllSongsSync().map { it.audioUri }.toSet()

        folders.forEach { folder ->
            if (folder.exists() && folder.isDirectory) {
                folder.listFiles()?.forEach { file ->
                    if (file.isFile && file.extension in listOf("mp3", "m4a", "wav", "ogg", "opus")) {
                        if (!existingUris.contains(file.absolutePath)) {
                            val song = Song(
                                title = file.nameWithoutExtension.replace("_", " "),
                                artist = "Local",
                                audioUri = file.absolutePath
                            )
                            songDao.insertSong(song)
                        }
                    }
                }
            }
        }
    }

    suspend fun getTopLevelSingleSong(url: String, title: String, artist: String?): StreamingItem? = withContext(Dispatchers.IO) {
        streamingDao.getTopLevelSingleSong(url, title, artist)
    }

    suspend fun cleanUpDuplicateSingleSongs() = withContext(Dispatchers.IO) {
        val prefs = SongApplication.getInstance().getSharedPreferences("app_migration_prefs", android.content.Context.MODE_PRIVATE)
        if (prefs.getBoolean("has_cleaned_duplicate_streaming_songs_v1", false)) {
            return@withContext
        }

        val allSingleSongs = streamingDao.getAllTopLevelSingleSongsSync()
        val grouped = allSingleSongs.groupBy { item ->
            val keyTitle = item.title.lowercase().trim()
            val keyArtist = item.artist?.lowercase()?.trim() ?: ""
            if (item.youtubeUrl.startsWith("http")) item.youtubeUrl else "$keyTitle|$keyArtist"
        }

        grouped.forEach { (_, duplicates) ->
            if (duplicates.size > 1) {
                val toDelete = duplicates.drop(1)
                toDelete.forEach { streamingDao.deleteItem(it) }
            }
        }

        prefs.edit { putBoolean("has_cleaned_duplicate_streaming_songs_v1", true) }
    }

    fun getItemsForStreamingPlaylist(playlistUrl: String): Flow<List<StreamingItem>> {
        return streamingDao.getItemsForPlaylist(playlistUrl)
    }

    suspend fun getPlaylistByUrl(url: String): StreamingItem? = withContext(Dispatchers.IO) {
        val cleanUrl = com.example.song.util.SpotifyResolver.sanitizeUrl(url)
        streamingDao.getPlaylistByUrl(cleanUrl)
    }

    suspend fun getItemsForPlaylistSync(url: String): List<StreamingItem> = withContext(Dispatchers.IO) {
        val cleanUrl = com.example.song.util.SpotifyResolver.sanitizeUrl(url)
        streamingDao.getItemsForPlaylistSync(cleanUrl)
    }

    suspend fun smartMergePlaylist(
        existingPlaylist: StreamingItem,
        newPlaylistHeader: StreamingItem,
        newTracks: List<StreamingItem>
    ) = withContext(Dispatchers.IO) {
        val existingTracks = streamingDao.getItemsForPlaylistSync(existingPlaylist.youtubeUrl)
        val existingTracksByUrl = existingTracks.associateBy { it.youtubeUrl }

        val updatedOrNewTracks = mutableListOf<StreamingItem>()
        val processedExistingUrls = mutableSetOf<String>()

        newTracks.forEachIndexed { index, newTrack ->
            val existingTrack = existingTracksByUrl[newTrack.youtubeUrl]
            if (existingTrack != null) {
                processedExistingUrls.add(existingTrack.youtubeUrl)
                updatedOrNewTracks.add(
                    existingTrack.copy(
                        title = newTrack.title,
                        artist = newTrack.artist ?: existingTrack.artist,
                        thumbnailUrl = newTrack.thumbnailUrl ?: existingTrack.thumbnailUrl,
                        duration = if (newTrack.duration > 0) newTrack.duration else existingTrack.duration,
                        position = index,
                        parentPlaylistUrl = existingPlaylist.youtubeUrl
                    )
                )
            } else {
                updatedOrNewTracks.add(
                    newTrack.copy(
                        id = 0,
                        parentPlaylistUrl = existingPlaylist.youtubeUrl,
                        position = index
                    )
                )
            }
        }

        val tracksToDelete = existingTracks.filter { it.youtubeUrl !in processedExistingUrls }
        tracksToDelete.forEach { streamingDao.deleteItem(it) }

        val updatedHeader = existingPlaylist.copy(
            title = newPlaylistHeader.title,
            artist = newPlaylistHeader.artist ?: existingPlaylist.artist,
            thumbnailUrl = newPlaylistHeader.thumbnailUrl ?: existingPlaylist.thumbnailUrl
        )
        streamingDao.updateItems(listOf(updatedHeader))
        streamingDao.insertItems(updatedOrNewTracks)
    }

    private fun String.toCoreTitle(): String {
        return this.lowercase()
            .substringBefore("|")
            .substringBefore("(")
            .substringBefore("[")
            .substringBefore("-")
            .replace(Regex("[^a-z0-9]"), "")
            .trim()
    }

    private fun String.extractYoutubeVideoId(): String {
        return if (this.contains("v=")) {
            this.substringAfter("v=").substringBefore("&")
        } else if (this.contains("youtu.be/")) {
            this.substringAfter("youtu.be/").substringBefore("?")
        } else {
            this
        }
    }

    suspend fun syncPlaylist(playlist: StreamingItem): Int = withContext(Dispatchers.IO) {
        if (!playlist.isPlaylist) return@withContext 0
        
        val freshTracks = if (playlist.youtubeUrl.contains("spotify.com")) {
            android.util.Log.d("SongRepository", "Syncing Spotify Playlist: ${playlist.youtubeUrl}")
            val resolved = com.example.song.util.SpotifyResolver.resolve(playlist.youtubeUrl, this@SongRepository)
            if (resolved.none { it.isPlaylist }) {
                android.util.Log.e("SongRepository", "SpotifyResolver failed to return a valid playlist header.")
                throw IllegalStateException("Couldn't read the playlist")
            }
            resolved.filter { !it.isPlaylist }
        } else {
            android.util.Log.d("SongRepository", "Syncing YouTube Playlist: ${playlist.youtubeUrl}")
            val resolved = com.example.song.util.YoutubeStreamHandler.getMetadata(playlist.youtubeUrl)
            if (resolved.none { it.isPlaylist }) {
                android.util.Log.e("SongRepository", "YoutubeStreamHandler failed to return a valid playlist header.")
                throw IllegalStateException("Couldn't read the playlist")
            }
            resolved.filter { !it.isPlaylist }
        }
        
        android.util.Log.d("SongRepository", "Fresh tracks found: ${freshTracks.size}")
        
        val existingTracks = streamingDao.getItemsForPlaylistSync(playlist.youtubeUrl)
        val tombstones = streamingDao.getTombstonesForPlaylist(playlist.youtubeUrl)
        
        val existingCoreTitles = existingTracks.map { it.title.toCoreTitle() }.toMutableSet()
        val existingVideoIds = existingTracks.map { it.youtubeUrl.extractYoutubeVideoId() }.toMutableSet()
        val existingTracksByFallbackKey = existingTracks.associateBy { "${it.title.trim().lowercase()}|${it.artist?.trim()?.lowercase()}" }
        val existingTracksByUrl = existingTracks.associateBy { it.youtubeUrl }
        
        val maxExistingPosition = existingTracks.maxOfOrNull { it.position } ?: -1
        var nextPosition = maxExistingPosition + 1
        
        val tracksToInsert = mutableListOf<StreamingItem>()
        
        freshTracks.forEach { newTrack ->
            val trackVideoId = newTrack.youtubeUrl.extractYoutubeVideoId()
            val trackCoreTitle = newTrack.title.toCoreTitle()
            
            val isDuplicate = existingVideoIds.contains(trackVideoId) || existingCoreTitles.contains(trackCoreTitle)
            val isTombstoned = tombstones.any { 
                it.trackUrl == newTrack.youtubeUrl || it.videoId == trackVideoId || it.coreTitle == trackCoreTitle
            }
            
            if (!isDuplicate && !isTombstoned) {
                existingVideoIds.add(trackVideoId)
                existingCoreTitles.add(trackCoreTitle)
                
                // Preserve existing artwork if it's already resolved
                val fallbackKey = "${newTrack.title.trim().lowercase()}|${newTrack.artist?.trim()?.lowercase()}"
                val matchedExisting = existingTracksByUrl[newTrack.youtubeUrl] ?: existingTracksByFallbackKey[fallbackKey]
                
                val finalThumb = if (matchedExisting != null && !matchedExisting.thumbnailUrl.isNullOrEmpty() && 
                    matchedExisting.thumbnailUrl != playlist.thumbnailUrl) {
                    matchedExisting.thumbnailUrl
                } else {
                    newTrack.thumbnailUrl
                }
                
                tracksToInsert.add(
                    newTrack.copy(
                        id = 0,
                        parentPlaylistUrl = playlist.youtubeUrl,
                        position = nextPosition++,
                        thumbnailUrl = finalThumb
                    )
                )
            }
        }
        
        android.util.Log.d("SongRepository", "Tracks to insert: ${tracksToInsert.size}")
        
        val now = System.currentTimeMillis()
        streamingDao.insertTracksAndUpdateSyncTime(tracksToInsert, playlist.id, now)
        
        val stillNeedsArtwork = tracksToInsert.any { it.thumbnailUrl.isNullOrEmpty() || it.thumbnailUrl == playlist.thumbnailUrl }
        
        if (stillNeedsArtwork) {
            val request = androidx.work.OneTimeWorkRequestBuilder<com.example.song.worker.ArtworkBackfillWorker>()
                .setInputData(androidx.work.workDataOf(
                    "playlistUrl" to playlist.youtubeUrl,
                    "placeholderThumb" to playlist.thumbnailUrl
                ))
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                .build()
            androidx.work.WorkManager.getInstance(com.example.song.SongApplication.getInstance()).enqueueUniqueWork(
                "artwork_backfill_${playlist.youtubeUrl}",
                androidx.work.ExistingWorkPolicy.KEEP,
                request
            )
        } else {
            android.util.Log.d("ArtworkBackfill", "[SKIP] Sync complete — all new tracks already have artwork")
        }
        
        return@withContext tracksToInsert.size
    }

    suspend fun insertStreamingItems(items: List<StreamingItem>, placeholderThumb: String? = null) {
        streamingDao.insertItems(items)
        items.forEach { item ->
            if (item.parentPlaylistUrl != null) {
                streamingDao.removeTombstone(item.parentPlaylistUrl, item.youtubeUrl)
            }
        }
        
        val playlistHeader = items.firstOrNull { it.isPlaylist }
        if (playlistHeader != null && playlistHeader.youtubeUrl.contains("spotify.com")) {
            
            // Check if there are actually any tracks that need artwork before enqueuing
            val stillNeedsArtwork = items.any { !it.isPlaylist && (it.thumbnailUrl.isNullOrEmpty() || it.thumbnailUrl == playlistHeader.thumbnailUrl) }
            
            if (stillNeedsArtwork) {
                val request = androidx.work.OneTimeWorkRequestBuilder<com.example.song.worker.ArtworkBackfillWorker>()
                    .setInputData(androidx.work.workDataOf(
                        "playlistUrl" to playlistHeader.youtubeUrl,
                        "placeholderThumb" to playlistHeader.thumbnailUrl
                    ))
                    .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                    .build()
                androidx.work.WorkManager.getInstance(com.example.song.SongApplication.getInstance()).enqueueUniqueWork(
                    "artwork_backfill_${playlistHeader.youtubeUrl}",
                    androidx.work.ExistingWorkPolicy.KEEP,
                    request
                )
            } else {
                android.util.Log.d("ArtworkBackfill", "[SKIP] Import complete — all tracks already have artwork")
            }
        } else if (playlistHeader == null && items.isNotEmpty()) {
            val standaloneSpotifyTracks = items.filter { 
                it.parentPlaylistUrl == null && 
                it.youtubeUrl.contains("ytsearch1:") && // Wait, spotify resolver returns ytsearch1, but let's check for missing thumb
                (it.thumbnailUrl.isNullOrEmpty() || it.thumbnailUrl == placeholderThumb) 
            }
            if (standaloneSpotifyTracks.isNotEmpty()) {
                val trackUrls = standaloneSpotifyTracks.map { it.youtubeUrl }.toTypedArray()
                val request = androidx.work.OneTimeWorkRequestBuilder<com.example.song.worker.ArtworkBackfillWorker>()
                    .setInputData(androidx.work.workDataOf(
                        "trackUrls" to trackUrls,
                        "placeholderThumb" to placeholderThumb
                    ))
                    .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                    .build()
                androidx.work.WorkManager.getInstance(com.example.song.SongApplication.getInstance()).enqueueUniqueWork(
                    "artwork_backfill_individual_${System.currentTimeMillis()}",
                    androidx.work.ExistingWorkPolicy.KEEP,
                    request
                )
            }
        }
    }
    
    suspend fun backfillArtworkForUrls(urls: List<String>, placeholderThumb: String?) {
        val tracks = streamingDao.getItemsByUrlsSync(urls)
        val tracksToBackfill = tracks.filter { it.thumbnailUrl.isNullOrEmpty() || it.thumbnailUrl == placeholderThumb }
        executeBackfill(tracksToBackfill, "Individual Tracks", tracks.size)
    }
    
    suspend fun backfillMissingArtwork(playlistUrl: String, placeholderThumb: String?) {
        val tracks = streamingDao.getItemsForPlaylistSync(playlistUrl)
        val tracksToBackfill = tracks.filter { it.thumbnailUrl.isNullOrEmpty() || it.thumbnailUrl == placeholderThumb }
        executeBackfill(tracksToBackfill, "playlist=$playlistUrl", tracks.size)
    }

    private suspend fun executeBackfill(tracksToBackfill: List<StreamingItem>, logLabel: String, totalSize: Int) {
        
        if (tracksToBackfill.isEmpty()) {
            android.util.Log.d("ArtworkBackfill", "[SKIP] All tracks already have artwork")
            return
        }
        
        val startMsg = "[START] $logLabel | total=$totalSize | toBackfill=${tracksToBackfill.size}"
        android.util.Log.d("ArtworkBackfill", startMsg)
        com.example.song.util.PulseLogger.log(startMsg)
        
        val successCount = java.util.concurrent.atomic.AtomicInteger(0)
        val missCount = java.util.concurrent.atomic.AtomicInteger(0)
        val errorCount = java.util.concurrent.atomic.AtomicInteger(0)
        val startTime = System.currentTimeMillis()
        
        val semaphore = Semaphore(2)
        
        try {
            withContext(Dispatchers.IO) {
                kotlinx.coroutines.supervisorScope {
                    tracksToBackfill.forEach { track ->
                        launch {
                            semaphore.withPermit {
                                try {
                                    val newThumb = fetchArtwork(track.title, track.artist ?: "Unknown Artist")
                                    if (!newThumb.isNullOrEmpty()) {
                                        if (newThumb != track.thumbnailUrl) {
                                            streamingDao.updateThumbnail(track.id, newThumb)
                                            _artworkUpdates.tryEmit((1_000_000 + track.id) to newThumb)
                                        }
                                        successCount.incrementAndGet()
                                    } else {
                                        missCount.incrementAndGet()
                                    }
                                    kotlinx.coroutines.delay(450)
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    errorCount.incrementAndGet()
                                    android.util.Log.e("ArtworkBackfill", "Failed to backfill artwork for ${track.title}", e)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            android.util.Log.w("ArtworkBackfill", "[CANCELLED] Backfill job cancelled")
            throw e
        } finally {
            val elapsed = System.currentTimeMillis() - startTime
            val endMsg = "[END] Backfill finished in ${elapsed}ms | updated=${successCount.get()} | missed=${missCount.get()} | errors=${errorCount.get()}"
            android.util.Log.d("ArtworkBackfill", endMsg)
            com.example.song.util.PulseLogger.log(endMsg)
        }
    }

    suspend fun updateStreamingItems(items: List<StreamingItem>) {
        streamingDao.updateItems(items)
    }

    suspend fun deleteStreamingItem(item: StreamingItem) {
        if (item.isPlaylist) {
            val playlistItems = streamingDao.getItemsForPlaylistSync(item.youtubeUrl)
            for (pItem in playlistItems) {
                deleteLocalFileForStreamingItem(pItem)
            }
            streamingDao.deletePlaylistItems(item.youtubeUrl)
            streamingDao.deleteTombstonesForPlaylist(item.youtubeUrl)
        } else {
            deleteLocalFileForStreamingItem(item)
            if (item.parentPlaylistUrl != null) {
                streamingDao.insertSyncTombstone(
                    com.example.song.data.model.SyncTombstone(
                        playlistUrl = item.parentPlaylistUrl,
                        trackUrl = item.youtubeUrl,
                        coreTitle = item.title.toCoreTitle(),
                        videoId = item.youtubeUrl.extractYoutubeVideoId()
                    )
                )
            }
        }
        streamingDao.deleteItem(item)
    }

    suspend fun deleteStreamingItemById(itemId: Int) {
        val item = streamingDao.getItemById(itemId)
        item?.let {
            deleteStreamingItem(it)
        }
    }

    private suspend fun deleteLocalFileForStreamingItem(item: StreamingItem) {
        try {
            val song = songDao.getAllSongsSync().find { 
                it.audioUri == item.youtubeUrl || it.title.equals(item.title, ignoreCase = true) 
            }
            if (song != null) {
                deleteSong(song.id)
            }
        } catch (e: Exception) {
            Log.e("SongRepository", "Error deleting local file for streaming item: ${item.title}", e)
        }
    }

    suspend fun updateStreamingItemTitle(itemId: Int, newTitle: String) {
        streamingDao.updateTitle(itemId, newTitle)
    }

    suspend fun updateStreamingItemFavorite(itemId: Int, isFavorite: Boolean) {
        streamingDao.updateFavorite(itemId, isFavorite)
    }

    suspend fun getStreamingItemById(itemId: Int): StreamingItem? {
        return streamingDao.getItemById(itemId)
    }

    suspend fun updateStreamingItemParentPlaylist(itemId: Int, playlistUrl: String?) {
        streamingDao.updateParentPlaylist(itemId, playlistUrl)
    }

    suspend fun insertSong(song: Song): Int {
        val cleanTitle = song.title
            .substringAfterLast("/")
            .substringBeforeLast(".")
            .replace("_", " ")
            .replace("-", " ")
            .trim()

        val coverUrl = try {
            val response = iTunesService.searchSong(cleanTitle)
            response.results.firstOrNull()?.artworkUrl100?.replace("100x100bb", "500x500bb")
        } catch (e: Exception) {
            null
        }
        
        return songDao.insertSong(song.copy(
            title = cleanTitle,
            imageUrl = coverUrl ?: song.imageUrl
        )).toInt()
    }

    suspend fun updateSong(song: Song) {
        songDao.updateSong(song)
    }

    suspend fun updateSongs(songs: List<Song>) {
        songs.forEach { songDao.updateSong(it) }
    }

    suspend fun deleteSong(songId: Int) {
        val song = songDao.getSongByIdSync(songId)
        song?.let {
            try {
                val file = File(it.audioUri)
                if (file.exists() && !file.delete()) {
                    file.deleteOnExit()
                }
            } catch (e: Exception) {
                Log.e("SongRepository", "Failed to delete audio file: ${it.audioUri}", e)
            }
        }
        songDao.deleteSong(songId)
    }

    suspend fun createPlaylist(name: String): Int {
        return playlistDao.insertPlaylist(Playlist(name = name)).toInt()
    }

    suspend fun updatePlaylistPositions(playlists: List<Playlist>) {
        playlistDao.updatePlaylists(playlists)
    }

    suspend fun getSongIdsForPlaylist(playlistId: Int): List<Int> = withContext(Dispatchers.IO) {
        playlistDao.getSongIdsForPlaylist(playlistId)
    }

    suspend fun deletePlaylist(playlistId: Int) {
        val songIds = playlistDao.getSongIdsForPlaylist(playlistId)
        val otherSongIds = playlistDao.getAllSongIdsInOtherPlaylists(playlistId).toSet()

        for (songId in songIds) {
            if (!otherSongIds.contains(songId)) {
                val song = songDao.getSongByIdSync(songId)
                if (song != null) {
                    try {
                        val file = File(song.audioUri)
                        if (file.exists()) file.delete()
                    } catch (_: Exception) {}
                    songDao.deleteSong(songId)
                }
            }
        }

        playlistDao.deletePlaylistWithCrossRefs(playlistId)
    }

    suspend fun addSongToPlaylist(songId: Int, playlistId: Int) {
        playlistDao.insertSongToPlaylist(PlaylistSongCrossRef(playlistId, songId))
    }

    suspend fun removeSongFromPlaylist(songId: Int, playlistId: Int) {
        playlistDao.removeSongFromPlaylist(PlaylistSongCrossRef(playlistId, songId))
    }

    suspend fun updatePlaylistSongOrder(playlistId: Int, songs: List<Song>) {
        val crossRefs = songs.mapIndexed { index, song ->
            PlaylistSongCrossRef(playlistId, song.id, position = index)
        }
        playlistDao.insertPlaylistSongCrossRefs(crossRefs)
    }

    fun getSongsInPlaylist(playlistId: Int): Flow<List<Song>> {
        return playlistDao.getSongsInPlaylist(playlistId)
    }

    suspend fun getSongsInPlaylistSync(playlistId: Int): List<Song> = withContext(Dispatchers.IO) {
        playlistDao.getSongsInPlaylistSync(playlistId)
    }

    suspend fun getFirstSongSync(): Song? = withContext(Dispatchers.IO) {
        songDao.getFirstSongSync()
    }

    suspend fun getSongByIdSync(id: Int): Song? = withContext(Dispatchers.IO) {
        songDao.getSongByIdSync(id)
    }

    suspend fun getAllSongsSync(): List<Song> = withContext(Dispatchers.IO) {
        songDao.getAllSongsSync()
    }

    suspend fun getSongsByIdsSync(ids: List<Int>): List<Song> = withContext(Dispatchers.IO) {
        songDao.getSongsByIdsSync(ids)
    }

    suspend fun getStreamingItemsByIdsSync(ids: List<Int>): List<StreamingItem> = withContext(Dispatchers.IO) {
        streamingDao.getItemsByIdsSync(ids)
    }

    private suspend fun searchITunesWithRetry(query: String): com.example.song.data.api.ITunesResponse {
        var attempt = 1
        while (true) {
            try {
                return iTunesService.searchSong(query)
            } catch (e: retrofit2.HttpException) {
                if (attempt < 2 && (e.code() == 403 || e.code() == 429)) {
                    android.util.Log.w("ArtworkBackfill", "[RATE-LIMIT] HTTP ${e.code()} for \"$query\" - retrying in 1500ms")
                    kotlinx.coroutines.delay(1500)
                    attempt++
                } else {
                    throw e
                }
            }
        }
    }

    suspend fun fetchArtwork(title: String, artist: String): String? = withContext(Dispatchers.IO) {
        val query = "$title $artist"
        try {
            android.util.Log.d("ArtworkBackfill", "[SEARCH-RAW] query=\"$query\"")
            var response = searchITunesWithRetry(query)
            
            if (response.results.isEmpty()) {
                android.util.Log.d("ArtworkBackfill", "[MISS-RAW] \"$query\" (0 results)")
                val cleanTitle = title.substringBefore(" (").substringBefore(" -").trim()
                val cleanArtist = artist.substringBefore(",").trim()
                
                if (cleanTitle != title || cleanArtist != artist) {
                    val cleanQuery = "$cleanTitle $cleanArtist"
                    android.util.Log.d("ArtworkBackfill", "[SEARCH-CLEAN] query=\"$cleanQuery\"")
                    response = searchITunesWithRetry(cleanQuery)
                    
                    if (response.results.isEmpty()) {
                        android.util.Log.d("ArtworkBackfill", "[MISS-CLEAN] \"$cleanQuery\" (0 results)")
                    } else {
                        val artworkUrl = response.results.firstOrNull()?.artworkUrl100?.replace("100x100bb", "500x500bb")
                        android.util.Log.d("ArtworkBackfill", "[HIT-CLEAN] \"$cleanQuery\" -> $artworkUrl")
                        return@withContext artworkUrl
                    }
                }
                return@withContext null
            }
            
            val artworkUrl = response.results.firstOrNull()?.artworkUrl100?.replace("100x100bb", "500x500bb")
            android.util.Log.d("ArtworkBackfill", "[HIT-RAW] \"$query\" -> $artworkUrl")
            return@withContext artworkUrl
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            android.util.Log.e("ArtworkBackfill", "[ERROR] query=\"$query\" | ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
    
    suspend fun updateStreamingItemYoutubeUrl(streamingItemId: Int, newYoutubeUrl: String) = withContext(Dispatchers.IO) {
        streamingDao.updateYoutubeUrl(streamingItemId, newYoutubeUrl)
    }

    suspend fun updateStreamingItemThumbnailIfPlaceholder(streamingItemId: Int, newThumbUrl: String, forceUpdate: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val item = streamingDao.getItemById(streamingItemId) ?: return@withContext false
        
        if (newThumbUrl.isBlank()) return@withContext false
        if (item.thumbnailUrl == newThumbUrl) return@withContext false

        val currentThumb = item.thumbnailUrl
        val isPlaceholder = currentThumb.isNullOrEmpty() || 
            (item.parentPlaylistUrl != null && currentThumb == streamingDao.getPlaylistByUrl(item.parentPlaylistUrl)?.thumbnailUrl) ||
            (item.parentPlaylistUrl == null && !currentThumb.contains("mzstatic.com") && !currentThumb.contains("ytimg.com") && !currentThumb.contains("googleusercontent.com"))
        
        if (!isPlaceholder && !forceUpdate) {
            android.util.Log.d("ArtworkBackfill", "[YTDLP-SKIP] \"${item.title}\" already has artwork, keeping existing cover")
            return@withContext false
        }
        
        streamingDao.updateThumbnail(streamingItemId, newThumbUrl)
        val msg = "[YTDLP-FALLBACK] Updated missing cover for \"${item.title}\" (id=$streamingItemId) -> $newThumbUrl"
        android.util.Log.d("ArtworkBackfill", msg)
        com.example.song.util.PulseLogger.log(msg)
        
        _artworkUpdates.tryEmit((1_000_000 + streamingItemId) to newThumbUrl)
        return@withContext true
    }

    suspend fun resolveSpotifyMetadata(url: String) = withContext(Dispatchers.IO) {
        spotifyService.getMetadata(url)
    }

    suspend fun cleanUpOrphanedTempFiles() = withContext(Dispatchers.IO) {
        val musicDir = File(baseDir, "DownloadedMusic")
        if (musicDir.exists()) {
            val uuidRegex = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}.*")
            musicDir.listFiles()?.forEach { file ->
                if (file.name.matches(uuidRegex) || file.name.endsWith(".part") || file.name.endsWith(".ytdl")) {
                    try {
                        if (file.exists()) file.delete()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    fun cancelDownload() {
        currentRequestId?.let { reqId ->
            try {
                YoutubeStreamHandler.cancelProcess(reqId)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val musicDir = File(baseDir, "DownloadedMusic")
            if (musicDir.exists()) {
                val tempFiles = musicDir.listFiles { _, name -> name.contains(reqId) }
                tempFiles?.forEach { file ->
                    try {
                        if (file.exists() && !file.delete()) {
                            file.deleteOnExit()
                        }
                    } catch (_: Exception) {}
                }
            }
        }
        downloadJob?.cancel()
        downloadJob = null
        currentRequestId = null
    }

    suspend fun downloadYouTubeAudio(
        url: String, 
        playlistId: Int? = null,
        overrideTitle: String? = null,
        overrideArtist: String? = null,
        overrideImageUrl: String? = null,
        progressCallback: (Float, Long, String) -> Unit
    ) = withContext(Dispatchers.IO) {
        val requestId = UUID.randomUUID().toString()
        currentRequestId = requestId
        
        val musicDir = File(baseDir, "DownloadedMusic")
        if (!musicDir.exists()) musicDir.mkdirs()

        var createdFinalFile: File? = null

        try {
            Log.d("SongRepository", "Starting download for URL: $url")
            
            // If it's a search bridge query, resolve it to a real URL first
            val actualUrl = if (url.startsWith("ytsearch")) {
                val results = YoutubeStreamHandler.getMetadata(url)
                results.find { !it.isPlaylist }?.youtubeUrl ?: url
            } else {
                url
            }

            // 1. Create a separate request for getting info
            val infoRequest = YoutubeDLRequest(actualUrl).apply {
                addOption("--no-check-certificate")
                addOption("--yes-playlist")
                addOption("--playlist-items", "1")
                addOption("--no-cache-dir")
                addOption("--extractor-args", "youtube:player-client=tv,web,android")
                addOption("--sleep-requests", "2")
            }
            
            val videoInfo: VideoInfo = try {
                YoutubeDL.getInstance().getInfo(infoRequest)
            } catch (e: Exception) {
                val errMsg = e.message ?: ""
                val isSabrError = errMsg.contains("SABR-only streaming experiment") || errMsg.contains("Requested format is not available") || errMsg.contains("This video is not available")
                
                if (isSabrError && !actualUrl.startsWith("ytsearch")) {
                    android.util.Log.w("SongRepository", "YouTube SABR/Unavailable error on direct URL. Retrying as search...", e)
                    val fallbackQuery = "ytsearch1:${overrideTitle ?: ""} ${overrideArtist ?: ""}".trim()
                    if (fallbackQuery.length > 10) {
                        val fallbackRequest = YoutubeDLRequest(fallbackQuery).apply {
                            addOption("--no-check-certificate")
                            addOption("--yes-playlist")
                            addOption("--playlist-items", "1")
                            addOption("--no-cache-dir")
                            addOption("--extractor-args", "youtube:player-client=tv,web")
                            addOption("--sleep-requests", "2")
                        }
                        YoutubeDL.getInstance().getInfo(fallbackRequest)
                    } else {
                        throw Exception("Failed to get video info: ${e.message}")
                    }
                } else {
                    Log.e("SongRepository", "Failed to get video info", e)
                    throw Exception("Failed to get video info: ${e.message}")
                }
            }

            if (videoInfo.duration > 1200) { // 20 mins limit
                throw Exception("Video is too long (> 20 mins)")
            }

            // 2. Create a fresh request for the actual download
            val downloadRequest = YoutubeDLRequest(videoInfo.webpageUrl ?: url).apply {
                addOption("--extract-audio")
                addOption("--audio-format", "mp3")
                // Use requestId as filename to avoid issues with special characters in titles
                addOption("--output", "${musicDir.absolutePath}/$requestId.%(ext)s")
                addOption("--no-check-certificate")
                addOption("--yes-playlist")
                addOption("--playlist-items", "1")
                addOption("--no-cache-dir") // Disable cache to prevent old video data reuse
                addOption("--extractor-args", "youtube:player-client=tv,web,android")
                addOption("--sleep-requests", "2")
            }

            // Perform download
            try {
                val response = YoutubeDL.getInstance().execute(downloadRequest, requestId) { progress, eta, line ->
                    Log.d("SongRepository", "Progress: $progress, ETA: $eta, Line: $line")
                    progressCallback(progress, eta, line)
                }
                Log.d("SongRepository", "Download finished. Exit code: ${response.exitCode}")
            } catch (e: com.yausername.youtubedl_android.YoutubeDLException) {
                val errorMsg = e.message ?: ""
                val isNetworkErr = errorMsg.contains("Errno 7", ignoreCase = true) || 
                                   errorMsg.contains("Unable to resolve host", ignoreCase = true) ||
                                   errorMsg.contains("No address associated", ignoreCase = true) ||
                                   errorMsg.contains("Network is unreachable", ignoreCase = true)
                
                if (isNetworkErr) {
                    Log.w("SongRepository", "Network disconnect during download: $errorMsg")
                } else {
                    Log.e("SongRepository", "Execution failed", e)
                }
                throw e
            } catch (e: Exception) {
                if (e is CancellationException || 
                    e.javaClass.simpleName.contains("CanceledException", ignoreCase = true) || 
                    e.message?.contains("cancel", ignoreCase = true) == true) {
                    
                    val musicDir = File(baseDir, "DownloadedMusic")
                    if (musicDir.exists()) {
                        val tempFiles = musicDir.listFiles { _, name -> name.contains(requestId) }
                        tempFiles?.forEach { file ->
                            try {
                                if (file.exists() && !file.delete()) {
                                    file.deleteOnExit()
                                }
                            } catch (_: Exception) {}
                        }
                    }
                    
                    throw CancellationException("Download paused/cancelled")
                }
                
                Log.e("SongRepository", "Execution failed", e)
                throw Exception("Download failed: ${e.message}")
            }

            // 3. Fallback check for different extensions
            val possibleExtensions = listOf("mp3", "m4a", "webm", "opus", "wav")
            var downloadedFile: File? = null
            
            for (ext in possibleExtensions) {
                val file = File(musicDir, "$requestId.$ext")
                if (file.exists()) {
                    downloadedFile = file
                    break
                }
            }

            if (downloadedFile != null && downloadedFile.exists()) {
                Log.d("SongRepository", "Success! File found: ${downloadedFile.absolutePath}")
                
                val extension = downloadedFile.extension
                val safeTitle = (videoInfo.title ?: "Downloaded Song")
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    .take(100) 
                var finalFile = File(musicDir, "$safeTitle.$extension")
                
                var counter = 1
                while (finalFile.exists()) {
                    finalFile = File(musicDir, "$safeTitle ($counter).$extension")
                    counter++
                }
                
                val songId = if (downloadedFile.renameTo(finalFile)) {
                    createdFinalFile = finalFile
                    val song = Song(
                        title = overrideTitle ?: videoInfo.title ?: finalFile.nameWithoutExtension,
                        artist = overrideArtist ?: videoInfo.uploader ?: "YouTube",
                        audioUri = finalFile.absolutePath,
                        imageUrl = overrideImageUrl ?: videoInfo.thumbnail,
                        duration = videoInfo.duration * 1000L
                    )
                    insertSong(song)
                } else {
                    createdFinalFile = downloadedFile
                    val song = Song(
                        title = overrideTitle ?: videoInfo.title ?: downloadedFile.nameWithoutExtension,
                        artist = overrideArtist ?: videoInfo.uploader ?: "YouTube",
                        audioUri = downloadedFile.absolutePath,
                        imageUrl = overrideImageUrl ?: videoInfo.thumbnail,
                        duration = videoInfo.duration * 1000L
                    )
                    insertSong(song)
                }

                // Link to playlist if requested
                if (playlistId != null) {
                    try {
                        addSongToPlaylist(songId, playlistId)
                    } catch (e: Exception) {
                        Log.w("SongRepository", "Playlist $playlistId was deleted during download; track saved to library.", e)
                    }
                }
            } else {
                val existingFiles = musicDir.list()?.joinToString(", ") ?: "none"
                Log.e("SongRepository", "File $requestId.mp3 not found. Existing files: $existingFiles")
                throw Exception("Downloaded file not found in Music folder")
            }
        } catch (e: Exception) {
            val errorMsg = e.message ?: ""
            val isNetworkErr = e is java.net.UnknownHostException || 
                               e is java.net.SocketTimeoutException || 
                               e is java.net.ConnectException || 
                               e is CancellationException ||
                               errorMsg.contains("Errno 7", ignoreCase = true) ||
                               errorMsg.contains("Unable to resolve host", ignoreCase = true) ||
                               errorMsg.contains("No address associated", ignoreCase = true) ||
                               errorMsg.contains("Network is unreachable", ignoreCase = true)

            if (isNetworkErr) {
                Log.w("SongRepository", "Network or cancellation during download: $errorMsg")
            } else {
                Log.e("SongRepository", "General error during download", e)
            }

            val tempFiles = musicDir.listFiles { _, name -> name.contains(requestId) }
            tempFiles?.forEach { file ->
                try {
                    if (file.exists() && !file.delete()) {
                        file.deleteOnExit()
                    }
                } catch (_: Exception) {}
            }
            createdFinalFile?.let { file ->
                try {
                    if (file.exists() && !file.delete()) {
                        file.deleteOnExit()
                    }
                } catch (_: Exception) {}
            }
            throw e
        } finally {
            currentRequestId = null
        }
    }
}
