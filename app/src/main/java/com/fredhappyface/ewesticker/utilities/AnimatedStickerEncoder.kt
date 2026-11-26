package com.fredhappyface.ewesticker.utilities

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.facebook.imagepipeline.animated.base.AnimatedDrawableFrameInfo.BlendOperation
import com.facebook.imagepipeline.animated.base.AnimatedDrawableFrameInfo.DisposalMethod
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.SystemClock
import com.elvishew.xlog.XLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Encodes animated stickers (spec-compliant animated WebP: 512x512,
 * at most 500 KiB, at most 10 seconds) using only framework APIs:
 *
 * - GIF input is decoded with [GifDecoder] (real frames, real delays)
 * - Animated WebP input is decoded with Fresco libwebp-anim engine
 *   (decodeWebpFresco; the hand-rolled WebpFrameDecoder stays as fallback)
 * - Video input is sampled with [MediaMetadataRetriever]
 * - Every frame is compressed with the platform WebP encoder (lossy, keeps
 *   files small enough for smooth multi-frame stickers) and the frames are
 *   muxed into an animated WebP container (VP8X + ANIM + ANMF chunks) by hand
 *
 * - Frame encodes run in parallel on Dispatchers.Default (DeltaEncoder.finish)
 * Fresco animated-webp brings native libraries (loaded via SoLoader,
 * initialized in both app entry points).
 */
object AnimatedStickerEncoder {
	const val STICKER_SIZE = 512
	const val MAX_ANIMATED_BYTES = 500 * 1000
	// Trailing EXIF copied verbatim from a genuine WhatsApp/Sticker.ly
	// animated sticker (golden STK-*): TIFF II* + sticker-pack JSON. Real
	// animated stickers carry it; ours now mirror the layout (VP8X EXIF bit
	// set, chunk last like golden).
	private const val GOLDEN_EXIF_HEX = "49492a00080000000100415707007c010000160000007b22737469636b65722d7061636b2d6964223a22636f6d2e736e6f77636f72702e737469636b65726c792e616e64726f69642e737469636b6572636f6e74656e7470726f7669646572203232326264646436392d643664332d346331632d623561392d363836316138313665633965222c22737469636b65722d7061636b2d6e616d65223a224d7920737469636b657273222c22737469636b65722d7061636b2d7075626c6973686572223a22537469636b65722e6c79202a20537469636b65722e6c79222c22616e64726f69642d6170702d73746f72652d6c696e6b223a2268747470733a5c2f5c2f706c61792e676f6f676c652e636f6d5c2f73746f72655c2f617070735c2f64657461696c733f69643d636f6d2e736e6f77636f72702e737469636b65726c792e616e64726f6964222c22696f732d6170702d73746f72652d6c696e6b223a2268747470733a5c2f5c2f6974756e65732e6170706c652e636f6d5c2f6170705c2f6964313435383734303030313f6d743d38227d"

	internal fun goldenExifBytes(): ByteArray {
		val out = ByteArray(GOLDEN_EXIF_HEX.length / 2)
		for (i in out.indices) {
			out[i] = GOLDEN_EXIF_HEX.substring(i * 2, i * 2 + 2).toInt(16).toByte()
		}
		return out
	}
	private const val MAX_DURATION_MS = 10_000
	private const val MIN_FRAME_MS = 20
	private const val MAX_FRAMES = 72
	private const val TARGET_FPS = 15
	private const val MAX_ANIM_FPS = 24
	// (KEYFRAME_EVERY removed with the delta/patch machinery, build63)
	// A pixel counts as changed only above this summed channel difference.
	// Lossy-decoded frames carry +/- noise on nearly every pixel; exact
	// equality made every diff full-canvas (no partial frames ever) and ate
	// the whole size budget in full keyframes.
	private const val DIFF_THRESHOLD = 48
	// Flood-fill tolerance for background keying: sums channel differences,
	// so JPEG noise around an otherwise uniform background still gets keyed.
	private const val KEY_TOLERANCE = 60

	private data class Frame(
		val payload: ByteArray,
		val durationMs: Int,
		val tag: String,
		val alpha: ByteArray? = null,
		val x: Int = 0,
		val y: Int = 0,
		val w: Int = STICKER_SIZE,
		val h: Int = STICKER_SIZE,
	)
	private const val FRAME_QUALITY = 70
	/**
	 * Encoder version in the cache key: bump when the encoder/mux/probe
	 * changes so old conversions reconvert instead of serving stale bytes.
	 */
	private const val ENCODE_VERSION = 94

	// Decode functions hand back the DeltaEncoder itself (decode-once): the caller drives finish()/decimate()/release().


	/**
	 * Convert a GIF or video file into a spec-compliant animated sticker.
	 * Results are cached under __converted__ so each source is converted once.
	 *
	 * @param internalDir App internal dir for the conversion cache
	 * @param source GIF or video file
	 * @return Converted animated WebP file, or null on failure
	 */
	/**
	 * Trim window (inicio-fin) for video sources, in ms. [trimEndMs] <= 0
	 * means "to the end". Returns (windowStartMs, windowDurationMs), already
	 * capped to [maxDurationMs]. Unknown file duration (<= 0) trims only
	 * the head: start is kept, duration is the cap.
	 */
	private fun trimWindow(
		fileMs: Long,
		maxDurationMs: Long,
		trimStartMs: Long,
		trimEndMs: Long,
	): Pair<Long, Long> {
		val start = if (fileMs > 0) trimStartMs.coerceIn(0, fileMs) else maxOf(0, trimStartMs)
		val end = if (trimEndMs > start) {
			if (fileMs > 0) minOf(trimEndMs, fileMs) else trimEndMs
		} else {
			if (fileMs > 0) fileMs else start + maxDurationMs
		}
		return start to maxOf(0, minOf(end - start, maxDurationMs))
	}

	/**
	 * Frame-list trim window (inicio-fin) for already-decoded GIF/WebP
	 * frames: keeps frames intersecting [startMs, endMs) on source time.
	 * [endMs] <= 0 means to the end. Dropped frames are recycled here so
	 * callers only own what they keep. No-op fast path when untrimmed.
	 */
	private fun <T> trimWindowFrames(
		all: List<T>,
		delayOf: (T) -> Int,
		bitmapOf: (T) -> Bitmap,
		startMs: Long,
		endMs: Long,
	): List<T> {
		if (startMs <= 0 && endMs <= 0) return all
		val out = ArrayList<T>(all.size)
		var t = 0L
		for (f in all) {
			val d = maxOf(MIN_FRAME_MS, delayOf(f)).toLong()
			if (t + d > startMs && (endMs <= 0 || t < endMs)) {
				out.add(f)
			} else {
				bitmapOf(f).recycle()
			}
			t += d
		}
		return out
	}

