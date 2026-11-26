package com.fredhappyface.ewesticker

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.drawable.Animatable
import android.media.MediaMetadataRetriever
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.VideoView
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.DpSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import coil.load
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.utilities.StickerSender
import com.fredhappyface.ewesticker.utilities.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * Pre-send sheet (long-press on a sticker), in Jetpack Compose.
 *
 * One big preview: the converted output, exactly what is sent. Dragging on it
 * moves/crops the sticker and shows the live source while the finger is down;
 * release re-encodes. Options sit below in compact rows; toggles in a column.
 *
 * Option memory is three levels: per-sticker first, then last-used, then the
 * app defaults in backup_prefs. "Remember" writes all three. The edit (crop,
 * position, scale) is always stored per sticker.
 */
class StickerSheet(
	private val keyboard: ImageKeyboard,
	private val source: File,
) {
	private val sender = keyboard.sheetSender()
	private val sheetPrefs = keyboard.getSharedPreferences("sheet_opts", 0)
	private val backupPrefs = keyboard.getSharedPreferences("backup_prefs", 0)
	private val stickerKey = "s${source.name.hashCode()}"
	private val scope = CoroutineScope(Dispatchers.IO)
	private var job: Job? = null
	// Overlapping conversions race: only the latest reconvert may touch the UI.
	private var reconvertVersion = 0
	private val reconvertMutex = Mutex()
	private val isVideo = source.extension.lowercase() in setOf("mp4", "webm", "mkv", "3gp", "mov")
	private val isAnimatedSource = source.extension.lowercase() in setOf("gif", "webp", "mp4", "webm", "mkv", "3gp", "mov")
	private var videoDurationMs = 0L
	// Fit-skip: probed source dims (0 = unknown) + last converted fit.
	private var probedW = 0
	private var probedH = 0
	private var lastFit = -1

	// ---- UI state (Compose reads these) --------------------------------
	private var output: File? by mutableStateOf(null)
	private var outputMime by mutableStateOf("")
	private var outputVersion by mutableIntStateOf(0)
	private var meta by mutableStateOf("")
	private var sendEnabled by mutableStateOf(false)
	private var sourceFrame: Bitmap? by mutableStateOf(null)
	private var dragging by mutableStateOf(false)
	private var preset by mutableIntStateOf(0)
	private var fit by mutableIntStateOf(0)
	private var center by mutableIntStateOf(0)
	private var speedIndex by mutableIntStateOf(2)
	private var direct by mutableStateOf(true)
	private var keyOut by mutableStateOf(false)
	private var keepAlpha by mutableStateOf(true)
	private var remember by mutableStateOf(false)
	private var trimStart by mutableFloatStateOf(0f)
	private var trimEnd by mutableFloatStateOf(1000f)
	private var trimMax by mutableFloatStateOf(1000f)
	private var edit: Utils.Edit by mutableStateOf(Utils.Edit.IDENTITY)

	private fun memInt(name: String, def: Int): Int {
		if (sheetPrefs.contains(stickerKey + "_" + name)) return sheetPrefs.getInt(stickerKey + "_" + name, def)
		if (sheetPrefs.contains("last_" + name)) return sheetPrefs.getInt("last_" + name, def)
		return backupPrefs.getInt(name, def)
	}

	private fun memBool(name: String, def: Boolean): Boolean {
		if (sheetPrefs.contains(stickerKey + "_" + name)) return sheetPrefs.getBoolean(stickerKey + "_" + name, def)
		if (sheetPrefs.contains("last_" + name)) return sheetPrefs.getBoolean("last_" + name, def)
		return backupPrefs.getBoolean(name, def)
	}

	private fun memFloat(name: String, def: Float): Float {
		if (sheetPrefs.contains(stickerKey + "_" + name)) return sheetPrefs.getFloat(stickerKey + "_" + name, def)
		if (sheetPrefs.contains("last_" + name)) return sheetPrefs.getFloat("last_" + name, def)
		return backupPrefs.getFloat(name, def)
	}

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
		val ed = sheetPrefs.edit()
		if (e.isIdentity) {
			ed.remove(k + "scale").remove(k + "cx").remove(k + "cy").remove(k + "dx").remove(k + "dy")
		} else {
			ed.putFloat(k + "scale", e.scale).putFloat(k + "cx", e.cx).putFloat(k + "cy", e.cy)
				.putFloat(k + "dx", e.dx).putFloat(k + "dy", e.dy)
		}
		ed.apply()
	}

	/** Opens the sheet. Must run on the keyboard's main thread. */
	fun show() {
		val themed = ContextThemeWrapper(keyboard, R.style.AppTheme)
		val owner = SheetOwner()

		// Initial state from memory.
		preset = memInt("preset", 0)
		fit = memInt("objectFit", if (memBool("cropCover", false)) 1 else 0)
		center = memInt("autoCenter", 0)
		direct = memBool("directSend", true)
		keyOut = memBool("keyOutBackground", false)
		keepAlpha = memBool("keepAlpha", true)
		speedIndex = nearestSpeedIndex(memFloat("playSpeed", 1f))
		edit = loadEdit()
		if (isVideo) {
			videoDurationMs = try {
				val r = MediaMetadataRetriever()
				r.setDataSource(source.absolutePath)
				(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0).also { r.release() }
			} catch (_: Exception) {
				0
			}
			val dur = if (videoDurationMs > 0) videoDurationMs.toFloat() else 1000f
			trimMax = dur
			trimStart = memInt("trimStartMs", 0).toFloat().coerceIn(0f, dur)
			trimEnd = memInt("trimEndMs", 0).toFloat().let { if (it <= 0) dur else it.coerceIn(0f, dur) }
		}
		meta = keyboard.getString(R.string.sheet_converting)

		val compose = ComposeView(themed).apply {
			setViewTreeLifecycleOwner(owner)
			setViewTreeViewModelStoreOwner(owner)
			setViewTreeSavedStateRegistryOwner(owner)
			setViewTreeOnBackPressedDispatcherOwner(owner)
			setContent { SheetContent() }
		}
		val dialog = android.app.Dialog(themed)
		dialog.setContentView(compose)
		dialog.window?.let { w ->
			// Dialogs shown from an IME service have no app window token; attach
			// to the input-method window using the keyboard root view's token.
			w.setType(WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG)
			val lp = w.attributes
			lp.token = keyboard.sheetRoot().windowToken
			lp.width = WindowManager.LayoutParams.MATCH_PARENT
			w.attributes = lp
		}
		// Only explicit Send/Cancel closes the sheet; outside taps and back do not.
		dialog.setCancelable(false)
		dialog.setCanceledOnTouchOutside(false)
		dialog.setOnDismissListener {
			XLog.i("sheet: dismissed")
			job?.cancel()
			owner.destroy()
		}
		owner.start()
		dialog.show()

		scope.launch(Dispatchers.IO) {
			probeDims()?.let { probedW = it.first; probedH = it.second }
		}
		scope.launch(Dispatchers.IO) {
			val frame = loadSourceFrame(trimStart.toLong())
			withContext(Dispatchers.Main) { sourceFrame = frame }
		}
		reconvert()
		this.dialog = dialog
	}

	private var dialog: android.app.Dialog? = null

	// ---- Actions ----------------------------------------------------------

	private fun currentOpts(): StickerSender.StickerOpts {
		var tStart = 0L
		var tEnd = 0L
		if (videoDurationMs > 0) {
			tStart = trimStart.toLong()
			tEnd = if (trimEnd >= trimMax - 1) 0 else trimEnd.toLong()
		}
		return StickerSender.StickerOpts(
			fitMode = fit,
			keyOut = keyOut,
			keepAlpha = keepAlpha,
			direct = direct,
			trimStartMs = tStart,
			trimEndMs = tEnd,
			autoCenter = center,
			speed = SPEEDS[speedIndex],
			preset = preset,
			edit = edit,
			fromSheet = true,
		)
	}

	private fun reconvert() {
		job?.cancel()
		val myVer = ++reconvertVersion
		sendEnabled = false
		meta = keyboard.getString(R.string.sheet_converting)
		val opts = currentOpts()
		job = scope.launch {
			// Serialize: an older conversion must never overwrite a newer one.
			reconvertMutex.withLock {
				if (myVer != reconvertVersion) return@launch
				val result = try {
					sender.previewSticker(source, opts)
				} catch (_: Exception) {
					null
				}
				withContext(Dispatchers.Main) {
					if (myVer != reconvertVersion) return@withContext
					if (result == null) {
						meta = "?"
						return@withContext
					}
					output = result.file
					outputMime = result.mime
					outputVersion++
					meta = describe(result)
					sendEnabled = true
					lastFit = opts.fitMode ?: lastFit
				}
			}
		}
	}

	/** Fit change: skip the re-encode when the rects are identical (animated sources only). */
	private fun onFitChanged(newFit: Int) {
		fit = newFit
		if (isAnimatedSource && probedW > 0 && lastFit >= 0 &&
			Utils.objectFitRects(probedW, probedH, RENDER, lastFit, edit) ==
			Utils.objectFitRects(probedW, probedH, RENDER, newFit, edit)
		) {
			XLog.i("sheet: fit $lastFit->$newFit identical rects, skip reconvert")
			lastFit = newFit
		} else {
			reconvert()
		}
	}

	private fun onSend() {
		val opts = currentOpts()
		if (remember) persistOpts(opts)
		dialog?.dismiss()
		keyboard.sendStickerWithOpts(source, opts)
	}

	private fun onDragEnd() {
		dragging = false
		saveEdit()
		reconvert()
	}

	private fun persistOpts(opts: StickerSender.StickerOpts) {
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

	/** Source frame for the live drag view, at most 512 px. Videos: frame at trim start. */
	private fun loadSourceFrame(startMs: Long): Bitmap? {
		return try {
			if (isVideo) {
				val r = MediaMetadataRetriever()
				try {
					r.setDataSource(source.absolutePath)
					r.getFrameAtTime(startMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
				} finally {
					r.release()
				}
			} else {
				val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
				BitmapFactory.decodeFile(source.absolutePath, bounds)
				var sample = 1
				while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
				BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
			}
		} catch (_: Exception) {
			null
		}
	}

	/** Source dims for the fit-skip check. Null when unknown (then the sheet always reconverts). */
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

	private fun describe(result: StickerSender.Preview): String {
		val kb = result.bytes / 1024
		return if (result.frames > 1) {
			"${result.mime} · $kb KB · ${result.frames} frames · ${result.durationMs} ms"
		} else {
			"${result.mime} · $kb KB"
		}
	}

	private fun nearestSpeedIndex(v: Float): Int {
		var best = 0
		for (i in SPEEDS.indices) if (abs(SPEEDS[i] - v) < abs(SPEEDS[best] - v)) best = i
		return best
	}

	// ---- Compose UI -------------------------------------------------------

	@Composable
	private fun SheetContent() {
		val bg = colorResource(R.color.bg)
		val scheme = if (isSystemInDarkTheme()) {
			darkColorScheme(background = bg, surface = bg)
		} else {
			lightColorScheme(background = bg, surface = bg)
		}
		MaterialTheme(colorScheme = scheme) {
			Surface(color = bg) {
				Column(
					Modifier
						.verticalScroll(rememberScrollState())
						.padding(10.dp),
				) {
					Row(verticalAlignment = Alignment.Top) {
						Box(Modifier.size(144.dp).background(bg)) {
							if (dragging && sourceFrame != null) LiveSource() else OutputPreview()
						}
						Spacer(Modifier.width(10.dp))
						Column(Modifier.weight(1f)) {
							Text(meta, fontSize = 11.sp)
							Spacer(Modifier.size(6.dp))
							Button(
								onClick = { onSend() },
								enabled = sendEnabled,
								modifier = Modifier.fillMaxWidth(),
							) { Text(stringResource(R.string.sheet_send)) }
							OutlinedButton(
								onClick = { dialog?.dismiss() },
								modifier = Modifier.fillMaxWidth(),
							) { Text(stringResource(R.string.sheet_cancel)) }
						}
					}

					Spacer(Modifier.size(8.dp))
					Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
						LabeledDropdown(
							label = stringResource(R.string.sheet_l_preset),
							items = stringArrayResource(R.array.sheet_preset_names),
							selected = preset,
							modifier = Modifier.weight(1f),
						) { preset = it; reconvert() }
						LabeledDropdown(
							label = stringResource(R.string.sheet_l_fit),
							items = stringArrayResource(R.array.object_fit_names),
							selected = fit,
							modifier = Modifier.weight(1f),
						) { onFitChanged(it) }
					}

					Spacer(Modifier.size(8.dp))
					Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
						Text(stringResource(R.string.sheet_l_scale), fontSize = 13.sp)
						ThinSlider(
							value = StickerSheetMath.scaleToProgress(edit.scale).toFloat(),
							onValueChange = { p ->
								edit = edit.copy(scale = StickerSheetMath.progressToScale(p.toInt()))
							},
							onValueChangeFinished = { saveEdit(); reconvert() },
							valueRange = 0f..100f,
							modifier = Modifier.weight(1f),
						)
						Text("%.2f".format(edit.scale), fontSize = 12.sp, modifier = Modifier.width(40.dp), textAlign = TextAlign.End)
						OutlinedButton(
							onClick = { edit = Utils.Edit.IDENTITY; saveEdit(); reconvert() },
							contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp),
						) { Text(stringResource(R.string.sheet_reset), fontSize = 12.sp) }
					}

					Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
						Text(stringResource(R.string.sheet_l_speed), fontSize = 13.sp)
						ThinSlider(
							value = speedIndex.toFloat(),
							onValueChange = { speedIndex = it.toInt() },
							onValueChangeFinished = { reconvert() },
							valueRange = 0f..(SPEEDS.size - 1).toFloat(),
							steps = SPEEDS.size - 2,
							modifier = Modifier.weight(1f),
						)
						Text("${SPEEDS[speedIndex]}×", fontSize = 12.sp, modifier = Modifier.width(40.dp), textAlign = TextAlign.End)
					}

					Spacer(Modifier.size(4.dp))
					LabeledDropdown(
						label = stringResource(R.string.sheet_l_center),
						items = stringArrayResource(R.array.auto_center_names),
						selected = center,
						modifier = Modifier.fillMaxWidth(),
					) { center = it; reconvert() }

					if (isVideo && videoDurationMs > 0) {
						Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
							Text(stringResource(R.string.sheet_l_trim), fontSize = 13.sp)
							RangeSlider(
								value = trimStart..trimEnd,
								onValueChange = { r -> trimStart = r.start; trimEnd = r.endInclusive },
								onValueChangeFinished = { reconvert() },
								valueRange = 0f..trimMax,
								modifier = Modifier.weight(1f),
							)
							Text(
								"${trimStart.toInt()}–${trimEnd.toInt()}",
								fontSize = 11.sp,
								modifier = Modifier.width(72.dp),
								textAlign = TextAlign.End,
							)
						}
					}

					// Toggles: one column.
					Spacer(Modifier.size(6.dp))
					ToggleRow(stringResource(R.string.sheet_direct), direct) { direct = it; reconvert() }
					ToggleRow(stringResource(R.string.options_key_out), keyOut) { keyOut = it; reconvert() }
					ToggleRow(stringResource(R.string.options_keep_alpha), keepAlpha) { keepAlpha = it; reconvert() }
					ToggleRow(stringResource(R.string.sheet_remember), remember) { remember = it }
				}
			}
		}
	}

	/** Live view while dragging: the source drawn with the edit applied (no encode). */
	@Composable
	private fun LiveSource() {
		val src = sourceFrame ?: return
		Canvas(Modifier.fillMaxSize()) {
			val side = size.minDimension.toInt()
			val (srcRect, dstRect) = Utils.objectFitRects(src.width, src.height, side, fit, edit)
			drawIntoCanvas { c ->
				val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
				c.nativeCanvas.drawBitmap(src, srcRect, dstRect, paint)
			}
		}
	}

	/** Converted output (animated when the format is). Drag here to move/crop. */
	@Composable
	private fun OutputPreview() {
		Box(
			Modifier
				.fillMaxSize()
				.pointerInput(Unit) {
					detectDragGestures(
						onDragStart = { dragging = true },
						onDragEnd = { onDragEnd() },
						onDragCancel = { onDragEnd() },
					) { change, drag ->
						change.consume()
						edit = StickerSheetMath.moved(edit, drag.x / size.width, drag.y / size.height)
					}
				},
		) {
			AndroidView(
				modifier = Modifier.fillMaxSize(),
				factory = { ctx ->
					FrameLayout(ctx).apply {
						addView(ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER; tag = "img" })
						addView(VideoView(ctx).apply { visibility = View.GONE; tag = "vid" })
					}
				},
				update = { frame -> applyOutput(frame, output, outputMime, outputVersion) },
			)
		}
	}

	private fun applyOutput(frame: FrameLayout, file: File?, mime: String, version: Int) {
		// Same path every reconvert: the version makes the tag change so the new output shows.
		val tag = "${file?.absolutePath}#$version"
		if (frame.tag == tag) return
		frame.tag = tag
		val img = frame.findViewWithTag<ImageView>("img")
		val vid = frame.findViewWithTag<VideoView>("vid")
		if (file == null) {
			img.setImageDrawable(null)
			vid.stopPlayback()
			return
		}
		if (mime.startsWith("video/")) {
			img.visibility = View.GONE
			vid.visibility = View.VISIBLE
			vid.setOnPreparedListener { mp ->
				mp.isLooping = true
				mp.setVolume(0f, 0f)
			}
			vid.setVideoPath(file.absolutePath)
			vid.start()
		} else {
			vid.stopPlayback()
			vid.visibility = View.GONE
			img.visibility = View.VISIBLE
			if (mime == "image/gif" && android.os.Build.VERSION.SDK_INT >= 28) {
				try {
					val d = android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(file))
					img.setImageDrawable(d)
					(d as? Animatable)?.start()
				} catch (e: Exception) {
					XLog.w("gif probe failed for ${file.name}", e)
					img.load(file)
				}
			} else {
				img.load(file)
			}
		}
	}

	@OptIn(ExperimentalMaterial3Api::class)
	@Composable
	private fun LabeledDropdown(
		label: String,
		items: Array<String>,
		selected: Int,
		modifier: Modifier,
		onSelect: (Int) -> Unit,
	) {
		var expanded by remember { mutableStateOf(false) }
		ExposedDropdownMenuBox(
			expanded = expanded,
			onExpandedChange = { expanded = it },
			modifier = modifier,
		) {
			OutlinedTextField(
				value = items.getOrElse(selected) { "" },
				onValueChange = {},
				readOnly = true,
				singleLine = true,
				label = { Text(label, fontSize = 11.sp) },
				trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
				textStyle = TextStyle(fontSize = 13.sp),
				modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
			)
			ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
				items.forEachIndexed { i, text ->
					DropdownMenuItem(
						text = { Text(text, fontSize = 13.sp) },
						onClick = { expanded = false; onSelect(i) },
					)
				}
			}
		}
	}

	@Composable
	private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
		Row(
			verticalAlignment = Alignment.CenterVertically,
			modifier = Modifier
				.fillMaxWidth()
				.clickable { onChange(!checked) },
		) {
			Checkbox(checked = checked, onCheckedChange = onChange)
			Text(label, fontSize = 13.sp)
		}
	}

	/** Slider with a thin vertical thumb and no 48dp touch padding, so rows stay compact. */
	@OptIn(ExperimentalMaterial3Api::class)
	@Composable
	private fun ThinSlider(
		value: Float,
		onValueChange: (Float) -> Unit,
		onValueChangeFinished: (() -> Unit)?,
		valueRange: ClosedFloatingPointRange<Float>,
		modifier: Modifier = Modifier,
		steps: Int = 0,
	) {
		val src = remember { MutableInteractionSource() }
		CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
			Slider(
				value = value,
				onValueChange = onValueChange,
				onValueChangeFinished = onValueChangeFinished,
				valueRange = valueRange,
				steps = steps,
				modifier = modifier,
				interactionSource = src,
				thumb = { SliderDefaults.Thumb(interactionSource = src, thumbSize = DpSize(4.dp, 16.dp)) },
			)
		}
	}

	@Composable
	private fun stringArrayResource(id: Int): Array<String> {
		return LocalContext.current.resources.getStringArray(id)
	}

	/** Lifecycle, saved-state and view-model owner for the Compose content inside the IME dialog. */
	private class SheetOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner, OnBackPressedDispatcherOwner {
		private val registry = LifecycleRegistry(this)
		private val savedState = SavedStateRegistryController.create(this)
		private val store = ViewModelStore()
		// Required by Material3 ExposedDropdownMenuBox (BackHandler) inside the IME dialog.
		private val backDispatcher = OnBackPressedDispatcher()

		override val onBackPressedDispatcher: OnBackPressedDispatcher get() = backDispatcher

		init {
			savedState.performRestore(null)
			registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
		}

		override val lifecycle: Lifecycle get() = registry
		override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
		override val viewModelStore: ViewModelStore get() = store

		fun start() {
			registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
			registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
		}

		fun destroy() {
			registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
			registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
			registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
			store.clear()
		}
	}

	companion object {
		private const val RENDER = 512
		private val SPEEDS = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)
	}
}

/** Scale and drag math shared by the sheet's preview and sliders. */
internal object StickerSheetMath {
	/** SeekBar/slider 0..100 to scale: 0..50 -> 0.25..1 (shrink), 50..100 -> 1..4 (zoom). */
	fun progressToScale(p: Int): Float {
		val c = p.coerceIn(0, 100)
		return if (c <= 50) 0.25f + c / 50f * 0.75f else 1f + (c - 50) / 50f * 3f
	}

	fun scaleToProgress(s: Float): Int {
		val c = s.coerceIn(0.25f, 4f)
		return if (c <= 1f) ((c - 0.25f) / 0.75f * 50f).toInt() else (50f + (c - 1f) / 3f * 50f).toInt()
	}

	/** Drag in fractions of the preview side. Zoomed: pan the crop. Not zoomed: move the content. */
	fun moved(e: Utils.Edit, ddx: Float, ddy: Float): Utils.Edit {
		return if (e.scale > 1f) {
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
}
