package com.fredhappyface.ewesticker.utilities

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.webkit.MimeTypeMap
import java.io.File

/** Class to provide utils that are shared across ewesticker. */
object Utils {
	/**
	 * Get the mimetype of a File
	 *
	 * @param file File file to get the mimetype of
	 * @return String? Return the mimetype or none if it cannot be determined
	 */
	fun getMimeType(file: File): String? {
		return MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension)
	}

	/**
	 * Return a MutableList of EweSticker Supported mimetypes
	 *
	 * @return MutableList of EweSticker Supported mimetypes
	 */
	fun getSupportedMimes(): MutableList<String> {
		return mutableListOf(
			"image/svg+xml",
			"image/gif",
			"image/png",
			"image/webp",
			"image/jpeg",
			"image/heif",
			"video/3gpp",
			"video/mp4",
			"video/x-matroska",
			"video/webm",
		)
	}

	/**
	 * CSS-style object-fit geometry on a square canvas of [dst] px.
	 * @param mode 0 contain (default), 1 cover, 2 fill (stretch),
	 * 3 none (natural size, centered, clips on overflow),
	 * 4 scale-down (contain, never upscale).
	 * @return source rect (null = whole image) plus destination rect.
	 */
	fun objectFitRects(srcW: Int, srcH: Int, dst: Int, mode: Int, edit: Edit = Edit.IDENTITY): Pair<Rect?, RectF> {
		if (edit.isIdentity) return fitRects(srcW, srcH, dst, mode)
		// Crop first: the edit picks a source window (zoom + center), the
		// object-fit mode then fits that window, and the canvas placement
		// scales/moves the result inside the square.
		val win = edit.window(srcW, srcH)
		val (sr, dr) = fitRects(win.width(), win.height(), dst, mode)
		val src = if (sr == null) {
			win
		} else {
			Rect(sr.left + win.left, sr.top + win.top, sr.right + win.left, sr.bottom + win.top)
		}
		return src to edit.place(dr, dst)
	}

	/**
	 * Per-sticker manual edit from the sheet editor, all normalized:
	 * [scale] 1 = fit as configured, >1 zooms into the source (crop),
	 * <1 shrinks the content on the canvas. [cx]/[cy] pick the crop center
	 * (0..1 of the source) when zoomed; [dx]/[dy] move the content on the
	 * canvas (fraction of the canvas) when not zoomed.
	 */
	data class Edit(
		val scale: Float = 1f,
		val cx: Float = 0.5f,
		val cy: Float = 0.5f,
		val dx: Float = 0f,
		val dy: Float = 0f,
	) {
		companion object {
			val IDENTITY = Edit()
		}

		val isIdentity: Boolean
			get() = scale == 1f && cx == 0.5f && cy == 0.5f && dx == 0f && dy == 0f

		/** Cache-key fragment. Empty for identity, so unedited stickers keep their existing cache names. */
		fun key(): String = if (isIdentity) "" else
			"e" + listOf(scale, cx, cy, dx, dy).joinToString("_") { "%.3f".format(java.util.Locale.US, it) }

		/** Source window in pixels: square-ish crop of size src/zoom centered on (cx, cy), clamped inside. */
		fun window(srcW: Int, srcH: Int): Rect {
			val zoom = scale.coerceAtLeast(1f)
			val ww = srcW / zoom
			val wh = srcH / zoom
			val l = (cx * srcW - ww / 2f).coerceIn(0f, srcW - ww)
			val t = (cy * srcH - wh / 2f).coerceIn(0f, srcH - wh)
			return Rect(l.toInt(), t.toInt(), (l + ww).toInt().coerceAtMost(srcW), (t + wh).toInt().coerceAtMost(srcH))
		}

		/** Canvas placement: shrink by [scale] (when <1) about the moved center. */
		fun place(dr: RectF, dst: Int): RectF {
			val size = scale.coerceAtMost(1f)
			val w = dr.width() * size
			val h = dr.height() * size
			val c = dst / 2f
			val cxp = c + dx * dst
			val cyp = c + dy * dst
			return RectF(cxp - w / 2f, cyp - h / 2f, cxp + w / 2f, cyp + h / 2f)
		}
	}

	private fun fitRects(srcW: Int, srcH: Int, dst: Int, mode: Int): Pair<Rect?, RectF> {
		val d = dst.toFloat()
		return when (mode) {
			1 -> {
				// Cover: fill the square, cropping the overflow.
				val scale = dst / minOf(srcW, srcH).toFloat()
				val sw = dst / scale
				val sh = dst / scale
				val sx = (srcW - sw) / 2f
				val sy = (srcH - sh) / 2f
				Rect(
					sx.toInt(),
					sy.toInt(),
					(sx + sw).toInt().coerceAtMost(srcW),
					(sy + sh).toInt().coerceAtMost(srcH),
				) to RectF(0f, 0f, d, d)
			}
			2 -> null to RectF(0f, 0f, d, d) // Fill: stretch.
			3 -> {
				// None: natural size, centered (clips on overflow).
				val l = (dst - srcW) / 2f
				val t = (dst - srcH) / 2f
				null to RectF(l, t, l + srcW, t + srcH)
			}
			4 -> {
				// Scale-down: contain, but never upscale small images.
				val scale = minOf(1f, dst / maxOf(srcW, srcH).toFloat())
				val dw = srcW * scale
				val dh = srcH * scale
				null to RectF((dst - dw) / 2f, (dst - dh) / 2f, (dst + dw) / 2f, (dst + dh) / 2f)
			}
			else -> {
				// Contain (default): whole image scaled to fill the canvas
				// on the binding axis, transparent padding on the other.
				// Unlike scale-down below, small sources upscale: CSS
				// contain fills; the quality/decimate loop absorbs the cost.
				val scale = dst / maxOf(srcW, srcH).toFloat()
				val dw = srcW * scale
				val dh = srcH * scale
				null to RectF((dst - dw) / 2f, (dst - dh) / 2f, (dst + dw) / 2f, (dst + dh) / 2f)
			}
		}
	}

	/**
	 * Content bounding box: smallest rect enclosing sampled opaque pixels
	 * (alpha >= 128). Null when (almost) nothing is opaque. Used by
	 * auto-center: after keyOut the box is the subject, not the canvas.
	 */
	fun contentBbox(bitmap: Bitmap): Rect? {
		val w = bitmap.width
		val h = bitmap.height
		var l = w
		var t = h
		var r = -1
		var b = -1
		val step = 4
		var y = 0
		while (y < h) {
			var x = 0
			while (x < w) {
				if ((bitmap.getPixel(x, y) ushr 24) >= 128) {
					if (x < l) {
						l = x
					}
					if (x > r) {
						r = x
					}
					if (y < t) {
						t = y
					}
					if (y > b) {
						b = y
					}
				}
				x += step
			}
			y += step
		}
		if (r < 0) {
			return null
		}
		return Rect(l, t, r + 1, b + 1)
	}

	/**
	 * Sampled centroid of opaque content: mean position of pixels with
	 * alpha >= 128. Unlike the bbox center, it follows visual mass, so
	 * off-center subjects (face at the top, caption below) center on the
	 * subject instead of the box middle.
	 */
	fun contentCentroid(bitmap: Bitmap): Pair<Float, Float>? {
		val w = bitmap.width
		val h = bitmap.height
		var sx = 0L
		var sy = 0L
		var n = 0L
		val step = 4
		var y = 0
		while (y < h) {
			var x = 0
			while (x < w) {
				if ((bitmap.getPixel(x, y) ushr 24) >= 128) {
					sx += x
					sy += y
					n++
				}
				x += step
			}
			y += step
		}
		if (n == 0L) {
			return null
		}
		return (sx.toFloat() / n) to (sy.toFloat() / n)
	}

	/**
	 * Sampled alpha scan: true if any sampled pixel is translucent.
	 * Catches real transparency (bars, cutouts) without a full read.
	 */
	fun hasTransparency(bitmap: Bitmap): Boolean {
		val w = bitmap.width
		val h = bitmap.height
		if (w <= 0 || h <= 0) {
			return false
		}
		val row = IntArray(w)
		var y = 0
		while (y < h) {
			bitmap.getPixels(row, 0, w, 0, y, w, 1)
			for (px in row) {
				if ((px ushr 24) < 255) {
					return true
				}
			}
			y += 4
		}
		return false
	}





}
