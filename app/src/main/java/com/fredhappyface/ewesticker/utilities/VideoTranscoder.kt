package com.fredhappyface.ewesticker.utilities

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.elvishew.xlog.XLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.coroutines.resume

/**
 * Transcodes videos into the looping MP4 flavour WhatsApp accepts from keyboards
 * (H.264 video, no audio, max ~6 s) using Media3 Transformer, i.e. the device's
 * hardware codecs. No bundled native libraries, works for any container the
 * device can decode (mp4, webm, mkv, 3gp...). Returns null when the device
 * cannot decode the source.
 */
@OptIn(UnstableApi::class)
object VideoTranscoder {

	private const val MAX_MS = 6000L

	suspend fun toLoopingMp4(context: Context, internalDir: File, source: File): File? {
		val out = File(internalDir, "__converted__/v${source.hashCode()}.mp4")
		if (out.exists() && out.length() > 0) {
			return out
		}
		return try {
			out.parentFile?.mkdirs()
			val item = MediaItem.Builder()
				.setUri(Uri.fromFile(source))
				.setClippingConfiguration(
					MediaItem.ClippingConfiguration.Builder()
						.setStartPositionMs(0)
						.setEndPositionMs(MAX_MS)
						.build(),
				)
				.build()
			val edited = EditedMediaItem.Builder(item).setRemoveAudio(true).build()
			// Transformer requires a Looper thread: run it on Main while the
			// heavy transcode itself happens on its internal threads. Bounded
			// by a timeout so a stuck export degrades to the static fallback
			// instead of hanging the send forever.
			XLog.i("Transcoding ${source.name} to looping mp4...")
			val t0 = android.os.SystemClock.elapsedRealtime()
			return withTimeout(120_000) {
				withContext(Dispatchers.Main) {
					suspendCancellableCoroutine { cont ->
				val transformer = Transformer.Builder(context)
					.setVideoMimeType(MimeTypes.VIDEO_H264)
					.addListener(object : Transformer.Listener {
						override fun onCompleted(composition: Composition, result: ExportResult) {
							XLog.i("Transcoded ${source.name} to looping mp4 (${out.length()} bytes)")
							cont.resume(out) {}
						}

						override fun onError(
							composition: Composition,
							result: ExportResult,
							exportException: ExportException,
						) {
							XLog.e("Transcode failed for ${source.name}", exportException)
							out.delete()
							cont.resume(null) {}
						}
					})
					.build()
				transformer.start(edited, out.absolutePath)
				cont.invokeOnCancellation { transformer.cancel() }
					}
				}
			}
		} catch (e: Exception) {
			XLog.e("VideoTranscoder failed for ${source.name}", e)
			out.delete()
			null
		}
	}
}