	suspend fun toAnimatedSticker(
		internalDir: File,
		source: File,
		fitMode: Int = 0, edit: Utils.Edit = Utils.Edit.IDENTITY,
		preferFps: Boolean = true,
		keyOut: Boolean = false,
		keepAlpha: Boolean = true,
		animSize: Int = 512,
		sizeCapBytes: Int = MAX_ANIMATED_BYTES,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
		autoCenter: Int = 0,
		speed: Float = 1f,
		keyOutAi: Boolean = false,
	): File? {
		if (Utils.getMimeType(source) == "image/webp" && WebpProbe.animatedCompliant(source, sizeCapBytes)) {
			XLog.i("${source.name} is already a compliant animated sticker, sending as-is")
			return source
		}
		// Cache key versions the settings that change the output, so toggling
		// fitMode/keyOut/preferFps/keepAlpha/animSize reconverts instead of serving stale bytes.
		val outFile = File(internalDir, "__converted__/a${source.hashCode()}_c${fitMode}${edit.key()}k${if (keyOut) 1 else 0}p${if (preferFps) 1 else 0}a${if (keepAlpha) 1 else 0}r${animSize}m${sizeCapBytes}t${trimStartMs}-${trimEndMs}x${speed}a${autoCenter}v$ENCODE_VERSION.webpi${if (keyOutAi) 1 else 0}v$ENCODE_VERSION.webp")
		if (outFile.exists() && outFile.length() <= sizeCapBytes && outFile.length() > 0) {
			return outFile
		}
		try {
			outFile.parentFile?.mkdirs()
			val mime = Utils.getMimeType(source)
			val t0 = SystemClock.elapsedRealtime()
			// Duration budget: with fps priority, keep the head of the animation
			// at ~15 fps (4 s for 60 frames); otherwise keep the full duration
			// and let the frame count (fps) give way instead. Softer quality
			// is the last resort before giving up.
			val durationCapMs =
				if (preferFps) (MAX_FRAMES / TARGET_FPS * 1000).toLong() else MAX_DURATION_MS.toLong()
			var quality = FRAME_QUALITY
			var selected: List<Frame>
			var best: ByteArray
			// Decode-once: normalized bitmaps stay in the encoder across
			// quality and decimation retries. Re-decoding per quality step
			// cost 5-16 s on video (sequential MMR seeks); retries now only
			// re-encode (~1 s each, parallel on Dispatchers.Default).
			val enc = if (mime == "image/gif") {
				decodeGif(source, MAX_FRAMES, fitMode, edit, quality, durationCapMs, keyOut, keepAlpha, animSize, autoCenter, keyOutAi, trimStartMs, trimEndMs)
			} else if (mime == "image/webp") {
				decodeWebpFrames(source, MAX_FRAMES, fitMode, edit, quality, durationCapMs, keyOut, keepAlpha, animSize, autoCenter, keyOutAi, trimStartMs, trimEndMs)
			} else {
				val indexed = sampleVideoIndexed(source, MAX_FRAMES, fitMode, edit, quality, durationCapMs, keyOut, keepAlpha, animSize, autoCenter, keyOutAi, trimStartMs, trimEndMs)
				indexed ?: sampleVideo(source, MAX_FRAMES, fitMode, edit, quality, durationCapMs, keyOut, keepAlpha, animSize, autoCenter, keyOutAi, trimStartMs, trimEndMs)
			}
			XLog.i("Decoded ${enc?.pendingSize ?: 0} frames from ${source.name} in ${SystemClock.elapsedRealtime() - t0}ms")
			if (enc == null) {
				return null
			}
			try {
				// Quality first: softer full-cadence frames beat a thinned
				// slideshow. Floor 10 before any decimation: flat cartoon
				// content still fits 65 frames in 500 KiB there.
				while (true) {
					enc.quality = quality
					val tQ = SystemClock.elapsedRealtime()
					enc.finish()
					if (enc.frames.isEmpty()) {
						XLog.w("No frames decoded from ${source.name}")
						return null
					}
					selected = enc.frames.toList()
					best = mux(selected, speed)
					val qMs = SystemClock.elapsedRealtime() - tQ
					XLog.i("${source.name}: ${selected.count { it.alpha != null }}/${selected.size} frames carry alpha at quality $quality (pass ${qMs}ms)")
					// Software-VP8 track only (Bitmap.compress WEBP_LOSSY in
					// encodeFrame): the hardware one-shot track doubled on-device
					// while software payloads play clean, so `best` above is final.
					if (best.size <= sizeCapBytes || quality <= 10) {
						break
					}
					XLog.i("${source.name} is ${best.size} bytes at quality $quality, retrying softer (pass ${qMs}ms)")
					quality -= 15
				}
				// Decimation is the last resort: drops the cheapest frames
				// first (durations merged, timing preserved) instead of
				// blind uniform halving, aiming at the frame count that
				// should fit the cap instead of overshooting to half.
				val tD = SystemClock.elapsedRealtime()
				while (best.size > sizeCapBytes && enc.decimate(selected.size * sizeCapBytes / best.size)) {
					XLog.i("${source.name} is ${best.size} bytes at ${selected.size} frames, decimating cheapest frames (pass ${SystemClock.elapsedRealtime() - tD}ms)")
					enc.finish()
					selected = enc.frames.toList()
					best = mux(selected, speed)
				}
				if (best.size > sizeCapBytes) {
					XLog.w("Could not shrink ${source.name} to $sizeCapBytes B (smallest: ${best.size} bytes)")
					return null
				}
			} finally {
				enc.release()
			}
			FileOutputStream(outFile).use { it.write(best) }
			val totalMs = selected.sumOf { it.durationMs }
			val digest = java.security.MessageDigest.getInstance("SHA-256")
			val hashes = selected.joinToString(",") {
				digest.digest(it.payload).take(4).joinToString("") { byte -> "%02x".format(byte) }
			}
			XLog.i("Converted ${source.name} to animated sticker (${best.size} bytes, ${selected.size} frames, ${totalMs}ms, hashes=$hashes) in ${SystemClock.elapsedRealtime() - t0}ms")
			return outFile
		} catch (e: Exception) {
			XLog.e("Animated sticker conversion failed for ${source.name}", e)
			return null
		}
	}

	// (halveFrames removed: blind uniform halving replaced by DeltaEncoder.decimate(), which drops cheapest frames first.)

	/**
	 * Evenly reduce a (frame, delay) list to at most [max] entries, merging
	 * each skipped frame's delay into its kept representative so the total
	 * playback duration is preserved.
	 */
	private fun <T> stride(items: List<T>, delayOf: (T) -> Int, bitmapOf: (T) -> Bitmap, max: Int): List<Pair<T, Int>> {
		if (items.size <= max) {
			return items.map { it to delayOf(it) }
		}
		val out = ArrayList<Pair<T, Int>>(max)
		var i = 0
		while (out.size < max && i < items.size) {
			val next = (out.size + 1) * items.size / max
			var dur = 0
			var rep = items[i]
			while (i < next) {
				dur += delayOf(items[i])
				rep = items[i]
				i++
			}
			out.add(rep to dur)
		}
		val used = out.mapTo(HashSet()) { bitmapOf(it.first) }
		for (item in items) {
			if (bitmapOf(item) !in used) {
				bitmapOf(item).recycle()
			}
		}
		return out
	}

	/**
	 * Decode GIF frames with the built-in GifDecoder (real frames, real delays),
	 * normalized to 512x512 and delta-encoded. Trims trailing frames past 10s
	 * and strides long GIFs down to [maxFrames] before compressing.
	 */
	private suspend fun decodeGif(
		source: File,
		maxFrames: Int,
		fitMode: Int, edit: Utils.Edit,
		quality: Int,
		maxDurationMs: Long,
		keyOut: Boolean = false,
		keepAlpha: Boolean = false,
		animSize: Int = 512,
		autoCenter: Int = 0,
		keyOutAi: Boolean = false,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
	): DeltaEncoder? {
		val all = GifDecoder.decode(source)
		val enc = DeltaEncoder(quality, keepAlpha)
		var totalMs = 0
		// Fixed keyOut seed sampled once from the first frame: the
		// background never moves, re-detecting per frame blinks it back.
		var keySeed: Int? = null
		var keySeeded = false
		var keyTol = KEY_TOLERANCE
			val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
		for ((decoded, delay) in stride(trimWindowFrames(all, { it.delayMs }, { it.bitmap }, trimStartMs, trimEndMs), { it.delayMs }, { it.bitmap }, maxFrames)) {
			if (keyOut && !keySeeded) {
				keySeed = sampleKeyOutColor(decoded.bitmap)
				aiSeedOf(decoded.bitmap)?.let { keySeed = it.first; keyTol = it.second }
				keySeeded = true
			}
			val normalized = normalize(decoded.bitmap, fitMode, edit, keyOut, keepAlpha, animSize, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift)
			val durationMs = maxOf(MIN_FRAME_MS, delay)
			if (totalMs + durationMs > maxDurationMs && enc.pendingSize > 0) {
				normalized.recycle()
				break
			}
			enc.add(normalized, durationMs)
			totalMs += durationMs
		}
		return enc
	}

	/**
	 * Decode animated-WebP frames with Fresco libwebp-anim engine.
	 */
	private fun decodeWebpFresco(source: File): List<WebpFrameDecoder.Decoded> {
		val image = com.facebook.animated.webp.WebPImage.createFromByteArray(source.readBytes(), null)
		try {
			val out = ArrayList<WebpFrameDecoder.Decoded>(image.frameCount)
			val canvas = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
			canvas.eraseColor(Color.BLACK)
			val replace = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
			val bgFill = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
			val draw = Canvas(canvas)
			val durations = image.frameDurations
			for (i in 0 until image.frameCount) {
				val info = image.getFrameInfo(i)
				val raw = Bitmap.createBitmap(info.width, info.height, Bitmap.Config.ARGB_8888)
				val frame = image.getFrame(i)
				try {
						frame.renderFrame(info.width, info.height, raw)
				} finally {
						frame.dispose()
				}
				if (info.blendOperation == BlendOperation.BLEND_WITH_PREVIOUS) {
						draw.drawBitmap(raw, info.xOffset.toFloat(), info.yOffset.toFloat(), null)
				} else {
						draw.drawBitmap(raw, Rect(0, 0, info.width, info.height),
								Rect(info.xOffset, info.yOffset, info.xOffset + info.width, info.yOffset + info.height), replace)
				}
				raw.recycle()
				out.add(WebpFrameDecoder.Decoded(canvas.copy(Bitmap.Config.ARGB_8888, false), durations[i]))
				if (info.disposalMethod == DisposalMethod.DISPOSE_TO_BACKGROUND) {
						draw.drawRect(info.xOffset.toFloat(), info.yOffset.toFloat(),
								(info.xOffset + info.width).toFloat(), (info.yOffset + info.height).toFloat(), bgFill)
				}
			}
			XLog.i("Fresco decoded " + out.size + " frames from " + source.name)
			return out
		} finally {
			image.dispose()
		}
	}

