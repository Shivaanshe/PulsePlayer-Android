package com.example.song.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.song.SongApplication

class ArtworkBackfillWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val playlistUrl = inputData.getString("playlistUrl")
        val trackUrls = inputData.getStringArray("trackUrls")
        val placeholderThumb = inputData.getString("placeholderThumb")

        if (playlistUrl == null && trackUrls == null) return Result.failure()

        return try {
            if (trackUrls != null) {
                SongApplication.getInstance().repository.backfillArtworkForUrls(trackUrls.toList(), placeholderThumb)
            } else {
                SongApplication.getInstance().repository.backfillMissingArtwork(playlistUrl!!, placeholderThumb)
            }
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.retry()
        }
    }
}
