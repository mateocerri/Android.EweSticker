package com.fredhappyface.ewesticker.utilities

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import androidx.core.graphics.drawable.toBitmap
import coil.ImageLoader
import coil.request.ImageRequest
import com.elvishew.xlog.XLog
import java.io.File
import java.io.FileOutputStream

/**
 * Converts arbitrary image files into static WhatsApp stickers:
 * WebP, exactly 512x512, at most 100 KiB.
 */
object StickerConverter {
	const val STICKER_SIZE = 512
	const val MAX_STATIC_BYTES = 100 * 1024
	private const val DECODE_BOUND = 1024

	/**
	 * Fast path check: is this file already a compliant static sticker?
	 *
	 * @param file File to check
	 * @return true if the file is a 512x512 WebP of at most 100 KiB
	 */
	fun isCompliantStaticWebp(file: File): Boolean {
		if (file.extension.lowercase() != "webp" || file.length() > MAX_STATIC_BYTES) {
			return false
		}
		if (WebpProbe.isAnimated(file)) {
			return false
		}
		val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		BitmapFactory.decodeFile(file.absolutePath, bounds)
		return bounds.outWidth == STICKER_SIZE && bounds.outHeight == STICKER_SIZE
	}

	/**
	 * Convert any static image (png, jpeg, webp, heif, svg) into a compliant static sticker.
	 * Results are cached under __converted__ so each source file is converted once.
	 *
	 * @param context Context used by coil
	 * @param imageLoader Coil loader (handles svg/heif/webp decoding)
	 * @param internalDir App internal dir for the conversion cache
	 * @param source Source image file
	 * @return Converted WebP file, the source itself if already compliant, or null on failure
	 */
	suspend fun toStaticSticker(
		context: Context,
		imageLoader: ImageLoader,
		internalDir: File,
		source: File,
		keyOut: Boolean = false,
		fitModeOverride: Int? = null,
		edit: Utils.Edit = Utils.Edit.IDENTITY,
	): File? {
		// Compliant sources go as-is — unless keyOut is on, in which case
		// the background still has to be removed via the full pipeline.
		if (!keyOut && isCompliantStaticWebp(source)) {
			return source
		}
		if (source.extension.lowercase() == "webp" && WebpProbe.isAnimated(source)) {
			return null
		}
		val prefs = context.getSharedPreferences("backup_prefs", Context.MODE_PRIVATE)
		// Fit mode 0-4 (contain/cover/fill/none/scale-down); migrates the
		// old binary cropCover setting (cover = 1).
		val fitMode = fitModeOverride ?: prefs.getInt("objectFit", if (prefs.getBoolean("cropCover", false)) 1 else 0)
		val keepAlpha = prefs.getBoolean("keepAlpha", true)
		val outFile = File(internalDir, "__converted__/s${source.hashCode()}f${fitMode}${edit.key()}k${if (keyOut) 1 else 0}a${if (keepAlpha) 1 else 0}i${if (prefs.getBoolean("keyOutAi", false)) 1 else 0}.webp")
		if (outFile.exists() && isCompliantStaticWebp(outFile)) {
			return outFile
		}
		try {
			outFile.parentFile?.mkdirs()
			val request = ImageRequest.Builder(context)
				.data(source)
				.allowHardware(false)
				.size(DECODE_BOUND, DECODE_BOUND)
				.build()
			val drawable = imageLoader.execute(request).drawable
			if (drawable == null) {
				XLog.w("Could not decode ${source.name} for sticker conversion")
				return null
			}
			// Copy: toBitmap() may return coil's shared cached bitmap, which must
			// never be recycled (the grid may still be drawing it). The copy
			// is ours; fitOrCover takes ownership of it.
			var bitmap = drawable.toBitmap().copy(Bitmap.Config.ARGB_8888, false)
				?: return null
			if (bitmap.width <= 0 || bitmap.height <= 0) {
				return null
			}
			bitmap = fitOrCover(bitmap, fitMode, edit)
			if (keyOut) {
				val aiMask = if (prefs.getBoolean("keyOutAi", false) && AiMattor.isReady()) {
					AiMattor.mask(bitmap)
				} else {
					null
				}
				bitmap = if (aiMask != null) {
					AiMattor.applyMask(bitmap, aiMask)
				} else {
					AnimatedStickerEncoder.keyOutUniformBackground(bitmap)
				}
			}
			// Transparent statics keep their alpha via lossless VP8L when it
			// fits 100 KiB; otherwise the lossy loop below still applies.
			if (keepAlpha && Build.VERSION.SDK_INT >= 30 && Utils.hasTransparency(bitmap)) {
				FileOutputStream(outFile).use { stream ->
					bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, stream)
				}
				if (outFile.length() <= MAX_STATIC_BYTES) {
					XLog.i("Converted ${source.name} to transparent sticker (${outFile.length()} bytes, lossless)")
					return outFile
				}
			}
			val format = if (Build.VERSION.SDK_INT >= 30) {
				Bitmap.CompressFormat.WEBP_LOSSY
			} else {
				Bitmap.CompressFormat.WEBP
			}
			var quality = 90
			while (quality >= 10) {
				FileOutputStream(outFile).use { stream ->
					bitmap.compress(format, quality, stream)
				}
				if (outFile.length() <= MAX_STATIC_BYTES) {
					XLog.i("Converted ${source.name} to sticker (${outFile.length()} bytes, quality $quality)")
					return outFile
				}
				quality -= 10
			}
			XLog.w("Could not shrink ${source.name} to 100 KiB (smallest: ${outFile.length()} bytes)")
			outFile.delete()
			return null
		} catch (e: Exception) {
			XLog.e("Sticker conversion failed for ${source.name}", e)
			return null
		}
	}

	/**
	 * Scale to the sticker size on a fresh transparent canvas (Canvas copy,
	 * never an alias of the source). Takes ownership of [src].
	 */
	private fun fitOrCover(src: Bitmap, fitMode: Int, edit: Utils.Edit): Bitmap {
		val out = Bitmap.createBitmap(STICKER_SIZE, STICKER_SIZE, Bitmap.Config.ARGB_8888)
		val (srcRect, dstRect) = Utils.objectFitRects(src.width, src.height, STICKER_SIZE, fitMode, edit)
		Canvas(out).drawBitmap(src, srcRect, dstRect, null)
		src.recycle()
		return out
	}








}
