package com.fredhappyface.ewesticker

import android.app.AlertDialog
import android.media.MediaMetadataRetriever
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import coil.load
import com.fredhappyface.ewesticker.utilities.StickerSender
import com.google.android.material.slider.RangeSlider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
	private var videoDurationMs: Long = 0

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
		val meta = view.findViewById<TextView>(R.id.sheetMeta)
		val sendBtn = view.findViewById<Button>(R.id.sheetSendBtn)
		val cancelBtn = view.findViewById<Button>(R.id.sheetCancelBtn)
		val presetSp = view.findViewById<Spinner>(R.id.sheetPresetSp)
		val fitSp = view.findViewById<Spinner>(R.id.sheetFitSp)
		val centerSp = view.findViewById<Spinner>(R.id.sheetCenterSp)
		val speedSp = view.findViewById<Spinner>(R.id.sheetSpeedSp)
		val directCb = view.findViewById<CheckBox>(R.id.sheetDirectCb)
		val keyOutCb = view.findViewById<CheckBox>(R.id.sheetKeyOutCb)
		val keepAlphaCb = view.findViewById<CheckBox>(R.id.sheetKeepAlphaCb)
		val rememberCb = view.findViewById<CheckBox>(R.id.sheetRememberCb)
		val trimRow = view.findViewById<android.view.View>(R.id.sheetTrimRow)
		val trimRange = view.findViewById<RangeSlider>(R.id.sheetTrimRange)
		val trimStartEt = view.findViewById<EditText>(R.id.sheetTrimStartEt)
		val trimEndEt = view.findViewById<EditText>(R.id.sheetTrimEndEt)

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
		val speeds = floatArrayOf(0.5f, 1f, 1.5f, 2f)
		val speedNames = keyboard.resources.getStringArray(R.array.play_speed_names)
		spinner(speedSp, speedNames, speeds.indexOfFirst { it == memFloat("playSpeed", 1f) }.takeIf { it >= 0 } ?: 1)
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
					reconvert(preview, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSp, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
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
				reconvert(preview, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSp, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
			}
			trimStartEt.setOnEditorActionListener { _, _, _ -> commitTrimEdits(); true }
			trimEndEt.setOnEditorActionListener { _, _, _ -> commitTrimEdits(); true }
			trimStartEt.setOnFocusChangeListener { _, has -> if (!has) commitTrimEdits() }
			trimEndEt.setOnFocusChangeListener { _, has -> if (!has) commitTrimEdits() }
		}

		fun changed() {
			reconvert(preview, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSp, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
		}
		presetSp.onItemSelectedListener = selListener { changed() }
		fitSp.onItemSelectedListener = selListener { changed() }
		centerSp.onItemSelectedListener = selListener { changed() }
		speedSp.onItemSelectedListener = selListener { changed() }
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
		cancelBtn.setOnClickListener { dialog.dismiss() }
		sendBtn.setOnClickListener {
			val opts = currentOpts(presetSp, fitSp, centerSp, speedSp, speeds, directCb, keyOutCb, keepAlphaCb, trimRange)
			if (rememberCb.isChecked) {
				remember(opts)
			}
			keyboard.sendStickerWithOpts(source, opts)
			dialog.dismiss()
		}
		preview.setImageResource(android.R.color.transparent)
		meta.text = keyboard.getString(R.string.sheet_converting)
		dialog.show()
		reconvert(preview, meta, sendBtn, currentOpts(presetSp, fitSp, centerSp, speedSp, speeds, directCb, keyOutCb, keepAlphaCb, trimRange))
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
		speedSp: Spinner,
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
			speed = speeds[speedSp.selectedItemPosition.coerceIn(0, speeds.size - 1)],
			preset = presetSp.selectedItemPosition,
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

	private fun reconvert(
		preview: ImageView,
		meta: TextView,
		sendBtn: Button,
		opts: StickerSender.StickerOpts,
	) {
		job?.cancel()
		sendBtn.isEnabled = false
		meta.text = keyboard.getString(R.string.sheet_converting)
		job = CoroutineScope(Dispatchers.IO).launch {
			val result = try {
				sender.previewSticker(source, opts)
			} catch (_: Exception) {
				null
			}
			withContext(Dispatchers.Main) {
				if (result == null) {
					meta.text = "?"
					return@withContext
				}
				preview.load(result.file)
				meta.text = describe(result)
				sendBtn.isEnabled = true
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