	/**
	 * Snapshots for GIF export (dialog mode): Fresco composites (hand
	 * decoder as fallback), normalized to 512x512, capped to MAX_FRAMES
	 * and 10 s. Caller takes ownership (recycle after encoding).
	 */
	fun webpSnapshotsForGif(source: File, fitMode: Int, edit: Utils.Edit, keyOut: Boolean, trimStartMs: Long = 0,
		trimEndMs: Long = 0, autoCenter: Int = 0, keyOutAi: Boolean = false, keepAlpha: Boolean = false): List<Pair<Bitmap, Int>>? {
		val all = try {
			decodeWebpFresco(source)
		} catch (_: Exception) {
			try {
				WebpFrameDecoder.decode(source)
			} catch (_: Exception) {
				return null
			}
		}
		if (all.isEmpty()) {
			return null
		}
		val out = ArrayList<Pair<Bitmap, Int>>()
		var totalMs = 0
		var keySeed: Int? = null
		var keySeeded = false
		var keyTol = KEY_TOLERANCE
		val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
		for ((decoded, delay) in stride(trimWindowFrames(all, { it.delayMs }, { it.bitmap }, trimStartMs, trimEndMs), { it.delayMs }, { it.bitmap }, MAX_FRAMES)) {
			if (keyOut && !keySeeded) {
				keySeed = sampleKeyOutColor(decoded.bitmap)
				if (keyOutAi) aiSeedOf(decoded.bitmap)?.let { keySeed = it.first; keyTol = it.second }
				keySeeded = true
			}
			val normalized = normalize(decoded.bitmap, fitMode, edit, keyOut, keepAlpha, 512, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift)
			val durationMs = maxOf(MIN_FRAME_MS, delay)
			if (totalMs + durationMs > MAX_DURATION_MS && out.isNotEmpty()) {
				normalized.recycle()
				break
			}
			out.add(normalized to durationMs)
			totalMs += durationMs
		}
		return out.ifEmpty { null }
	}

	/**
	 * GIF frames as normalized 512 snapshots for GIF export (dialog-mode
	 * GIFs from the sheet: trim/speed/fit/keyOut apply instead of passing
	 * the original through). Same window rule as [webpSnapshotsForGif].
	 */
	fun gifSnapshots(
		source: File,
		fitMode: Int, edit: Utils.Edit,
		keyOut: Boolean,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
		autoCenter: Int = 0,
		keyOutAi: Boolean = false,
		keepAlpha: Boolean = false,
	): List<Pair<Bitmap, Int>>? {
		val all = try {
			GifDecoder.decode(source)
		} catch (_: Exception) {
			return null
		}
		if (all.isEmpty()) {
			return null
		}
		val out = ArrayList<Pair<Bitmap, Int>>()
		var totalMs = 0
		var keySeed: Int? = null
		var keySeeded = false
		var keyTol = KEY_TOLERANCE
		val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
		for ((decoded, delay) in stride(trimWindowFrames(all, { it.delayMs }, { it.bitmap }, trimStartMs, trimEndMs), { it.delayMs }, { it.bitmap }, MAX_FRAMES)) {
			if (keyOut && !keySeeded) {
				keySeed = sampleKeyOutColor(decoded.bitmap)
				if (keyOutAi) aiSeedOf(decoded.bitmap)?.let { keySeed = it.first; keyTol = it.second }
				keySeeded = true
			}
			val normalized = normalize(decoded.bitmap, fitMode, edit, keyOut, keepAlpha, 512, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift)
			val durationMs = maxOf(MIN_FRAME_MS, delay)
			if (totalMs + durationMs > MAX_DURATION_MS && out.isNotEmpty()) {
				normalized.recycle()
				break
			}
			out.add(normalized to durationMs)
			totalMs += durationMs
		}
		return out.ifEmpty { null }
	}

	/**
	 * Video frames as normalized 512 snapshots for GIF export (dialog-mode
	 * videos: WhatsApp's dialog converts GIFs to stickers reliably, while
	 * raw videos land as video). Mirrors [sampleVideoIndexed] stride math
	 * but keeps bitmaps instead of encoding. Fixed keyOut seed, first-frame
	 * sampled (background never moves).
	 */
	fun videoSnapshotsForGif(
		source: File,
		fitMode: Int, edit: Utils.Edit,
		keyOut: Boolean,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
		autoCenter: Int = 0,
		keyOutAi: Boolean = false,
		keepAlpha: Boolean = false,
	): List<Pair<Bitmap, Int>>? {
		if (Build.VERSION.SDK_INT < 28) {
			return null
		}
		val retriever = MediaMetadataRetriever()
		try {
			retriever.setDataSource(source.absolutePath)
			val fileMs = retriever.extractMetadata(
				MediaMetadataRetriever.METADATA_KEY_DURATION,
			)?.toLongOrNull() ?: 0L
			// Trim window (inicio-fin): indices below are relative to winStart.
			val (winStart, durationMs) = trimWindow(fileMs, MAX_DURATION_MS.toLong(), trimStartMs, trimEndMs)
			if (durationMs <= 0) {
				return null
			}
			val totalFrames = retriever.extractMetadata(
				MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT,
			)?.toIntOrNull() ?: 0
			val wantTotal = if (totalFrames > 0 && fileMs > 0) {
				maxOf(2, (totalFrames * durationMs / fileMs).toInt())
			} else {
				maxOf(2, (durationMs * TARGET_FPS / 1000).toInt())
			}
			val count = minOf(MAX_FRAMES, wantTotal)
			val stride = maxOf(1, wantTotal / count)
			val dur = maxOf(MIN_FRAME_MS, (durationMs / count).toInt())
			val out = ArrayList<Pair<Bitmap, Int>>()
			var keySeed: Int? = null
			var keySeeded = false
			var keyTol = KEY_TOLERANCE
			val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
			var taken = 0
			// Absolute frame index where the trim window starts.
			val startBase = if (totalFrames > 0 && fileMs > 0) {
				(winStart * totalFrames / fileMs).toInt()
			} else {
				0
			}
			var start = startBase
			val chunk = 16
			while (taken < count && start < startBase + wantTotal) {
				val bitmaps = try {
					retriever.getFramesAtIndex(start, minOf(chunk, startBase + wantTotal - start))
				} catch (_: Exception) {
					null
				}
				if (bitmaps.isNullOrEmpty()) {
					break
				}
				try {
					var i = (stride - (start - startBase) % stride) % stride
					while (i < bitmaps.size && taken < count) {
						val bmp = bitmaps[i]
						try {
							if (keyOut && !keySeeded) {
								keySeed = sampleKeyOutColor(bmp)
								aiSeedOf(bmp)?.let { keySeed = it.first; keyTol = it.second }
								keySeeded = true
							}
							out.add(normalize(bmp, fitMode, edit, keyOut, keepAlpha, 512, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift) to dur)
							taken++
						} catch (_: Exception) {
							try {
								if (!bmp.isRecycled) bmp.recycle()
							} catch (_: Exception) {
							}
						}
						i += stride
					}
				} finally {
					for (b in bitmaps) {
						try {
							if (!b.isRecycled) b.recycle()
						} catch (_: Exception) {
						}
					}
				}
				start += chunk
			}
			return out.ifEmpty { null }
		} catch (_: Exception) {
			return null
		} finally {
			try {
				retriever.release()
			} catch (_: Exception) {
			}
		}
	}

