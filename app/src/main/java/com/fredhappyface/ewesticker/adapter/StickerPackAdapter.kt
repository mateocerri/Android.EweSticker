package com.fredhappyface.ewesticker.adapter

import android.os.Build
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.ViewGroup
import android.graphics.drawable.Animatable
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import coil.request.ImageRequest
import com.fredhappyface.ewesticker.R
import com.fredhappyface.ewesticker.utilities.AnimatedStickerEncoder
import com.fredhappyface.ewesticker.utilities.StickerClickListener
import com.fredhappyface.ewesticker.view.StickerPackViewHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

class StickerPackAdapter(
	private val iconSize: Int,
	private val stickers: Array<File>,
	private val listener: StickerClickListener,
	private val gestureDetector: GestureDetector,
	private val vibrate: Boolean,
) :

	RecyclerView.Adapter<StickerPackViewHolder>() {

	// Video thumbnails: encoded one at a time, off the main thread.
	private val thumbScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
	private val thumbSemaphore = Semaphore(1)

	override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StickerPackViewHolder {
		val itemView = LayoutInflater.from(parent.context)
			.inflate(R.layout.sticker_card, parent, false)
		return StickerPackViewHolder(itemView)
	}

	override fun onBindViewHolder(holder: StickerPackViewHolder, position: Int) {
		val stickerFile = stickers[position]
		holder.stickerThumbnail.layoutParams.height = iconSize
		holder.stickerThumbnail.layoutParams.width = iconSize
		holder.stickerThumbnail.tag = stickerFile
		bindThumbnail(holder, stickerFile)
		holder.stickerThumbnail.setOnClickListener {
			val file = it.tag as File
			if (vibrate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
				it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_PRESS)
			}
			listener.onStickerClicked(file)
		}
		holder.stickerThumbnail.setOnLongClickListener {
			val file = it.tag as File
			listener.onStickerLongClicked(file)
			return@setOnLongClickListener true
		}
		holder.stickerThumbnail.setOnTouchListener { _, event ->
			return@setOnTouchListener gestureDetector.onTouchEvent(event)
		}
	}

	/**
	 * Loads the thumbnail through Coil and starts it when it is animatable, so
	 * animated GIF/WebP stickers move in the grid instead of showing frame 0.
	 * The image loader decodes animated drawables (ImageDecoder on API 28+),
	 * sized to the thumbnail so the grid does not hold full 512px frames.
	 */
	private fun bindThumbnail(holder: StickerPackViewHolder, file: File) {
		val view = holder.stickerThumbnail
		holder.request?.dispose()
		view.setImageDrawable(null)
		if (file.extension.lowercase() in VIDEO_EXTENSIONS) {
			// Video has no animated decoder: encode a small animated WebP once (cached by the encoder).
			thumbScope.launch {
				val thumb = thumbSemaphore.withPermit {
					try {
						AnimatedStickerEncoder.toAnimatedSticker(
							internalDir = view.context.filesDir,
							source = file,
							animSize = THUMB_SIZE,
							sizeCapBytes = THUMB_BYTES,
							preferFps = true,
						)
					} catch (_: Exception) {
						null
					}
				}
				withContext(Dispatchers.Main) {
					if (thumb != null && view.tag == file) loadThumb(holder, file, thumb)
				}
			}
			return
		}
		loadThumb(holder, file, file)
	}

	private fun loadThumb(holder: StickerPackViewHolder, tagFile: File, source: File) {
		val view = holder.stickerThumbnail
		val request = ImageRequest.Builder(view.context)
			.data(source)
			.size(iconSize, iconSize)
			.target(onSuccess = { drawable ->
				// The view may have been recycled for another sticker meanwhile.
				if (view.tag == tagFile) {
					view.setImageDrawable(drawable)
					(drawable as? Animatable)?.start()
				}
			})
			.build()
		holder.request = view.context.imageLoader.enqueue(request)
	}

	override fun onViewRecycled(holder: StickerPackViewHolder) {
		holder.request?.dispose()
		holder.request = null
		(holder.stickerThumbnail.drawable as? Animatable)?.stop()
	}

	override fun getItemCount(): Int = stickers.size

	companion object {
		private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mkv", "3gp", "mov")
		private const val THUMB_SIZE = 160
		private const val THUMB_BYTES = 150_000
	}
}
