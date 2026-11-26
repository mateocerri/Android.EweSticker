package com.fredhappyface.ewesticker

import android.app.AlertDialog
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.VideoView
import coil.load
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.utilities.StickerSender
import com.fredhappyface.ewesticker.utilities.Utils
import com.google.android.material.slider.RangeSlider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Pre-send sheet: shows the exact bytes that would be committed for a
 * sticker, with per-tap controls (destination preset, fit, centering,
 * speed, direct/dialog, background, transparency, video trim) and Send.
 *
 * Option memory is three levels: per-sticker first, then last-used,
 * then the app defaults in backup_prefs. "Remember" writes all three.
 */
class StickerSheet(
	private val keyboard: ImageKeyboard,
	private val source: File,
) {
	private val sender = keyboard.sheetSender()
	private val sheetPrefs = keyboard.getSharedPreferences("sheet_opts", 0)
	private val backupPrefs = keyboard.getSharedPreferences("backup_prefs", 0)
	private val stickerKey = "s${source.name.hashCode()}"
	private var job: Job? = null
	// Overlapping conversions race: only the latest reconvert may touch the UI.
	private var reconvertVersion = 0
	private val reconvertMutex = Mutex()
	private var videoDurationMs: Long = 0
	// Fit-skip: probed source dims (0 = unknown) + last converted fit.
	// Flipping fit modes with identical rects must not reconvert.
	private var probedW: Int = 0
	private var probedH: Int = 0
	private var lastFit: Int = -1
	// Manual crop/position/scale for this sticker. Stored per sticker, not
	// per session: an edit belongs to the sticker it was made on.
	private var edit: Utils.Edit = loadEdit()

	private fun loadEdit(): Utils.Edit {
		val k = stickerKey + "_ed_"
		if (!sheetPrefs.contains(k + "scale")) return Utils.Edit.IDENTITY
		return Utils.Edit(
			scale = sheetPrefs.getFloat(k + "scale", 1f),
			cx = sheetPrefs.getFloat(k + "cx", 0.5f),
			cy = sheetPrefs.getFloat(k + "cy", 0.5f),
			dx = sheetPrefs.getFloat(k + "dx", 0f),
			dy = sheetPrefs.getFloat(k + "dy", 0f),
		)
	}

	private fun saveEdit() {
		val k = stickerKey + "_ed_"
		val e = edit
		if (e.isIdentity) {
			sheetPrefs.edit().remove(k + "scale").remove(k + "cx").remove(k + "cy").remove(k + "dx").remove(k + "dy").apply()
			return
		}
		sheetPrefs.edit()
			.putFloat(k + "scale", e.scale)
			.putFloat(k + "cx", e.cx)
			.putFloat(k + "cy", e.cy)
			.putFloat(k + "dx", e.dx)
			.putFloat(k + "dy", e.dy)
			.apply()
	}

	/**
	 * Decodes one frame of the source for the live editor, downscaled to at
	 * most 512 px. Videos use the frame at the trim start. BitmapFactory
	 * (minSdk 26) for images; MediaMetadataRetriever for video.
	 */
	private fun loadSourceFrame(startMs: Long): Bitmap? {
		return try {
			val ext = source.extension.lowercase()
			if (ext in setOf("mp4", "webm", "mkv", "3gp", "mov")) {
				val r = MediaMetadataRetriever()
				try {
					r.setDataSource(source.absolutePath)
					r.getFrameAtTime(startMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
				} finally {
					r.release()
				}
			} else {
				val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
				android.graphics.BitmapFactory.decodeFile(source.absolutePath, bounds)
				var sample = 1
				while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
				android.graphics.BitmapFactory.decodeFile(
					source.absolutePath,
					android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
				)
			}
		} catch (_: Exception) {
			null
		}
	}

	private fun memInt(name: String, def: Int): Int {
		if (sheetPrefs.contains(stickerKey + "_" + name)) {
			return sheetPrefs.getInt(stickerKey + "_" + name, def)
		}
		if (sheetPrefs.contains("last_" + name)) {
			return sheetPrefs.getInt("last_" + name, def)
		}
		return backupPrefs.getInt(name, def)
	}

	private fun memBool(name: String, def: Boolean): Boolean {
		if (sheetPrefs.contains(stickerKey + "_" + name)) {
			return sheetPrefs.getBoolean(stickerKey + "_" + name, def)
		}
		if (sheetPrefs.contains("last_" + name)) {
			return sheetPrefs.getBoolean("last_" + name, def)
		}
		return backupPrefs.getBoolean(name, def)
	}

	private fun memFloat(name: String, def: Float): Float {
		if (sheetPrefs.contains(stickerKey + "_" + name)) {
			return sheetPrefs.getFloat(stickerKey + "_" + name, def)
		}
		if (sheetPrefs.contains("last_" + name)) {
			return sheetPrefs.getFloat("last_" + name, def)
		}
		return backupPrefs.getFloat(name, def)
	}

	fun show() {
		// Inflate with the app theme: Material widgets (RangeSlider) require a
		// Theme.AppCompat descendant, which the IME service context lacks.
		val themed = ContextThemeWrapper(keyboard, R.style.AppTheme)
		val view = LayoutInflater.from(themed).inflate(R.layout.sticker_sheet, null)
		val preview = view.findViewById<ImageView>(R.id.sheetPreview)
		val video = view.findViewById<VideoView>(R.id.sheetVideo)
		val meta = view.findViewById<TextView>(R.id.sheetMeta)
		val sendBtn = view.findViewById<Button>(R.id.sheetSendBtn)
		val cancelBtn = view.findViewById<Button>(R.id.sheetCancelBtn)
		val presetSp = view.findViewById<Spinner>(R.id.sheetPresetSp)
		val fitSp = view.findViewById<Spinner>(R.id.sheetFitSp)
		val centerSp = view.findViewById<Spinner>(R.id.sheetCenterSp)
		val speedSb = view.findViewById<SeekBar>(R.id.sheetSpeedSb)
		val speedLbl = view.findViewById<TextView>(R.id.sheetSpeedLbl)
		val directCb = view.findViewById<CheckBox>(R.id.sheetDirectCb)
		val keyOutCb = view.findViewById<CheckBox>(R.id.sheetKeyOutCb)
		val keepAlphaCb = view.findViewById<CheckBox>(R.id.sheetKeepAlphaCb)
		val rememberCb = view.findViewById<CheckBox>(R.id.sheetRememberCb)
		val trimRow = view.findViewById<android.view.View>(R.id.sheetTrimRow)
		val trimRange = view.findViewById<RangeSlider>(R.id.sheetTrimRange)
		val trimStartEt = view.findViewById<EditText>(R.id.sheetTrimStartEt)
		val trimEndEt = view.findViewById<EditText>(R.id.sheetTrimEndEt)
		val editor = view.findViewById<StickerEditorView>(R.id.sheetEditor)
		val scaleSb = view.findViewById<SeekBar>(R.id.sheetScaleSb)
		val scaleLbl = view.findViewById<TextView>(R.id.sheetScaleLbl)
		val resetBtn = view.findViewById<Button>(R.id.sheetResetBtn)

		fun spinner(sp: Spinner, items: Array<String>, pos: Int): Spinner {
			val adapter = ArrayAdapter(keyboard, R.layout.spinner_item, items)
			sp.adapter = adapter
			sp.setSelection(pos.coerceIn(0, items.size - 1))
			return sp
		}

		spinner(
			presetSp,
			keyboard.resources.getStringArray(R.array.sheet_preset_names),
			memInt("preset", 0),
		)
		spinner(
			fitSp,
			keyboard.resources.getStringArray(R.array.object_fit_names),
			memInt("objectFit", if (memBool("cropCover", false)) 1 else 0),
		)
		spinner(
			centerSp,
			keyboard.resources.getStringArray(R.array.auto_center_names),
			memInt("autoCenter", 0),
		)
		val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)
		fun speedName(v: Float) = (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()) + "\u00d7"
		val memSpeed = memFloat("playSpeed", 1f)
		var bestSpeed = 0
		for (i in speeds.indices) if (kotlin.math.abs(speeds[i] - memSpeed) < kotlin.math.abs(speeds[bestSpeed] - memSpeed)) bestSpeed = i
		speedSb.max = speeds.size - 1
		speedSb.progress = bestSpeed
		speedLbl.text = speedName(speeds[bestSpeed])
		speedSb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
			override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { speedLbl.text = speedName(speeds[p.coerceIn(speeds.indices)]) }
			override fun onStartTrackingTouch(sb: SeekBar) {}
			override fun onStopTrackingTouch(sb: SeekBar) {
				reconvert(preview, video, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
			}
		})
		// Live editor: draws the source with the edit; drags report here.
			val reconv = { reconvert(preview, video, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange)) }
			editor.fitMode = fitSp.selectedItemPosition
			editor.edit = edit
			CoroutineScope(Dispatchers.IO).launch {
				val frame = loadSourceFrame(memInt("trimStartMs", 0).toLong())
				withContext(Dispatchers.Main) { editor.setSource(frame) }
			}
			editor.onEditChanged = { e, done ->
				edit = e
				scaleSb.progress = StickerEditorView.scaleToProgress(e.scale)
				scaleLbl.text = "%.2f".format(e.scale)
				if (done) {
					saveEdit()
					reconv()
				}
			}
			scaleSb.progress = StickerEditorView.scaleToProgress(edit.scale)
			scaleLbl.text = "%.2f".format(edit.scale)
			scaleSb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
				override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
					if (!fromUser) return
					val s = StickerEditorView.progressToScale(p)
					edit = edit.copy(scale = s)
					editor.edit = edit
					scaleLbl.text = "%.2f".format(s)
				}
				override fun onStartTrackingTouch(sb: SeekBar) {}
				override fun onStopTrackingTouch(sb: SeekBar) {
					saveEdit()
					reconv()
				}
			})
			resetBtn.setOnClickListener {
				edit = Utils.Edit.IDENTITY
				editor.edit = edit
				scaleSb.progress = StickerEditorView.scaleToProgress(1f)
				scaleLbl.text = "1.00"
				saveEdit()
				reconv()
			}
			directCb.isChecked = memBool("directSend", true)
		keyOutCb.isChecked = memBool("keyOutBackground", false)
		keepAlphaCb.isChecked = memBool("keepAlpha", true)

		val isVideo = source.extension.lowercase() in setOf("mp4", "webm", "mkv", "3gp", "mov")
		if (isVideo) {
			trimRow.visibility = android.view.View.VISIBLE
			videoDurationMs = try {
				val r = MediaMetadataRetriever()
				r.setDataSource(source.absolutePath)
				(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0).also { r.release() }
			} catch (_: Exception) {
				0
			}
			val dur = if (videoDurationMs > 0) videoDurationMs.toFloat() else 1000f
			trimRange.valueTo = dur
			trimRange.setValues(
				memInt("trimStartMs", 0).toFloat().coerceIn(0f, dur),
				memInt("trimEndMs", 0).toFloat().let { if (it <= 0) dur else it.coerceIn(0f, dur) },
			)
			trimStartEt.setText(trimRange.values[0].toLong().toString())
			trimEndEt.setText(trimRange.values[1].toLong().toString())
			trimRange.addOnChangeListener { _, _, _ ->
				trimStartEt.setText(trimRange.values[0].toLong().toString())
				trimEndEt.setText(trimRange.values[1].toLong().toString())
			}
			trimRange.addOnSliderTouchListener(object : RangeSlider.OnSliderTouchListener {
				override fun onStartTrackingTouch(slider: RangeSlider) {}
				override fun onStopTrackingTouch(slider: RangeSlider) {
					reconvert(preview, video, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
				}
			})
			fun commitTrimEdits() {
				val durF = trimRange.valueTo
				val s = trimStartEt.text.toString().toLongOrNull()?.toFloat()?.coerceIn(0f, durF) ?: trimRange.values[0]
				var e = trimEndEt.text.toString().toLongOrNull()?.toFloat()?.coerceIn(0f, durF) ?: trimRange.values[1]
				if (e <= s) {
					e = durF
				}
				trimRange.setValues(s, e)
				reconvert(preview, video, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
			}
			trimStartEt.setOnEditorActionListener { _, _, _ -> commitTrimEdits(); true }
			trimEndEt.setOnEditorActionListener { _, _, _ -> commitTrimEdits(); true }
			trimStartEt.setOnFocusChangeListener { _, has -> if (!has) commitTrimEdits() }
			trimEndEt.setOnFocusChangeListener { _, has -> if (!has) commitTrimEdits() }
		}

		fun changed() {
			reconvert(preview, video, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
		}
		presetSp.onItemSelectedListener = selListener { changed() }
		fitSp.onItemSelectedListener = selListener {
			val newFit = fitSp.selectedItemPosition
			editor.fitMode = newFit
			val render = backupPrefs.getInt("animSize", 512).coerceIn(256, 512)
			val ext = source.extension.lowercase()
			val animated = ext == "gif" || ext == "webp" || ext == "mp4" || ext == "webm" || ext == "mkv" || ext == "3gp" || ext == "mov"
			if (animated && probedW > 0 && lastFit >= 0 &&
				Utils.objectFitRects(probedW, probedH, render, lastFit, edit) == Utils.objectFitRects(probedW, probedH, render, newFit, edit)) {
				XLog.i("sheet: fit $lastFit->$newFit identical rects, skip reconvert")
				lastFit = newFit
			} else {
				lastFit = newFit
				changed()
			}
		}
		centerSp.onItemSelectedListener = selListener { changed() }
		directCb.setOnCheckedChangeListener { _, _ -> changed() }
		keyOutCb.setOnCheckedChangeListener { _, _ -> changed() }
		keepAlphaCb.setOnCheckedChangeListener { _, _ -> changed() }

		val dialog = AlertDialog.Builder(themed)
			.setView(view)
			.create()
		// Dialogs shown from an IME service have no app window token; attach
		// to the input-method window using the keyboard root view's token.
		dialog.window?.let { w ->
			w.setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG)
			val lp = w.attributes
			lp.token = keyboard.sheetRoot().windowToken
			w.attributes = lp
		}
		cancelBtn.setOnClickListener { video.stopPlayback(); dialog.dismiss() }
		sendBtn.setOnClickListener {
			val opts = currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange)
			if (rememberCb.isChecked) {
				remember(opts)
			}
			video.stopPlayback()
			keyboard.sendStickerWithOpts(source, opts)
			dialog.dismiss()
		}
		CoroutineScope(Dispatchers.IO).launch {
			probeDims()?.let { probedW = it.first; probedH = it.second }
		}
		preview.setImageResource(android.R.color.transparent)
		meta.text = keyboard.getString(R.string.sheet_converting)
		dialog.show()
		reconvert(preview, video, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSb, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
	}

	private fun selListener(onSel: () -> Unit): android.widget.AdapterView.OnItemSelectedListener {
		return object : android.widget.AdapterView.OnItemSelectedListener {
			override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
				onSel()
			}
			override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
		}
	}

	private fun currentOpts(
		presetSp: Spinner,
		fitSp: Spinner,
		centerSp: Spinner,
		speedSb: SeekBar,
		speeds: FloatArray,
		directCb: CheckBox,
		keyOutCb: CheckBox,
		keepAlphaCb: CheckBox,
		trimRange: RangeSlider,
	): StickerSender.StickerOpts {
		var trimStart = 0L
		var trimEnd = 0L
		if (videoDurationMs > 0) {
			trimStart = trimRange.values[0].toLong()
			trimEnd = if (trimRange.values[1] >= trimRange.valueTo - 1) 0 else trimRange.values[1].toLong()
		}
		return StickerSender.StickerOpts(
			fitMode = fitSp.selectedItemPosition,
			keyOut = keyOutCb.isChecked,
			keepAlpha = keepAlphaCb.isChecked,
			direct = directCb.isChecked,
			trimStartMs = trimStart,
			trimEndMs = trimEnd,
			autoCenter = centerSp.selectedItemPosition,
			speed = speeds[speedSb.progress.coerceIn(0, speeds.size - 1)],
			preset = presetSp.selectedItemPosition,
			edit = edit,
			fromSheet = true,
		)
	}

	private fun remember(opts: StickerSender.StickerOpts) {
		val sheet = sheetPrefs.edit()
		val backup = backupPrefs.edit()
		fun putInt(name: String, v: Int) {
			sheet.putInt(stickerKey + "_" + name, v)
			sheet.putInt("last_" + name, v)
			backup.putInt(name, v)
		}
		fun putBool(name: String, v: Boolean) {
			sheet.putBoolean(stickerKey + "_" + name, v)
			sheet.putBoolean("last_" + name, v)
			backup.putBoolean(name, v)
		}
		opts.fitMode?.let { putInt("objectFit", it) }
		opts.keyOut?.let { putBool("keyOutBackground", it) }
		opts.keepAlpha?.let { putBool("keepAlpha", it) }
		opts.direct?.let { putBool("directSend", it) }
		opts.autoCenter?.let { putInt("autoCenter", it) }
		opts.speed?.let {
			sheet.putFloat(stickerKey + "_playSpeed", it)
			sheet.putFloat("last_playSpeed", it)
			backup.putFloat("playSpeed", it)
		}
		opts.preset?.let { putInt("preset", it) }
		sheet.apply()
		backup.apply()
	}

	/**
	 * One-time source dims probe (IO thread): video via metadata,
	 * GIF/WebP via the platform decoder intrinsic size (= container
	 * canvas, the same dims the conversion decoders composite).
	 * Null when unknown: then the sheet always reconverts (safe
	 * direction). Statics are cheap, so they are not probed.
	 */
	private fun probeDims(): Pair<Int, Int>? {
		return try {
			when (source.extension.lowercase()) {
				"mp4", "webm", "mkv", "3gp", "mov" -> {
					val r = MediaMetadataRetriever()
					r.setDataSource(source.absolutePath)
					val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
					val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
					r.release()
					if (w > 0 && h > 0) w to h else null
				}
				"gif", "webp" -> {
					if (android.os.Build.VERSION.SDK_INT < 28) {
						null
					} else {
						val d = android.graphics.ImageDecoder.decodeDrawable(
							android.graphics.ImageDecoder.createSource(source),
						)
						val w = d.intrinsicWidth
						val h = d.intrinsicHeight
						(d as? android.graphics.drawable.BitmapDrawable)?.bitmap?.recycle()
						if (w > 0 && h > 0) w to h else null
					}
				}
				else -> null
			}
		} catch (_: Exception) {
			null
		}
	}

	private fun reconvert(
		preview: ImageView,
		video: VideoView,
		meta: TextView,
		sendBtn: Button,
		opts: StickerSender.StickerOpts,
	) {
		job?.cancel()
		val myVer = ++reconvertVersion
		sendBtn.isEnabled = false
		meta.text = keyboard.getString(R.string.sheet_converting)
		job = CoroutineScope(Dispatchers.IO).launch {
			// Serialize: an older conversion must never overwrite a newer one.
			reconvertMutex.withLock {
				if (myVer != reconvertVersion) return@launch
				val result = try {
					sender.previewSticker(source, opts)
				} catch (_: Exception) {
					null
				}
			// Telemetry: does the platform decoder see our muxed webp as animated?
			if (result != null && result.mime == "image/webp" && android.os.Build.VERSION.SDK_INT >= 28) {
				try {
					val d = android.graphics.ImageDecoder.decodeDrawable(
						android.graphics.ImageDecoder.createSource(result.file),
					)
					XLog.i("webp probe: ${result.file.name} -> ${d.javaClass.simpleName}")
				} catch (e: Exception) {
					XLog.w("webp probe failed for ${result.file.name}", e)
				}
			}
			withContext(Dispatchers.Main) {
				if (myVer != reconvertVersion) return@withContext
				if (result == null) {
					meta.text = "?"
					return@withContext
				}
				if (result.mime.startsWith("video/")) {
					preview.visibility = android.view.View.GONE
					video.visibility = android.view.View.VISIBLE
					video.setOnPreparedListener { mp ->
						mp.isLooping = true
						mp.setVolume(0f, 0f)
					}
					video.setVideoPath(result.file.absolutePath)
					video.start()
				} else {
					video.stopPlayback()
					video.visibility = android.view.View.GONE
					preview.visibility = android.view.View.VISIBLE
					if (result.mime == "image/gif" && android.os.Build.VERSION.SDK_INT >= 28) {
						// Coil does not always animate our GIFs; play them with
						// the platform decoder directly. The probe line tells
						// whether the file itself is animated.
						try {
							val d = android.graphics.ImageDecoder.decodeDrawable(
								android.graphics.ImageDecoder.createSource(result.file),
							)
							XLog.i("gif probe: ${result.file.name} -> ${d.javaClass.simpleName}")
							preview.setImageDrawable(d)
							(d as? android.graphics.drawable.AnimatedImageDrawable)?.start()
						} catch (e: Exception) {
							XLog.w("gif probe failed for ${result.file.name}", e)
							preview.load(result.file)
						}
					} else {
						preview.load(result.file)
					}
				}
				lastFit = opts.fitMode ?: lastFit
				meta.text = describe(result)
				sendBtn.isEnabled = true
			}
		}
		}
	}

	private fun describe(result: StickerSender.Preview): String {
		val kb = result.bytes / 1024
		return if (result.frames > 1) {
			"${result.mime} · $kb KB · ${result.frames} frames · ${result.durationMs} ms"
		} else {
			"${result.mime} · $kb KB"
		}
	}
}