	private suspend fun decodeWebpFrames(
		source: File,
		maxFrames: Int,
		fitMode: Int, edit: Utils.Edit,
		quality: Int,
		maxDurationMs: Long,
		keyOut: Boolean = false,
		keepAlpha: Boolean = false,
		animSize: Int = 512,
		autoCenter: Int = 0,
		keyOutAi: Boolean = false,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
	): DeltaEncoder? {
		val t0 = SystemClock.elapsedRealtime()
		var frescoMs = 0L
		val all = try {
				val tF = SystemClock.elapsedRealtime()
				decodeWebpFresco(source).also { frescoMs = SystemClock.elapsedRealtime() - tF }
		} catch (e: Exception) {
				XLog.w("Fresco webp failed for " + source.name + ", fallback: " + e)
				WebpFrameDecoder.decode(source)
		}
		val enc = DeltaEncoder(quality, keepAlpha)
		var totalMs = 0
		// Fixed keyOut seed sampled once from the first frame: the
		// background never moves, re-detecting per frame blinks it back.
		var keySeed: Int? = null
		var keySeeded = false
		var keyTol = KEY_TOLERANCE
			val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
		for ((decoded, delay) in stride(trimWindowFrames(all, { it.delayMs }, { it.bitmap }, trimStartMs, trimEndMs), { it.delayMs }, { it.bitmap }, maxFrames)) {
			if (keyOut && !keySeeded) {
				keySeed = sampleKeyOutColor(decoded.bitmap)
				aiSeedOf(decoded.bitmap)?.let { keySeed = it.first; keyTol = it.second }
				keySeeded = true
			}
			val normalized = normalize(decoded.bitmap, fitMode, edit, keyOut, keepAlpha, animSize, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift)
			val durationMs = maxOf(MIN_FRAME_MS, delay)
			if (totalMs + durationMs > maxDurationMs && enc.pendingSize > 0) {
				normalized.recycle()
				break
			}
			enc.add(normalized, durationMs)
			totalMs += durationMs
		}
		XLog.i("Decoded ${enc.pendingSize} frames from animated WebP ${source.name} (fresco=${frescoMs}ms, total=${SystemClock.elapsedRealtime() - t0}ms)")
		return enc
	}

	/**
	 * Sample video frames with MediaMetadataRetriever (capped to [maxFrames]),
	 * normalized to 512x512 and delta-encoded. The sampling rate follows the
	 * source frame rate clamped to the 15-24 fps sticker band. Retrieval runs
	 * on 4 parallel lanes (one retriever instance per lane: instances are not
	 * thread-safe, but independent instances decode concurrently), which cuts
	 * the ~180 ms sequential seek cost roughly by four. WebM/Matroska sources
	 * seek unreliably (every seek returns the same frame), so they return
	 * empty immediately and let the caller transcode-then-sample instead.
	 * Sources yielding fewer than 2 unique frames return empty so the caller
	 * can fall back to a transcoded looping MP4 or a static sticker.
	 */

	/**
	 * Sample video frames via MediaMetadataRetriever.getFramesAtIndex (API 28+):
	 * one sequential hardware decode pass with framework-owned Bitmaps. No
	 * ImageReader, no MediaCodec plumbing, no YUV byte math of our own (that
	 * path SIGSEGVd inside the decoder's buffers on this device, twice).
	 * Falls back to seek sampling below on older platforms or empty pulls.
	 */
	private suspend fun sampleVideoIndexed(
		source: File,
		maxFrames: Int,
		fitMode: Int, edit: Utils.Edit,
		quality: Int,
		maxDurationMs: Long,
		keyOut: Boolean = false,
		keepAlpha: Boolean = false,
		animSize: Int = 512,
		autoCenter: Int = 0,
		keyOutAi: Boolean = false,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
	): DeltaEncoder? {
		if (Build.VERSION.SDK_INT < 28) {
			return null
		}
		val retriever = MediaMetadataRetriever()
		try {
			retriever.setDataSource(source.absolutePath)
			val fileMs = retriever.extractMetadata(
				MediaMetadataRetriever.METADATA_KEY_DURATION,
			)?.toLongOrNull() ?: 0L
			// Trim window (inicio-fin): indices below are relative to winStart.
			val (winStart, durationMs) = trimWindow(fileMs, maxDurationMs, trimStartMs, trimEndMs)
			if (durationMs <= 0) {
				return null
			}
			val totalFrames = retriever.extractMetadata(
				MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT,
			)?.toIntOrNull() ?: 0
			val wantTotal = if (totalFrames > 0 && fileMs > 0) {
				maxOf(2, (totalFrames * durationMs / fileMs).toInt())
			} else {
				maxOf(2, (durationMs * TARGET_FPS / 1000).toInt())
			}
			val count = minOf(maxFrames, wantTotal)
			val stride = maxOf(1, wantTotal / count)
			val dur = maxOf(MIN_FRAME_MS, (durationMs / count).toInt())
			val enc = DeltaEncoder(quality, keepAlpha)
			val t0 = SystemClock.elapsedRealtime()
			// Fixed keyOut seed (sampled once, background never moves).
			var keySeed: Int? = null
			var keySeeded = false
			var keyTol = KEY_TOLERANCE
			val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
			// Consecutive chunks (bounded memory: one chunk of full-res
			// Bitmaps alive at a time), striding to `count` frames.
			val chunk = 16
			var taken = 0
			// Absolute frame index where the trim window starts.
			val startBase = if (totalFrames > 0 && fileMs > 0) {
				(winStart * totalFrames / fileMs).toInt()
			} else {
				0
			}
			var start = startBase
			while (taken < count && start < startBase + wantTotal) {
				val bitmaps = try {
					retriever.getFramesAtIndex(start, minOf(chunk, startBase + wantTotal - start))
				} catch (_: Exception) {
					null
				}
				if (bitmaps.isNullOrEmpty()) {
					break
				}
				try {
					var i = (stride - (start - startBase) % stride) % stride
					while (i < bitmaps.size && taken < count) {
						val bmp = bitmaps[i]
						try {
							if (keyOut && !keySeeded) {
								keySeed = sampleKeyOutColor(bmp)
								aiSeedOf(bmp)?.let { keySeed = it.first; keyTol = it.second }
								keySeeded = true
							}
							enc.add(normalize(bmp, fitMode, edit, keyOut, keepAlpha, animSize, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift), dur)
							taken++
						} catch (_: Exception) {
							try {
								if (!bmp.isRecycled) bmp.recycle()
							} catch (_: Exception) {
							}
						}
						i += stride
					}
				} finally {
					for (b in bitmaps) {
						try {
							if (!b.isRecycled) b.recycle()
						} catch (_: Exception) {
						}
					}
				}
				start += bitmaps.size
				if (bitmaps.size < chunk) {
					break
				}
			}
			XLog.i("Indexed-sampled ${source.name}: kept=$taken in ${SystemClock.elapsedRealtime() - t0}ms")
		// Flush: without finish() the last frames never land in the list.
			return enc
		} catch (e: Exception) {
			XLog.w("Indexed sampling failed for ${source.name}: ${e.message}")
			return null
		} finally {
			try {
				retriever.release()
			} catch (_: Exception) {
			}
		}
	}

