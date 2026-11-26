package com.fredhappyface.ewesticker.utilities

import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import coil.ImageLoader
import coil.request.ImageRequest
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private val sendLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

/**
 * The StickerSender Class used to contain all of the methods used for sending a sticker to an
 * InputConnection
 *
 * @property context: application baseContext
 * @property toaster: an instance of Toaster (used to store an error state for later reporting to the
 * user)
 * @property internalDir: the internal /stickers directory used when creating a compat sticker
 * @property currentInputConnection: the currentInputConnection. i.e. the input field that the
 * keyboard is going to send a sticker to
 * @property currentInputEditorInfo: currentInputEditorInfo. i.e. info on the input field that the
 * keyboard is going to send a sticker to
 * @property compatCache: used to track previous x converted compat stickers
 * @property imageLoader: coil imageLoader object used to convert a sticker file to a drawable ready
 * for writing to a compat sticker
 * @property isPngFallback: is a png fallback enabled
 */
class StickerSender(
	private val context: Context,
	private val toaster: Toaster,
	private val internalDir: File,
	private val currentInputConnection: InputConnection?,
	private val currentInputEditorInfo: EditorInfo?,
	private val compatCache: Cache,
	private val imageLoader: ImageLoader,
	private val isPngFallback: Boolean,
) {

	private val supportedMimes = this.currentInputEditorInfo?.contentMimeTypes ?: emptyArray()
	private val packageName = this.currentInputEditorInfo?.packageName

	init {
		XLog.i("Connecting to $packageName which supports [${supportedMimes.joinToString(", ")}]")
	}

	/**
	 * Wrapper function to display a toast message to the user
	 *
	 * @param message String
	 */
	private fun showToast(message: String) {
		CoroutineScope(Dispatchers.Main).launch {
			toaster.toast(message)
		}
	}

	/**
	 * In the event that a mimetype is unsupported by a InputConnectionCompat (looking at you,
	 * Signal) create a temporary png and send that. In the event that png is not supported, alert
	 * the user.
	 *
	 * @param file: File
	 */
	private suspend fun createCompatSticker(file: File): File? {
		val compatStickerName = file.hashCode().toString()
		val compatSticker = File(internalDir, "__compatSticker__/$compatStickerName.png")

		if (!compatSticker.exists()) {
			XLog.i("Create a fallback png sticker '__compatSticker__/$compatStickerName.png'")

			compatSticker.parentFile?.mkdirs()
			try {
				val request = ImageRequest.Builder(context)
					.data(file)
					.target { result ->
						val bitmap = result.toBitmap()
						bitmap.compress(
							Bitmap.CompressFormat.PNG,
							90,
							FileOutputStream(compatSticker),
						)
					}
					.build()
				imageLoader.execute(request)
			} catch (ignore: IOException) {
				showToast(context.getString(R.string.fallback_041))
				return null
			}
		}

		compatCache.add(compatStickerName)?.let {
			File(internalDir, "__compatSticker__/$it.png").delete()
		}

		return compatSticker
	}

	/**
	 * Main method to send a sticker to an InputConnectionCompat, this attempts to send via the happy path (assuming the
	 * InputConnectionCompat supports the stickers mime type. Otherwise attempts falling back to png, and then finally if that fails,
	 * opening a share sheet
	 */
	/**
	 * Per-send overrides for the pre-send sheet (long-press on a sticker).
	 * Every field null means "use the stored setting / last value". The
	 * sheet persists the effective values back to backup_prefs so the next
	 * tap remembers them.
	 * preset: 0 WhatsApp (.wasticker direct, GIF dialog),
	 * 1 Telegram (plain webp, 512 KB cap).
	 * autoCenter: 0 off, 1 bbox, 2 centroid, 3 fixed box, 4 fixed centroid.
	 */
	data class StickerOpts(
		val fitMode: Int? = null,
		val keyOut: Boolean? = null,
		val keyOutAi: Boolean? = null,
		val keepAlpha: Boolean? = null,
		val direct: Boolean? = null,
		val trimStartMs: Long? = null,
		val trimEndMs: Long? = null,
		val autoCenter: Int? = null,
		val speed: Float? = null,
		val preset: Int? = null,
		val preferFps: Boolean? = null,
		val sizeCapBytes: Int? = null,
		val animSize: Int? = null,
		val edit: Utils.Edit? = null,
		val fromSheet: Boolean = false,
	)


	/**
	 * Fully-resolved send parameters: every StickerOpts override applied
	 * over the stored backup_prefs. Both the send path and the pre-send
	 * sheet preview resolve through here so they can never disagree.
	 */
	data class Eff(
		val direct: Boolean,
		val fitMode: Int,
		val edit: Utils.Edit,
		val keepAlpha: Boolean,
		val animSize: Int,
		val sizeCapBytes: Int,
		val preferFps: Boolean,
		val keyOut: Boolean,
		val keyOutAi: Boolean,
		val trimStartMs: Long,
		val trimEndMs: Long,
		val preset: Int,
		val autoCenter: Int,
		val speed: Float,
		val fromSheet: Boolean,
	)

	private fun effective(opts: StickerOpts?): Eff {
		val prefs = context.getSharedPreferences("backup_prefs", Context.MODE_PRIVATE)
		return Eff(
			direct = opts?.direct
				?: prefs.getBoolean("directSend", true),
			fitMode = opts?.fitMode
				?: prefs.getInt("objectFit", if (prefs.getBoolean("cropCover", false)) 1 else 0),
			edit = opts?.edit ?: Utils.Edit.IDENTITY,
			keepAlpha = opts?.keepAlpha ?: prefs.getBoolean("keepAlpha", true),
			animSize = (opts?.animSize ?: prefs.getInt("animSize", 512)).coerceIn(256, 512),
			sizeCapBytes = (opts?.sizeCapBytes ?: when (prefs.getInt("sizeCap", 0)) {
				1 -> 1_000_000
				2 -> Int.MAX_VALUE
				else -> 500_000
			}).let { if ((opts?.preset ?: prefs.getInt("preset", 0)) == 1) it.coerceAtMost(512_000) else it },
			preferFps = opts?.preferFps ?: prefs.getBoolean("preferFps", true),
			keyOut = opts?.keyOut ?: prefs.getBoolean("keyOutBackground", false),
			keyOutAi = opts?.keyOutAi ?: prefs.getBoolean("keyOutAi", false),
			trimStartMs = opts?.trimStartMs ?: prefs.getInt("trimStartMs", 0).toLong(),
			trimEndMs = opts?.trimEndMs ?: prefs.getInt("trimEndMs", 0).toLong(),
			preset = opts?.preset ?: prefs.getInt("preset", 0),
			autoCenter = opts?.autoCenter ?: prefs.getInt("autoCenter", 0),
			speed = opts?.speed ?: prefs.getFloat("playSpeed", 1f),
			fromSheet = opts?.fromSheet ?: false,
		)
	}

	/**
	 * Preview result for the pre-send sheet: the exact file that would
	 * be committed, plus what the sheet shows next to it.
	 */
	data class Preview(
		val file: File,
		val mime: String,
		val bytes: Long,
		val frames: Int,
		val durationMs: Long,
	)

	fun sendSticker(file: File, opts: StickerOpts? = null) {
		// Duplicate taps while a send is in flight (e.g. slow video
		// conversions) are dropped: conversions are cached, so the next tap
		// after completion is instant, and this avoids melting the phone
		// with parallel transcodes plus sending the sticker N times.
		val lock = sendLocks.getOrPut(file.absolutePath) { kotlinx.coroutines.sync.Mutex() }
		if (!lock.tryLock()) {
			XLog.i("Send already in progress for ${file.name}, ignoring duplicate tap")
			return
		}
		try {
			sendStickerLocked(file, opts)
		} finally {
			lock.unlock()
		}
	}

	/**
	 * Preview twin of sendStickerLocked: runs the exact same branch
	 * decisions (via effective()) but returns the file that WOULD be
	 * committed instead of committing it. The pre-send sheet shows
	 * these real bytes so there are no surprises in chat.
	 * Must be called off the main thread (decodes + encodes).
	 */
	suspend fun previewSticker(file: File, opts: StickerOpts? = null): Preview? {
		val eff = effective(opts)
		val stickerType = Utils.getMimeType(file) ?: "__unknown__"
		val animatedWebp = stickerType == "image/webp" && WebpProbe.isAnimated(file)
		val label = stickerLabel(eff.preset)
		val forceConvert = eff.direct && label != null &&
			(stickerType.startsWith("image/") || stickerType.startsWith("video/"))
		if (!eff.fromSheet && !forceConvert && stickerType != "image/svg+xml" &&
			(stickerType == "image/gif" || stickerType == "image/webp" ||
				stickerType.startsWith("video/")) &&
			(stickerType in supportedMimes ||
				"image/*" in supportedMimes && stickerType.startsWith("image/") ||
				"video/*" in supportedMimes && stickerType.startsWith("video/"))
		) {
			return Preview(file, stickerType, file.length(), -1, -1)
		}
		if (stickerType == "image/gif" && !eff.direct &&
			(stickerType in supportedMimes || "image/*" in supportedMimes)
		) {
			// Sheet flow: honor trim/speed/fit/keyOut by re-encoding to GIF
			// (WhatsApp dialog converts it) instead of passing through.
			if (eff.fromSheet) {
				val gif = GifEncoder.encodeGif(file, internalDir, eff.fitMode, eff.edit, eff.keyOut, eff.trimStartMs, eff.trimEndMs, eff.keyOutAi, eff.autoCenter, eff.speed, eff.keepAlpha)
				if (gif != null) {
					return Preview(gif, "image/gif", gif.length(), -1, -1)
				}
			}
			return Preview(file, stickerType, file.length(), -1, -1)
		}
		if (!forceConvert && stickerType.startsWith("video/") &&
			"video/x.looping_mp4" in supportedMimes
		) {
			val gif = GifEncoder.encodeVideo(
				file, internalDir, eff.fitMode, eff.edit, eff.keyOut,
				eff.trimStartMs, eff.trimEndMs, eff.keyOutAi, eff.autoCenter, eff.speed, eff.keepAlpha,
			)
			if (gif != null) {
				return Preview(gif, "image/gif", gif.length(), -1, -1)
			}
			return Preview(file, "video/x.looping_mp4", file.length(), -1, -1)
		}
		if (animatedWebp && !eff.direct) {
			val gif = GifEncoder.encode(
				file, internalDir, eff.fitMode, eff.edit, eff.keyOut, eff.trimStartMs, eff.trimEndMs, eff.keyOutAi, eff.autoCenter, eff.speed, eff.keepAlpha,
			)
			if (gif != null) {
				return Preview(gif, "image/gif", gif.length(), -1, -1)
			}
		}
		if (stickerType == "image/gif" ||
			stickerType.startsWith("video/") || animatedWebp
		) {
			val sticker = AnimatedStickerEncoder.toAnimatedSticker(
				internalDir, file, eff.fitMode, eff.edit, eff.preferFps, eff.keyOut,
				eff.keepAlpha, eff.animSize, eff.sizeCapBytes,
				eff.trimStartMs, eff.trimEndMs, eff.autoCenter, eff.speed,
			)
			if (sticker != null && label != null) {
				val (n, ms) = WebpProbe.frames(sticker)
				return Preview(sticker, label, sticker.length(), n, ms)
			}
			if (animatedWebp) {
				val static = StickerConverter.toStaticSticker(
					context, imageLoader, internalDir, file, eff.keyOut, eff.fitMode, eff.edit
				)
				if (static != null && label != null) {
					return Preview(static, label, static.length(), 1, 0)
				}
				return Preview(file, stickerType, file.length(), -1, -1)
			}
			if (stickerType.startsWith("video/")) {
				val looping = VideoTranscoder.toLoopingMp4(context, internalDir, file)
				val viaLoop = if (looping != null) {
					AnimatedStickerEncoder.toAnimatedSticker(
						internalDir, looping, eff.fitMode, eff.edit, eff.preferFps, eff.keyOut,
						eff.keepAlpha, eff.animSize, eff.sizeCapBytes,
						eff.trimStartMs, eff.trimEndMs, eff.autoCenter, eff.speed,
					)
				} else {
					null
				}
				if (viaLoop != null && label != null) {
					val (n, ms) = WebpProbe.frames(viaLoop)
					return Preview(viaLoop, label, viaLoop.length(), n, ms)
				}
				if (looping != null && "video/x.looping_mp4" in supportedMimes) {
					return Preview(looping, "video/x.looping_mp4", looping.length(), -1, -1)
				}
				val static = StickerConverter.toStaticSticker(
					context, imageLoader, internalDir, file, eff.keyOut, eff.fitMode, eff.edit
				)
				if (static != null && label != null) {
					return Preview(static, label, static.length(), 1, 0)
				}
				return Preview(file, stickerType, file.length(), -1, -1)
			}
			if (label != null) {
				val static = StickerConverter.toStaticSticker(
					context, imageLoader, internalDir, file, eff.keyOut, eff.fitMode, eff.edit
				)
				if (static != null) {
					return Preview(static, label, static.length(), 1, 0)
				}
			}
			return Preview(file, stickerType, file.length(), -1, -1)
		}
		if (stickerType.startsWith("image/")) {
			// Static images: same call as the send path below, so the
			// sheet previews exactly what a quick tap would send.
			val static = StickerConverter.toStaticSticker(
				context, imageLoader, internalDir, file, eff.keyOut, eff.fitMode, eff.edit
			)
			if (static != null && label != null) {
				return Preview(static, label, static.length(), 1, 0)
			}
			return Preview(file, stickerType, file.length(), -1, -1)
		}
		return null
	}

	private fun sendStickerLocked(file: File, opts: StickerOpts? = null) {
		val stickerType = Utils.getMimeType(file) ?: "__unknown__"

		// Static images are converted to spec-compliant stickers (512x512 WebP)
		// so that apps like WhatsApp render them as stickers instead of plain images.
		// Animated WebP takes the animated route below instead of just its first frame.
		val animatedWebp = stickerType == "image/webp" && WebpProbe.isAnimated(file)
		// "Direct send" mode (configurable in the app settings, default on):
		// convert everything to a supported sticker format instead of sending
		// originals. With it off, accepted originals go as-is (WhatsApp shows
		// its sticker dialog for GIFs) and only unsupported files convert.
val eff = effective(opts)
		val direct = eff.direct
		val fitMode = eff.fitMode
		val edit = eff.edit
		val keepAlpha = eff.keepAlpha
		val animSize = eff.animSize
		val sizeCapBytes = eff.sizeCapBytes
		val preferFps = eff.preferFps
		val keyOut = eff.keyOut
		val trimStartMs = eff.trimStartMs
		val trimEndMs = eff.trimEndMs
		val preset = eff.preset
		val autoCenter = eff.autoCenter
		val speed = eff.speed
		val forceConvert = direct && stickerLabel(preset) != null &&
			(stickerType.startsWith("image/") || stickerType.startsWith("video/"))
		if (!eff.fromSheet && !forceConvert && stickerType != "image/svg+xml" &&
			(stickerType == "image/gif" || stickerType == "image/webp" ||
				stickerType.startsWith("video/")) &&
			(stickerType in supportedMimes ||
				"image/*" in supportedMimes && stickerType.startsWith("image/") ||
				"video/*" in supportedMimes && stickerType.startsWith("video/"))
		) {
			sendOriginal(stickerType, file)
			return
		}
		// Looping-video targets (WhatsApp declares video/x.looping_mp4): in
		// dialog mode offer the original container under the looping label.
		// In direct mode videos go through the converter below instead.
		// GIFs: in dialog mode the original goes as-is (WhatsApp's own dialog
		// converts it reliably); in direct mode GIFs convert below.
		if (stickerType == "image/gif" && !direct &&
			(stickerType in supportedMimes || "image/*" in supportedMimes)
		) {
			if (eff.fromSheet) {
				val gif = GifEncoder.encodeGif(file, internalDir, fitMode, edit, keyOut, trimStartMs, trimEndMs, eff.keyOutAi, autoCenter, speed, eff.keepAlpha)
				if (gif != null) {
					sendOriginal("image/gif", gif)
					return
				}
			}
			sendOriginal(stickerType, file)
			return
		}
		if (!forceConvert && stickerType.startsWith("video/") && "video/x.looping_mp4" in supportedMimes) {
			// Dialog mode: videos -> GIF so WhatsApp shows its sticker
			// dialog (raw videos land as video, no dialog). Falls back to
			// the looping MP4 original when the GIF can't be built.
			CoroutineScope(Dispatchers.IO).launch {
				val gif = GifEncoder.encodeVideo(file, internalDir, fitMode, edit, keyOut, trimStartMs, trimEndMs, eff.keyOutAi, autoCenter, speed, eff.keepAlpha)
				if (gif != null) {
					sendOriginal("image/gif", gif)
					return@launch
				}
				if (!doCommitContent("video/x.looping_mp4", file)) {
					CoroutineScope(Dispatchers.Main).launch {
						doFallbackCommitContent("video/x.looping_mp4", file)
					}
				}
			}
			return
		}
		if (animatedWebp && !direct) {
			// Dialog mode: animated WebP -> GIF so WhatsApp shows its own
			// sticker dialog (the proven animated path) instead of a direct
			// send. Falls through to the converter below on failure.
			val gif = GifEncoder.encode(file, internalDir, fitMode, edit, keyOut, trimStartMs, trimEndMs, eff.keyOutAi, autoCenter, speed, eff.keepAlpha)
			if (gif != null) {
				sendOriginal("image/gif", gif)
				return
			}
		}
		if (stickerType == "image/gif" || stickerType.startsWith("video/") || animatedWebp) {
			CoroutineScope(Dispatchers.IO).launch {
				val sticker = AnimatedStickerEncoder.toAnimatedSticker(internalDir, file, fitMode, edit, preferFps, keyOut, keepAlpha, animSize, sizeCapBytes, trimStartMs, trimEndMs, autoCenter, speed, eff.keyOutAi)
				val label = stickerLabel(preset)
				if (sticker != null && label != null) {
					if (!doCommitContent(label, sticker)) {
						CoroutineScope(Dispatchers.Main).launch {
							doFallbackCommitContent(label, sticker)
						}
					}
				} else if (animatedWebp) {
					// Oversized/undecodable animated WebP: fall back to a static
					// sticker of its first frame instead of a plain image.
					val static = StickerConverter.toStaticSticker(context, imageLoader, internalDir, file, keyOut, fitMode, edit)
					val staticLabel = stickerLabel(preset)
					if (static != null && staticLabel != null) {
						if (!doCommitContent(staticLabel, static)) {
							CoroutineScope(Dispatchers.Main).launch {
								doFallbackCommitContent(staticLabel, static)
							}
						}
					} else {
						sendOriginal(stickerType, file)
					}
				} else if (stickerType.startsWith("video/")) {
					// Our mux failed: transcode to a looping MP4 (H.264, muted,
					// max 6 s), then sample THAT into an animated sticker (the
					// transcoded file seeks reliably, unlike webm/mkv sources).
					// Only if that fails too, send the MP4 itself or a static.
					val looping = VideoTranscoder.toLoopingMp4(context, internalDir, file)
					val viaLoop = if (looping != null) {
						AnimatedStickerEncoder.toAnimatedSticker(internalDir, looping, fitMode, edit, preferFps, keyOut, keepAlpha, animSize, sizeCapBytes, trimStartMs, trimEndMs, autoCenter, speed, eff.keyOutAi)
					} else {
						null
					}
					val loopLabel = stickerLabel(preset)
					if (viaLoop != null && loopLabel != null) {
						if (!doCommitContent(loopLabel, viaLoop)) {
							CoroutineScope(Dispatchers.Main).launch {
								doFallbackCommitContent(loopLabel, viaLoop)
							}
						}
					} else if (looping != null && "video/x.looping_mp4" in supportedMimes) {
						if (!doCommitContent("video/x.looping_mp4", looping)) {
							CoroutineScope(Dispatchers.Main).launch {
								doFallbackCommitContent("video/x.looping_mp4", looping)
							}
						}
					} else {
						val static = StickerConverter.toStaticSticker(context, imageLoader, internalDir, file, keyOut, fitMode, edit)
						val staticLabel = stickerLabel(preset)
						if (static != null && staticLabel != null) {
							if (!doCommitContent(staticLabel, static)) {
								CoroutineScope(Dispatchers.Main).launch {
									doFallbackCommitContent(staticLabel, static)
								}
							}
						} else {
							sendOriginal(stickerType, file)
						}
					}
				} else {
					// Single-frame or undecodable GIF: in direct mode fall back
					// to a static sticker instead of the original (dialog mode
					// keeps the original so WhatsApp shows its dialog).
					val lbl = stickerLabel(preset)
					if (direct && lbl != null) {
						val static = StickerConverter.toStaticSticker(context, imageLoader, internalDir, file, keyOut, fitMode, edit)
						if (static != null) {
							if (!doCommitContent(lbl, static)) {
								CoroutineScope(Dispatchers.Main).launch {
									doFallbackCommitContent(lbl, static)
								}
							}
						} else {
							sendOriginal(stickerType, file)
						}
					} else {
						sendOriginal(stickerType, file)
					}
				}
			}
			return
		}
		if (stickerType.startsWith("image/")) {
			CoroutineScope(Dispatchers.IO).launch {
				val sticker = StickerConverter.toStaticSticker(context, imageLoader, internalDir, file, keyOut, fitMode, edit)
				val label = stickerLabel(preset)
				if (sticker != null && label != null) {
					if (!doCommitContent(label, sticker)) {
						CoroutineScope(Dispatchers.Main).launch {
							doFallbackCommitContent(label, sticker)
						}
					}
				} else {
					sendOriginal(stickerType, file)
				}
			}
			return
		}
		sendOriginal(stickerType, file)
	}

	private fun webpSupported() = "image/webp" in supportedMimes || "image/*" in supportedMimes

	/**
	 * Resolve the MIME label to commit converted sticker WebP bytes with.
	 * WhatsApp negotiates keyboard stickers as image/webp.wasticker, other apps
	 * may accept plain image/webp.
	 */
	private fun stickerLabel(preset: Int = 0): String? {
		if (preset == 0 && "image/webp.wasticker" in supportedMimes) {
			return "image/webp.wasticker"
		}
		if (webpSupported()) {
			return "image/webp"
		}
		return null
	}

	private fun sendOriginal(stickerType: String, file: File) {

		// Try and only send as is if the app explicitly supports it
		// Note: Many apps do not support svg, so send as png regardless!
		if ((stickerType in supportedMimes
				|| "image/*" in supportedMimes && stickerType.startsWith("image/")
				|| "video/*" in supportedMimes && stickerType.startsWith("video/"))
			&& stickerType != "image/svg+xml"
		) {
			if (!doCommitContent(stickerType, file)) {
				CoroutineScope(Dispatchers.Main).launch {
					doFallbackCommitContent(stickerType, file)
				}
			}
		} else {
			CoroutineScope(Dispatchers.Main).launch {
				doFallbackCommitContent(stickerType, file)
			}
		}

	}

	/**
	 * Called by sendSticker. Send a sticker file to a InputConnectionCompat
	 *
	 * @param mimeType String
	 * @param file File
	 * @return success Boolean
	 */
	private fun doCommitContent(mimeType: String, file: File): Boolean {
		XLog.i("Sending ${file.name} ($mimeType) to ${this.packageName}")
		val uri = FileProvider.getUriForFile(
			context,
			"com.stickerboard.app.inputcontent",
			file,
		)
		// Explicit durable grant. The framework grant attached to commitContent
		// (INPUT_CONTENT_GRANT_READ_URI_PERMISSION below) proves unreliable for
		// slow multi-second conversions: WhatsApp reads seconds after commit
		// and hits SecurityException without this (only __converted__ animated
		// files were ever denied; fast statics/originals always passed).
		try {
			context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
		} catch (e: Exception) {
			XLog.w("grantUriPermission failed for $packageName", e)
		}
		val inputContentInfoCompat = InputContentInfoCompat(
			uri,
			ClipDescription(file.name, arrayOf(mimeType)),
			null,
		)

		if (currentInputConnection != null && currentInputEditorInfo != null) {

			return InputConnectionCompat.commitContent(
				currentInputConnection,
				currentInputEditorInfo,
				inputContentInfoCompat,
				InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
				null,
			)
		}
		return false
	}

	/**
	 * Called by sendSticker. Otherwise attempts falling back to png, and then finally if that fails, opening a
	 * share sheet to send the sticker
	 *
	 * @param mimeType String
	 * @param file File
	 */
	private suspend fun doFallbackCommitContent(mimeType: String, file: File) {

		if (isPngFallback && ("image/png" in supportedMimes || "image/*" in supportedMimes)) {
			val compatSticker = createCompatSticker(file)
			if (compatSticker != null) {
				if (!doCommitContent("image/png", compatSticker)) {
					openShareSheet(mimeType, file)
				}
				return
			}
		}
		openShareSheet(mimeType, file)

	}

	/**
	 * Called by doFallbackCommitContent. Opens a share sheet to send the sticker
	 *
	 * @param mimeType String
	 * @param file File
	 */
	private fun openShareSheet(mimeType: String, file: File) {
		XLog.i("$packageName reports that is doesn't support png over its InputConnectionCompat, so open a share sheet")
		val uri = FileProvider.getUriForFile(
			context,
			"com.stickerboard.app.inputcontent",
			file,
		)

		val shareIntent = Intent().apply {
			action = Intent.ACTION_SEND
			putExtra(Intent.EXTRA_STREAM, uri)
			type = mimeType
		}

		shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		shareIntent.setPackage(packageName)

		val chooserIntent = Intent.createChooser(shareIntent, "Share Sticker")
		chooserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		context.startActivity(chooserIntent)
	}

}
