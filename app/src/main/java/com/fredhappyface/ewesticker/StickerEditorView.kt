package com.fredhappyface.ewesticker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.fredhappyface.ewesticker.utilities.Utils

/**
 * Live sticker editor for the pre-send sheet. Draws the source frame on the
 * square canvas with the current [edit] and [fitMode] applied (same geometry
 * as the converter, via Utils.objectFitRects), so drags show instantly
 * without re-encoding.
 *
 * Drag: when zoomed (scale > 1) it pans the crop window; otherwise it moves
 * the content on the canvas. Each move reports [onEditChanged] with
 * done=false; the release reports done=true (caller re-encodes then).
 */
class StickerEditorView @JvmOverloads constructor(
	context: Context,
	attrs: AttributeSet? = null,
) : View(context, attrs) {
	private var source: Bitmap? = null
	private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
	private val guide = Paint().apply {
		style = Paint.Style.STROKE
		strokeWidth = 2f
		color = 0x66FFFFFF
	}
	private var lastX = 0f
	private var lastY = 0f

	var fitMode: Int = 0
		set(value) {
			field = value
			invalidate()
		}

	var edit: Utils.Edit = Utils.Edit.IDENTITY
		set(value) {
			field = value
			invalidate()
		}

	var onEditChanged: ((Utils.Edit, Boolean) -> Unit)? = null

	/** Source frame used for the live view (already downscaled by the caller). */
	fun setSource(bitmap: Bitmap?) {
		source = bitmap
		invalidate()
	}

	override fun onDraw(canvas: Canvas) {
		val side = minOf(width, height)
		if (side <= 0) return
		val left = (width - side) / 2f
		val top = (height - side) / 2f
		canvas.drawColor(Color.parseColor("#22222222"))
		val src = source
		if (src != null) {
			val (srcRect, dstRect) = Utils.objectFitRects(src.width, src.height, side, fitMode, edit)
			canvas.save()
			canvas.translate(left, top)
			canvas.clipRect(0f, 0f, side.toFloat(), side.toFloat())
			if (srcRect != null) {
				canvas.drawBitmap(src, Rect(srcRect), dstRect, paint)
			} else {
				canvas.drawBitmap(src, null, dstRect, paint)
			}
			canvas.restore()
		}
		canvas.drawRect(left, top, left + side, top + side, guide)
	}

	override fun onTouchEvent(event: MotionEvent): Boolean {
		val side = minOf(width, height).toFloat()
		if (side <= 0f) return false
		when (event.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				lastX = event.x
				lastY = event.y
				parent?.requestDisallowInterceptTouchEvent(true)
				return true
			}
			MotionEvent.ACTION_MOVE -> {
				val ddx = (event.x - lastX) / side
				val ddy = (event.y - lastY) / side
				lastX = event.x
				lastY = event.y
				edit = moved(edit, ddx, ddy)
				onEditChanged?.invoke(edit, false)
				return true
			}
			MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
				onEditChanged?.invoke(edit, true)
				return true
			}
		}
		return false
	}

	/** Pan the crop window (zoomed) or move the canvas content (not zoomed). */
	private fun moved(e: Utils.Edit, ddx: Float, ddy: Float): Utils.Edit {
		return if (e.scale > 1f) {
			// One canvas side spans 1/zoom of the source, so a drag of ddx
			// canvas-sides moves the crop center by ddx/zoom source-sides.
			val half = 0.5f / e.scale
			e.copy(
				cx = (e.cx - ddx / e.scale).coerceIn(half, 1f - half),
				cy = (e.cy - ddy / e.scale).coerceIn(half, 1f - half),
			)
		} else {
			e.copy(
				dx = (e.dx + ddx).coerceIn(-1f, 1f),
				dy = (e.dy + ddy).coerceIn(-1f, 1f),
			)
		}
	}

	companion object {
		/** Maps a SeekBar progress 0..100 to scale: 0..50 -> 0.25..1 (shrink), 50..100 -> 1..4 (zoom). */
		fun progressToScale(p: Int): Float {
			val c = p.coerceIn(0, 100)
			return if (c <= 50) 0.25f + c / 50f * 0.75f else 1f + (c - 50) / 50f * 3f
		}

		fun scaleToProgress(s: Float): Int {
			val c = s.coerceIn(0.25f, 4f)
			return if (c <= 1f) ((c - 0.25f) / 0.75f * 50f).toInt() else (50f + (c - 1f) / 3f * 50f).toInt()
		}
	}
}