	private suspend fun sampleVideo(
		source: File,
		maxFrames: Int,
		fitMode: Int, edit: Utils.Edit,
		quality: Int,
		maxDurationMs: Long,
		keyOut: Boolean = false,
		keepAlpha: Boolean = false,
		animSize: Int = 512,
		autoCenter: Int = 0,
		keyOutAi: Boolean = false,
		trimStartMs: Long = 0,
		trimEndMs: Long = 0,
	): DeltaEncoder? {
		val mime = Utils.getMimeType(source)
		if (mime == "video/webm" || mime == "video/x-matroska") {
			XLog.i("Skipping direct sampling of ${source.name} ($mime): unreliable seeking, transcode first")
			return null
		}
		val probe = MediaMetadataRetriever()
		val metaMs: Long
		val fps: Float
		try {
			probe.setDataSource(source.absolutePath)
			metaMs = probe.extractMetadata(
				MediaMetadataRetriever.METADATA_KEY_DURATION,
			)?.toLongOrNull() ?: 0L
			if (metaMs <= 0) {
				XLog.w("No duration metadata in ${source.name}")
				return null
			}
			val srcFps = probe.extractMetadata(
				MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE,
			)?.toFloatOrNull()
			fps = (srcFps ?: TARGET_FPS.toFloat()).coerceIn(TARGET_FPS.toFloat(), MAX_ANIM_FPS.toFloat())
		} finally {
			try {
				probe.release()
			} catch (ignore: Exception) {
			}
		}
			val t0 = SystemClock.elapsedRealtime()
			// Trim window (inicio-fin): seek times below are offset by winStart.
			val (winStart, durationMs) = trimWindow(metaMs, maxDurationMs, trimStartMs, trimEndMs)
			val count = maxOf(2, (durationMs / 1000.0 * fps).toInt()).coerceAtMost(maxFrames)
			val lanes = 4
			val laneSize = (count + lanes - 1) / lanes
			val tR = SystemClock.elapsedRealtime()
			val raws = coroutineScope {
				(0 until count).chunked(laneSize).map { idxs ->
					async(Dispatchers.IO) {
						val r = MediaMetadataRetriever()
						try {
							r.setDataSource(source.absolutePath)
							idxs.map { i ->
								i to try {
									frameAt(r, winStart * 1000 + i * durationMs * 1000 / count)
								} catch (e: Exception) {
									null
								}
							}
						} finally {
							try {
								r.release()
							} catch (ignore: Exception) {
							}
						}
					}
				}.awaitAll().flatten()
			}
			val retrieveMs = SystemClock.elapsedRealtime() - tR
			var convertMs = 0L
			val enc = DeltaEncoder(quality, keepAlpha)
			var skipped = 0
			// Fixed keyOut seed (sampled once, background never moves).
			var keySeed: Int? = null
			var keySeeded = false
			var keyTol = KEY_TOLERANCE
			val fixedShift = if (autoCenter >= 3) floatArrayOf(Float.NaN, Float.NaN) else null
			for ((_, raw) in raws.sortedBy { it.first }) {
				if (raw == null) {
					skipped++
					continue
				}
				if (keyOut && !keySeeded) {
					keySeed = sampleKeyOutColor(raw)
					keySeeded = true
				}
				val tC = SystemClock.elapsedRealtime()
				val dur = maxOf(MIN_FRAME_MS, (durationMs / count).toInt())
				enc.add(normalize(raw, fitMode, edit, keyOut, keepAlpha, animSize, keySeed, keyOutTol = keyTol, autoCenter = autoCenter, fixedShift = fixedShift), dur)
				convertMs += SystemClock.elapsedRealtime() - tC
			}
			XLog.i("Sampled ${source.name}: meta=${metaMs}ms fps=$fps retrieve=${retrieveMs}ms frames=$count kept=${enc.frames.size} skipped=$skipped retrieve=${retrieveMs}ms convert=${convertMs}ms total=${SystemClock.elapsedRealtime() - t0}ms")
			if (enc.pendingSize < 2) {
				XLog.w("Fewer than 2 unique frames in ${source.name}, falling back")
				return null
			}
			return enc
	}

	private fun frameAt(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
		return if (Build.VERSION.SDK_INT >= 30) {
			retriever.getScaledFrameAtTime(
				timeUs,
				MediaMetadataRetriever.OPTION_CLOSEST,
				STICKER_SIZE,
				STICKER_SIZE,
			)
		} else {
			retriever.getFrameAtTime(
				timeUs,
				MediaMetadataRetriever.OPTION_CLOSEST,
			)
		}
	}

	/**
	 * Sample the uniform-background color once (most common corner color,
	 * 3-of-4 agreement required). Returns null when no uniform background
	 * is detected. The seed is taken from the FIRST frame of a conversion
	 * and reused for every frame: the background never moves, so
	 * re-detecting per frame only lets borderline tones flip the seed and
	 * makes the background blink back on random frames.
	 */
	internal fun sampleKeyOutColor(bitmap: Bitmap): Int? {
		val w = bitmap.width
		val h = bitmap.height
		val corners = intArrayOf(
			bitmap.getPixel(0, 0), bitmap.getPixel(w - 1, 0),
			bitmap.getPixel(0, h - 1), bitmap.getPixel(w - 1, h - 1),
		)
		val bg = corners.groupBy { it }.maxByOrNull { it.value.size }?.key ?: return null
		if (corners.count { colorNear(it, bg, KEY_TOLERANCE) } < 3) {
			return null
		}
		return bg
	}

	/**
	 * Turn a uniform background transparent by flood-filling from the four
	 * corners with a FIXED seed color (see [sampleKeyOutColor]). Pixels
	 * within [tol] of it that connect to a corner become
	 * transparent, plus interior holes: near-bg pixels NOT reached by the
	 * exterior flood are enclosed background showing through the subject
	 * (letter counters, gaps between limbs) and are cleared too.
	 * Runs in place on the (mutable) frame.
	 */
	internal fun keyOutUniformBackground(bitmap: Bitmap, bg: Int, tol: Int = KEY_TOLERANCE): Bitmap {
		val w = bitmap.width
		val h = bitmap.height
		val pixels = IntArray(w * h)
		bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
		val visited = BooleanArray(w * h)
		val clear = BooleanArray(w * h)
		val stack = ArrayList<Int>()
		for (cx in intArrayOf(0, w - 1)) {
			for (cy in intArrayOf(0, h - 1)) {
				if (colorNear(pixels[cy * w + cx], bg, tol)) {
					stack.add(cy * w + cx)
				}
			}
		}
		while (stack.isNotEmpty()) {
			val i = stack.removeAt(stack.size - 1)
			if (visited[i]) {
				continue
			}
			visited[i] = true
			if (!colorNear(pixels[i], bg, tol)) {
				continue
			}
			clear[i] = true
			val x = i % w
			val y = i / w
			if (x > 0) {
				stack.add(i - 1)
			}
			if (x < w - 1) {
				stack.add(i + 1)
			}
			if (y > 0) {
				stack.add(i - w)
			}
			if (y < h - 1) {
				stack.add(i + w)
			}
		}
		// Interior holes: near-bg pixels the exterior flood never reached
		// are enclosed background (see KDoc); clear them as well.
		for (i in pixels.indices) {
			if (!visited[i] && colorNear(pixels[i], bg, tol)) {
				clear[i] = true
			}
		}
		// Sanity guards: if the mask would erase almost everything (dark
		// subject on near-bg tones, e.g. dark skin on dark background) or
		// almost nothing (no real exterior background), the seed was wrong
		// — keep the frame untouched instead of destroying it.
		var cleared = 0
		var kr = 0L
		var kg = 0L
		var kb = 0L
		var kept = 0
		for (i in clear.indices) {
			if (clear[i]) {
				cleared++
			} else {
				val p = pixels[i]
				// Only opaque pixels count as subject; cleared-to-zero
				// and source-transparent pixels carry no color signal.
				if (p ushr 24 >= 128) {
					kr += (p shr 16 and 0xFF)
					kg += (p shr 8 and 0xFF)
					kb += (p and 0xFF)
					kept++
				}
			}
		}
		val frac = cleared.toFloat() / pixels.size
		// Chromatic distance between the kept subject and the background
		// seed: a real subject (orange fire on black) sits far from the
		// seed, while a false positive (dark skin on dark background)
		// sits near it. Large masks are only trusted with a distant
		// subject; tiny masks mean there was no real background at all.
		val dist = if (kept > 0) {
			abs(kr / kept - (bg shr 16 and 0xFF)) +
				abs(kg / kept - (bg shr 8 and 0xFF)) +
				abs(kb / kept - (bg and 0xFF))
		} else {
			0L
		}
		XLog.i("keyOut: seed=${Integer.toHexString(bg)} frac=$frac dist=$dist")
		if (frac < 0.01f || (frac > 0.85f && dist < 120)) {
			return bitmap
		}
		// Defringe choke: kept pixels hugging the seed color that touch
		// a cleared pixel are anti-aliased fringe. On a light chat
		// background they read as a dirty halo, so clear them too. The
		// 1.5x band only bites true fringe: a real subject tone (gray
		// Sonic vs black seed) sits far outside it and survives.
		val chokeTol = tol * 3 / 2
		for (i in pixels.indices) {
			if (!clear[i] && colorNear(pixels[i], bg, chokeTol)) {
				val x = i % w
				val y = i / w
				if ((x > 0 && clear[i - 1]) || (x < w - 1 && clear[i + 1]) ||
					(y > 0 && clear[i - w]) || (y < h - 1 && clear[i + w])
				) {
					clear[i] = true
				}
			}
		}
		for (i in pixels.indices) {
			if (clear[i]) {
				pixels[i] = 0
			}
		}
		bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
		return bitmap
	}

	/** Single-frame convenience: detect the seed and flood (static path). */
	internal fun keyOutUniformBackground(bitmap: Bitmap): Bitmap {
		val bg = sampleKeyOutColor(bitmap) ?: return bitmap
		return keyOutUniformBackground(bitmap, bg)
	}

