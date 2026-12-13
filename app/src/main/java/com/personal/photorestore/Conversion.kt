package com.personal.photorestore

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.*
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*

fun compatibleVideo(file: File) {
    val ex = MediaExtractor()
    try {
        ex.setDataSource(file.path)
        val tracks =
            (0 until ex.trackCount).map {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }
        val video = tracks.filter { it.startsWith("video/") }
        require(
            video.size == 1 &&
                video.first() in listOf("video/avc", "video/hevc", "video/av01") &&
                tracks.filter { it.startsWith("audio/") }.all { it == "audio/mp4a-latm" }
        ) {
            "视频或音轨需要兼容性转码"
        }
    } finally {
        ex.release()
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
suspend fun transcode(c: Context, source: File, target: File) {
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Unit> { done ->
            val transformer =
                Transformer.Builder(c)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult,
                            ) {
                                if (done.isActive) done.resume(Unit)
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                if (done.isActive) done.resumeWithException(exportException)
                            }
                        }
                    )
                    .build()
            done.invokeOnCancellation {
                Handler(Looper.getMainLooper()).post { transformer.cancel() }
            }
            transformer.start(MediaItem.fromUri(Uri.fromFile(source)), target.absolutePath)
        }
    }
    compatibleVideo(target)
    videoFrame(target)
}