	/**
	 * Pick the flood tolerance for this sticker: run the flood at each
	 * candidate on a mask-sized copy of the first frame and keep the one
	 * whose removed set best overlaps the AI mask background (IoU). A
	 * dark-on-dark sticker (gray Sonic on black) scores best at a tight
	 * tolerance that leaves the subject alone; a clean flat background
	 * scores best wide open. Deterministic per input, so no cache-key
	 * change is needed.
	 */
	private fun calibrateTolerance(frame: Bitmap, mask: FloatArray, seed: Int): Int {
		val s = AiMattor.MODEL_SIZE
		if (mask.size != s * s) return KEY_TOLERANCE
		var bgCount = 0
		for (m in mask) if (m < 0.5f) bgCount++
		if (bgCount == 0 || bgCount == mask.size) return KEY_TOLERANCE
		val small = Bitmap.createScaledBitmap(frame, s, s, true)
		try {
			var best = KEY_TOLERANCE
			var bestIou = -1f
			for (tol in intArrayOf(20, 40, 60, 90)) {
				val probe = small.copy(Bitmap.Config.ARGB_8888, true)
				keyOutUniformBackground(probe, seed, tol)
				val px = IntArray(s * s)
				probe.getPixels(px, 0, s, 0, 0, s, s)
				probe.recycle()
				var inter = 0
				var union = 0
				for (i in px.indices) {
					val cleared = px[i] ushr 24 < 128
					val mBg = mask[i] < 0.5f
					if (cleared && mBg) inter++
					if (cleared || mBg) union++
				}
				val iou = if (union > 0) inter.toFloat() / union else 0f
				if (iou > bestIou) {
					bestIou = iou
					best = tol
				}
			}
			XLog.i("keyOut: autoTol=" + best + " iou=" + bestIou)
			return best
		} finally {
			small.recycle()
		}
	}

	private fun colorNear(a: Int, b: Int, tolerance: Int): Boolean {
		if (a == b) {
			return true
		}
		val dr = abs((a shr 16 and 0xFF) - (b shr 16 and 0xFF))
		val dg = abs((a shr 8 and 0xFF) - (b shr 8 and 0xFF))
		val db = abs((a and 0xFF) - (b and 0xFF))
		val da = abs((a ushr 24) - (b ushr 24))
		return dr + dg + db + da * 2 <= tolerance
	}

	/**
	 * Scale to the sticker size on a fresh transparent canvas. The pixels are
	 * copied through a Canvas (never aliased): Bitmap.createBitmap(src, ...)
	 * subsets share the source's native buffer and break once the source is
	 * recycled, which crashed animated-WebP conversion for 512x512 sources.
	 * Takes ownership of [src] (recycled before returning).
	 *
	 * @param cover false (default): fit the whole image, transparent padding.
	 *              true: fill the square, cropping the overflow.
	 */
	/**
	 * Offset + auto-center shift on the finished 512 canvas. [offX]/[offY]
	 * nudge as a fraction of the canvas (-0.5..0.5). [autoCenter] moves the
	 * content box (see [Utils.contentBbox] — the subject after keyOut) to
	 * the canvas center first, then the nudge applies on top. No-op when
	 * all are default (avoids a full-frame copy on the hot path).
	 */
	private fun applyShift(frame: Bitmap, offX: Float, offY: Float, autoCenter: Int, fixedShift: FloatArray? = null): Bitmap {
		if (autoCenter == 0 && offX == 0f && offY == 0f) {
			return frame
		}
		val s = frame.width
		var dx = offX * s
		var dy = offY * s
		if (autoCenter == 1) {
			val box = Utils.contentBbox(frame)
			if (box != null) {
				dx += s / 2f - box.exactCenterX()
				dy += s / 2f - box.exactCenterY()
			}
		} else if (autoCenter == 2) {
			val c = Utils.contentCentroid(frame)
			if (c != null) {
				dx += s / 2f - c.first
				dy += s / 2f - c.second
			}
		} else if (autoCenter == 3 || autoCenter == 4) {
			// Fixed: measure once into the shared slot, reuse for every
			// frame. Per-frame recentering makes the subject swim inside
			// the canvas when the content box breathes.
			val f = fixedShift
			if (f == null) {
				return frame
			}
			if (f[0].isNaN()) {
				val cx: Float
				val cy: Float
				if (autoCenter == 3) {
					val box = Utils.contentBbox(frame)
					if (box == null) {
						cx = s / 2f
						cy = s / 2f
					} else {
						cx = box.exactCenterX()
						cy = box.exactCenterY()
					}
				} else {
					val c = Utils.contentCentroid(frame)
					if (c == null) {
						cx = s / 2f
						cy = s / 2f
					} else {
						cx = c.first
						cy = c.second
					}
				}
				f[0] = s / 2f - cx
				f[1] = s / 2f - cy
			}
			dx += f[0]
			dy += f[1]
		}
		if (dx == 0f && dy == 0f) {
			return frame
		}
		val out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
		Canvas(out).drawBitmap(frame, dx, dy, null)
		frame.recycle()
		return out
	}

	/** AI-derived background seed for one conversion: BiRefNet masks the
	 * first frame, the seed is the mean color of the masked background.
	 * Null when the model is missing or the mask shows no background
	 * (caller keeps its corner-sampled seed). */
	private fun aiSeedOf(frame: Bitmap): Pair<Int, Int>? {
		if (!AiMattor.isReady()) return null
		val mask = AiMattor.mask(frame) ?: return null
		val seed = AiMattor.seedFromMask(frame, mask) ?: return null
		val tol = calibrateTolerance(frame, mask, seed)
		XLog.i("keyOut AI seed=" + "%08x".format(seed) + " tol=" + tol)
		return seed to tol
	}

	private fun normalize(
		src: Bitmap,
		fitMode: Int, edit: Utils.Edit,
		keyOut: Boolean = false,
		keepAlpha: Boolean = false,
		animSize: Int = 512,
		keyOutBg: Int? = null,
		keyOutTol: Int = KEY_TOLERANCE,
		offX: Float = 0f,
		offY: Float = 0f,
		autoCenter: Int = 0,
		fixedShift: FloatArray? = null,
	): Bitmap {
		// Flatten ORIGINAL transparency first when keepAlpha is off, so
		// fitting padding added below stays transparent: padding is ours,
		// not the source's, and must never turn white.
		val opaqueSrc = if (!keepAlpha && Utils.hasTransparency(src)) {
			val f = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
			f.eraseColor(Color.WHITE)
			Canvas(f).drawBitmap(src, 0f, 0f, null)
			f
		} else {
			null
		}
		val fitSrc = opaqueSrc ?: src
		try {
			// Internal render size: smaller content on the same 512 canvas
			// compresses cheaper (more frames fit 500 KiB); the canvas stays
			// 512x512 as WhatsApp requires.
			val s = animSize.coerceIn(256, STICKER_SIZE)
			val step = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
			val (srcRect, dstRect) = Utils.objectFitRects(fitSrc.width, fitSrc.height, s, fitMode, edit)
			Canvas(step).drawBitmap(fitSrc, srcRect, dstRect, null)
			val out = if (s < STICKER_SIZE) {
				// Center the small render 1:1 on the 512 canvas. Never
				// stretch it: upscaling blurs edges into gradients that
				// cost VP8 more than the sharp pixels (measured: a 256
				// render stretched to 512 weighed MORE than native 512).
				val full = Bitmap.createBitmap(STICKER_SIZE, STICKER_SIZE, Bitmap.Config.ARGB_8888)
				val o = (STICKER_SIZE - s) / 2f
				Canvas(full).drawBitmap(step, o, o, null)
				step.recycle()
				full
			} else {
				step
			}
			if (keyOut) {
				// Fixed seed when the caller sampled one (animated path:
				// same background for every frame, no blinking); otherwise
				// detect per frame (static path).
				val keyed = if (keyOutBg != null) {
					keyOutUniformBackground(out, keyOutBg, keyOutTol)
				} else {
					keyOutUniformBackground(out)
				}
				return applyShift(keyed, offX, offY, autoCenter, fixedShift)
			}
			return applyShift(out, offX, offY, autoCenter, fixedShift)
		} finally {
			src.recycle()
			opaqueSrc?.recycle()
		}
	}














	// NOTE (build63): the hardware one-shot VP8 track lived here and was deleted.
	// Its output doubled when played on-device while framework software VP8
	// (Bitmap.compress WEBP_LOSSY in encodeFrame below) plays clean, so the
	// software track is now the only encoder.

	/**
	 * Frame collector: mapping-A accumulation (matches keep-all players)
	 * with source-style partial patches: unchanged regions travel as
	 * small ANMF deltas instead of full keys, so 60+ frames fit the
	 * 500 KiB budget at full cadence. A full keyframe goes out for the
	 * first frame, every FULL_EVERY frames, and whenever the changed
	 * box covers most of the canvas. Identical frames fold their
	 * duration into the previous frame. Takes ownership of every
	 * bitmap passed to [add].
	 */
	private class DeltaEncoder(var quality: Int, private val keepAlpha: Boolean) {
		val pendingSize: Int get() = pending.size
		val frames = ArrayList<Frame>()
		private var canvas: Bitmap? = null
		private var sinceKey = 0
		companion object {
			private const val FULL_EVERY = 15
			private const val FULL_AREA_FRAC = 0.95
			private const val MIN_PARTIAL_BYTES = 8 * 1024
		}

		private sealed interface PendingOp {
			class Full(val bitmap: Bitmap, val durationMs: Int) : PendingOp
			class Partial(val patch: Bitmap, val box: Rect, val src: Bitmap, val durationMs: Int) : PendingOp
		}

		// Frame encodes are the bulk of conversion time (65 x ~80 ms of
		// native VP8-lossy compress). add() only plans (sequential canvas
		// bookkeeping); finish() encodes every pending frame in parallel
		// and assembles in order. Sources stay alive until finish() so a
		// second wave can promote tiny partials to full keyframes.
		private val pending = ArrayList<PendingOp>()

		fun add(bitmap: Bitmap, durationMs: Int) {
			val current = canvas
			if (current == null) {
				pending.add(PendingOp.Full(bitmap, durationMs))
				canvas = bitmap
				sinceKey = 0
				return
			}
			val box = diffBox(current, bitmap)
			if (box == null) {
				// Exact duplicates fold their duration into the previous
				// frame. Deliberately exact-only: a 1%-area trial froze a
				// meme GIF (small-but-real changes folded away, 1 fps).
				// Budget-aware pruning is decimate()'s job, not the fold's.
				when (val prev = pending.lastOrNull()) {
					is PendingOp.Full -> pending[pending.size - 1] = PendingOp.Full(prev.bitmap, prev.durationMs + durationMs)
					is PendingOp.Partial -> pending[pending.size - 1] = PendingOp.Partial(prev.patch, prev.box, prev.src, prev.durationMs + durationMs)
					null -> { }
				}
				bitmap.recycle()
				return
			}
			// Forensics (build76): libwebp renders VP8-lossy PARTIAL frames at
			// 2x header coords (measured on 5 probes: y=114 renders at ~228;
			// init enforces 2y+h<=512) while FULL frames land exactly. Golden
			// stickers are all-full too. So every changed frame is a full
			// keyframe; diffBox stays as an identical/near-identical
			// folder (under 1% of the canvas). No drift risk: folds
			// compare against the fixed canvas, so accumulation
			// self-limits at the threshold.
			pending.add(PendingOp.Full(bitmap, durationMs))
			sinceKey = 0
			canvas = bitmap
		}

		// finish() encodes every pending frame and rebuilds [frames].
		// Pending bitmaps are RETAINED so the caller can retry softer or
		// decimate() without re-decoding the source. Call release() once
		// the output is written or dropped.
		suspend fun finish() {
			val tE = SystemClock.elapsedRealtime()
			frames.clear()
			val fullPayloads: List<Triple<ByteArray, String, ByteArray?>?>
			val partPayloads: List<Triple<ByteArray, String, ByteArray?>?>
			coroutineScope {
				fullPayloads = pending.map { op ->
					async(Dispatchers.Default) {
						if (op is PendingOp.Full) encodeFrame(op.bitmap, quality, keepAlpha) else null
					}
				}.awaitAll()
				partPayloads = pending.map { op ->
					async(Dispatchers.Default) {
						val result = if (op is PendingOp.Partial) encodeFrame(op.patch, quality, keepAlpha) else null
						if (op is PendingOp.Partial) op.patch.recycle()
						result
					}
				}.awaitAll()
			}
			// Assembly stays sequential so frame order is deterministic.
			// Forensics (build72): partials with tiny payloads (~6 KB for ~190K px)
			// break WebPAnimDecoder init and render blank in WhatsApp, even though
			// the payload decodes fine as a still. Small partials are promoted to
			// full keyframes in a second parallel wave over the kept sources.
			val slots = arrayOfNulls<Frame>(pending.size)
			val needFull = ArrayList<Int>()
			for ((idx, op) in pending.withIndex()) {
				when (op) {
					is PendingOp.Full -> fullPayloads[idx]?.let { (payload, tag, alpha) ->
						slots[idx] = Frame(payload, op.durationMs, tag, alpha = alpha)
					}
					is PendingOp.Partial -> {
						val part = partPayloads[idx]
						if (part != null && part.first.size >= MIN_PARTIAL_BYTES) {
							val (payload, tag, alpha) = part
							slots[idx] = Frame(payload, op.durationMs, tag, alpha = alpha, x = op.box.left, y = op.box.top, w = op.box.width(), h = op.box.height())
						} else {
							needFull.add(idx)
						}
					}
				}
			}
			if (needFull.isNotEmpty()) {
				val fulls: List<Triple<ByteArray, String, ByteArray?>?>
				coroutineScope {
					fulls = needFull.map { idx ->
						async(Dispatchers.Default) {
							encodeFrame((pending[idx] as PendingOp.Partial).src, quality, keepAlpha)
						}
					}.awaitAll()
				}
				for ((k, idx) in needFull.withIndex()) {
					fulls[k]?.let { (payload, tag, alpha) ->
						val op = pending[idx] as PendingOp.Partial
						slots[idx] = Frame(payload, op.durationMs, tag, alpha = alpha)
					}
				}
			}
			for (slot in slots) {
				if (slot != null) frames.add(slot)
			}
			XLog.i("finish(): encoded ${frames.size} frames in ${SystemClock.elapsedRealtime() - tE}ms")
		}

		// Content-aware decimation (variable fps): drops the frames cheapest
		// to remove (smallest change vs predecessor, frame 0 always kept
		// as anchor), merging each dropped duration into its kept
		// predecessor so timing is preserved. Replaces blind uniform
		// halving: motion stays where the pixels actually move. Stops at
		// [target] (floored at 6 frames); drops nothing once there.
		// Returns false when at the floor or nothing droppable remains.
		fun decimate(target: Int): Boolean {
			val floor = maxOf(target, 6)
			if (pending.any { it !is PendingOp.Full }) return false
			var progress = false
			while (pending.size > floor) {
				val fulls = pending.map { it as PendingOp.Full }
				val cost = IntArray(fulls.size) { Int.MAX_VALUE }
				for (i in 1 until fulls.size) {
					cost[i] = diffBox(fulls[i - 1].bitmap, fulls[i].bitmap)?.let { it.width() * it.height() } ?: 0
				}
				val dropped = BooleanArray(fulls.size)
				var remaining = pending.size
				for (j in (1 until fulls.size).sortedBy { cost[it] }) {
					if (remaining <= floor) break
					if (!dropped[j - 1] && (j + 1 >= fulls.size || !dropped[j + 1])) {
						dropped[j] = true
						remaining--
					}
				}
				if (!dropped.contains(true)) return progress
				val kept = ArrayList<PendingOp.Full>()
				for (i in fulls.indices) {
					if (dropped[i]) {
						val prev = kept[kept.size - 1]
						kept[kept.size - 1] = PendingOp.Full(prev.bitmap, prev.durationMs + fulls[i].durationMs)
						fulls[i].bitmap.recycle()
					} else {
						kept.add(fulls[i])
					}
				}
				val droppedIdx = dropped.indices.filter { dropped[it] }
				XLog.i("decimate: ${fulls.size} -> ${kept.size} frames, dropped=$droppedIdx, durations=${kept.joinToString(",") { it.durationMs.toString() }}")
				pending.clear()
				pending.addAll(kept)
				canvas = kept[kept.size - 1].bitmap
				progress = true
			}
			return progress
		}

		// Release retained source bitmaps once the output is written or dropped.
		fun release() {
			for (op in pending) {
				when (op) {
					is PendingOp.Full -> if (!op.bitmap.isRecycled) op.bitmap.recycle()
					is PendingOp.Partial -> if (!op.src.isRecycled) op.src.recycle()
				}
			}
			pending.clear()
			canvas = null
		}
	}

	/**
	 * Bounding box of changed pixels between two 512x512 frames, with a 2px
	 * margin and even dimensions (safe for the VP8 encoder). Null when the
	 * frames are (near-)identical: differences at or below [DIFF_THRESHOLD]
	 * per pixel are decoder noise, not motion.
	 */
	private fun diffBox(a: Bitmap, b: Bitmap): Rect? {
		val w = a.width
		val h = a.height
		if (w != b.width || h != b.height) {
			return Rect(0, 0, w, h)
		}
		val rowA = IntArray(w)
		val rowB = IntArray(w)
		var left = w
		var top = h
		var right = -1
		var bottom = -1
		var changed = 0
		for (y in 0 until h) {
			a.getPixels(rowA, 0, w, 0, y, w, 1)
			b.getPixels(rowB, 0, w, 0, y, w, 1)
			for (x in 0 until w) {
				val pa = rowA[x]
				val pb = rowB[x]
				if (pa == pb) {
					continue
				}
				val diff = abs((pa shr 16 and 0xFF) - (pb shr 16 and 0xFF)) +
					abs((pa shr 8 and 0xFF) - (pb shr 8 and 0xFF)) +
					abs((pa and 0xFF) - (pb and 0xFF)) +
					abs((pa ushr 24) - (pb ushr 24)) * 2
				if (diff > DIFF_THRESHOLD) {
					changed++
					if (x < left) left = x
					if (x > right) right = x
					if (y < top) top = y
					if (y > bottom) bottom = y
				}
			}
		}
		if (changed < 64) {
			return null
		}
		left = (left - 2).coerceAtLeast(0)
		top = (top - 2).coerceAtLeast(0)
		right = (right + 2).coerceAtMost(w - 1)
		bottom = (bottom + 2).coerceAtMost(h - 1)
		if ((right - left + 1) % 2 == 1) {
			if (right + 1 < w) right++ else left--
		}
		if ((bottom - top + 1) % 2 == 1) {
			if (bottom + 1 < h) bottom++ else top--
		}
		return Rect(left, top, right + 1, bottom + 1)
	}

	/**
	 * Compress one frame to WebP (lossy: small enough for smooth multi-frame
	 * stickers, and much faster than lossless) and strip the RIFF container,
	 * returning the raw VP8/VP8L payload, its chunk tag, and the optional ALPH
	 * (transparency) payload for ANMF embedding. Dropping ALPH renders
	 * transparent regions black, so it must travel with its frame.
	 */
	/** Sampled alpha scan: catches real transparency (bars, cutouts) without
	 * paying for a full 512x512 read on every opaque frame. */
	private fun hasTransparencyLocal(bitmap: Bitmap): Boolean {
		return Utils.hasTransparency(bitmap)
	}

	private fun encodeFrame(bitmap: Bitmap, quality: Int, keepAlpha: Boolean = false): Triple<ByteArray, String, ByteArray?>? {
		val format = if (Build.VERSION.SDK_INT >= 30) {
			Bitmap.CompressFormat.WEBP_LOSSY
		} else {
			@Suppress("DEPRECATION")
			Bitmap.CompressFormat.WEBP
		}
		val transparent = keepAlpha && Build.VERSION.SDK_INT >= 30 && Utils.hasTransparency(bitmap)
		if (transparent) {
			// Transparent frames: try platform lossy FIRST. Most devices emit
			// VP8 + ALPH here, which obeys the quality loop; lossless VP8L
			// ignores quality and ballooned photographic frames (~67 KiB each,
			// identical size at every quality step). Fall back to lossless
			// only when the platform drops the alpha plane.
			val lossy = ByteArrayOutputStream()
			if (bitmap.compress(format, quality, lossy)) {
				val still = stripToFrame(lossy.toByteArray())
				if (still != null && still.third != null) {
					return still
				}
			}
			val lossless = ByteArrayOutputStream()
			if (bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, lossless)) {
				return stripToFrame(lossless.toByteArray())
			}
			return null
		}
		val stream = ByteArrayOutputStream()
		if (!bitmap.compress(format, quality, stream)) {
			return null
		}
		return stripToFrame(stream.toByteArray())
	}

	/**
	 * A platform-encoded still WebP is a full RIFF file; locate the VP8/VP8L
	 * chunk and the optional ALPH chunk, returning (payload, tag, alpha).
	 */
	private fun stripToFrame(file: ByteArray): Triple<ByteArray, String, ByteArray?>? {
		if (file.size < 20 || file[0] != 'R'.code.toByte()) {
			return null
		}
		var offset = 12
		var guard = 0
		var frame: Pair<ByteArray, String>? = null
		var alpha: ByteArray? = null
		while (offset + 8 <= file.size && guard++ < 8) {
			val tag = String(file, offset, 4, Charsets.US_ASCII)
			val size = ByteBuffer.wrap(file, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
			if (size > 0 && offset + 8 + size <= file.size) {
				if ((tag == "VP8 " || tag == "VP8L") && frame == null) {
					frame = file.copyOfRange(offset + 8, offset + 8 + size) to tag
				} else if (tag == "ALPH" && alpha == null) {
					alpha = file.copyOfRange(offset + 8, offset + 8 + size)
				}
			}
			offset += 8 + size + (size and 1)
		}
		return frame?.let { Triple(it.first, it.second, alpha) }
	}

	/**
	 * Mux frame payloads into an animated WebP (VP8X + ANIM + ANMF).
	 * Frames are full-canvas keyframes or blended patches at (x, y),
	 * each shown for its own duration.
	 */
	private fun mux(frames: List<Frame>, speed: Float = 1f): ByteArray {
		val out = ByteArrayOutputStream()
		out.write("RIFF".toByteArray(Charsets.US_ASCII))
		writeU32(out, 0) // patched below
		out.write("WEBP".toByteArray(Charsets.US_ASCII))
		// VP8X: canvas 512x512. No EXIF (optional per spec; our
		// byte-copied EXIF was 1 byte off golden's and is one variable
		// less): animation bit always, alpha bit only for ALPH frames.
		writeChunkHeader(out, "VP8X", 10)
		var vp8x = 0x02
		if (frames.any { it.alpha != null }) {
			vp8x = vp8x or 0x10
		}
		out.write(vp8x)
		out.write(byteArrayOf(0, 0, 0))
		writeU24(out, STICKER_SIZE - 1)
		writeU24(out, STICKER_SIZE - 1)
		// ANIM: transparent background, loop forever
		writeChunkHeader(out, "ANIM", 6)
		out.write(byteArrayOf(0, 0, 0, 0))
		writeU16(out, 0)
		for (frame in frames) {
			val alpha = frame.alpha
			var dataSize = 8 + frame.payload.size + (frame.payload.size and 1)
			if (alpha != null) {
				dataSize += 8 + alpha.size + (alpha.size and 1)
			}
			writeChunkHeader(out, "ANMF", 16 + dataSize)
			writeU24(out, frame.x)
			writeU24(out, frame.y)
			writeU24(out, frame.w - 1)
			writeU24(out, frame.h - 1)
			writeU24(out, maxOf(MIN_FRAME_MS, (frame.durationMs / speed).toInt()))
			// Full opaque frames: 0x01 instead of golden's 0x03.
			// WhatsApp flickers white ghosts with 0x03 on our VP8 keys;
			// 0x01 changes the blend/dispose combo (exact bit assignment
			// aside, it behaves differently). Partial/alpha patches keep 0x02.
			val fullOpaque = frame.x == 0 && frame.y == 0 &&
				frame.w == STICKER_SIZE && frame.h == STICKER_SIZE &&
				frame.alpha == null
			out.write(if (fullOpaque) 0x01 else 0x02)
			// Sub-chunk order matters: libwebp's animation decoder only
			// accepts ALPH-before-VP8 (its own encoder emits that order);
			// VP8-then-ALPH opens as a still but fails as animation.
			if (alpha != null) {
				writeChunkHeader(out, "ALPH", alpha.size)
				out.write(alpha)
				if ((alpha.size and 1) == 1) {
					out.write(0)
				}
			}
			writeChunkHeader(out, frame.tag, frame.payload.size)
			out.write(frame.payload)
			if ((frame.payload.size and 1) == 1) {
				out.write(0)
			}
		}
			val bytes = out.toByteArray()
		ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size - 8)
		return bytes
	}

	private fun writeChunkHeader(out: ByteArrayOutputStream, tag: String, size: Int) {
		out.write(tag.toByteArray(Charsets.US_ASCII))
		writeU32(out, size)
	}

	private fun writeU16(out: ByteArrayOutputStream, value: Int) {
		out.write(value and 0xFF)
		out.write((value shr 8) and 0xFF)
	}

	private fun writeU24(out: ByteArrayOutputStream, value: Int) {
		out.write(value and 0xFF)
		out.write((value shr 8) and 0xFF)
		out.write((value shr 16) and 0xFF)
	}

	private fun writeU32(out: ByteArrayOutputStream, value: Int) {
		val buffer = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
		out.write(buffer.array())
	}
}
