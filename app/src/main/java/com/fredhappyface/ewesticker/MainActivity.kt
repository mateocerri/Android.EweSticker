package com.fredhappyface.ewesticker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.SeekBar.OnSeekBarChangeListener
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.utilities.StickerImporter
import com.fredhappyface.ewesticker.utilities.Toaster
import com.fredhappyface.ewesticker.utilities.startLogger
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.noties.markwon.Markwon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** MainActivity class inherits from the AppCompatActivity class - provides the settings view */
class MainActivity : AppCompatActivity() {
	// onCreate
	private lateinit var sharedPreferences: SharedPreferences
	private lateinit var backupSharedPreferences: SharedPreferences
	private lateinit var contextView: View
	private lateinit var toaster: Toaster

	/**
	 * Sets up content view, shared prefs, etc.
	 *
	 * @param savedInstanceState saved state
	 */
	override fun onCreate(savedInstanceState: Bundle?) {
		// Inflate view
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_main)
		try {
			com.facebook.soloader.SoLoader.init(this, 0)
		} catch (e: Exception) {
			XLog.w("SoLoader init failed: " + e)
		}
		com.fredhappyface.ewesticker.utilities.AiMattor.init(this)

		startLogger(filesDir)

		XLog.i("=".repeat(80))
		XLog.i("Loaded $packageName:$localClassName")

		val markwon: Markwon = Markwon.create(this)
		val featuresText = findViewById<TextView>(R.id.features_text)
		markwon.setMarkdown(featuresText, getString(R.string.features_text))

		val linksText = findViewById<TextView>(R.id.links_text)
		markwon.setMarkdown(linksText, getString(R.string.links_text))

		// Set late-init attrs
		this.sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
		this.backupSharedPreferences =
			this.getSharedPreferences("backup_prefs", Context.MODE_PRIVATE)

		XLog.i("Loading private shared preferences: ${this.sharedPreferences.all}")
		XLog.i("Loading backup shared preferences: ${this.backupSharedPreferences.all}")
		this.contextView = findViewById(R.id.activityMainRoot)
		this.toaster = Toaster(baseContext)
		refreshStickerDirPath()
		// Update UI with config
		seekBar(findViewById(R.id.iconsPerXSb), findViewById(R.id.iconsPerXLbl), "iconsPerX", 3)
		seekBar(findViewById(R.id.iconSizeSb), findViewById(R.id.iconSizeLbl), "iconSize", 80, 20)
		toggle(findViewById(R.id.showBackButton), "showBackButton", true) {}
		toggle(findViewById(R.id.showSearchButton), "showSearchButton", true) {}
		toggle(findViewById(R.id.vibrate), "vibrate", true) {}
		toggle(findViewById(R.id.vertical), "vertical") { isChecked: Boolean ->
			findViewById<SeekBar>(R.id.iconSizeSb).isEnabled = !isChecked
		}
		toggle(findViewById(R.id.restoreOnClose), "restoreOnClose", false) {}
		toggle(findViewById(R.id.scroll), "scroll", false) {}
		toggle(findViewById(R.id.insensitive_sort), "insensitiveSort", false) {}
		toggle(findViewById(R.id.pngFallback), "isPngFallback", true) {}
		toggle(findViewById(R.id.directSend), "directSend", true) {}
		toggle(findViewById(R.id.preferFps), "preferFps", true) {}
		toggle(findViewById(R.id.keyOutBackground), "keyOutBackground", false) {}
		toggle(findViewById(R.id.keyOutAi), "keyOutAi", false) { enabled ->
			// Fetch the model lazily on first enable (see AiMattor), with
			// an inline progress row (179 MB download).
			if (enabled && !com.fredhappyface.ewesticker.utilities.AiMattor.isReady()) {
				val row = findViewById<LinearLayout>(R.id.aiDownloadRow)
				val bar = findViewById<ProgressBar>(R.id.aiDownloadBar)
				val txt = findViewById<TextView>(R.id.aiDownloadTxt)
				row.visibility = View.VISIBLE
				bar.progress = 0
				txt.text = "0%"
				lifecycleScope.launch(Dispatchers.IO) {
					val ok = com.fredhappyface.ewesticker.utilities.AiMattor.ensureModel { pct: Int ->
						lifecycleScope.launch(Dispatchers.Main) {
							bar.progress = pct
							txt.text = "$pct%"
						}
					}
					withContext(Dispatchers.Main) {
						row.visibility = View.GONE
						toaster.toast(if (ok) "AI model ready" else "AI model download failed")
					}
				}
			}
		}
		toggle(findViewById(R.id.keepAlpha), "keepAlpha", true) {}
		val fitNames = resources.getStringArray(R.array.object_fit_names)
		val fitSp = findViewById<Spinner>(R.id.objectFitSp)
		fitSp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, fitNames).also {
			it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
		}
		fitSp.setSelection(this.backupSharedPreferences.getInt("objectFit", 0))
		fitSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
			override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
				backupSharedPreferences.edit().putInt("objectFit", position).apply()
				showChangedPrefText()
			}
			override fun onNothingSelected(parent: AdapterView<*>) {}
		}
		val capNames = resources.getStringArray(R.array.size_cap_names)
		val capSp = findViewById<Spinner>(R.id.sizeCapSp)
		capSp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, capNames).also {
			it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
		}
		capSp.setSelection(this.backupSharedPreferences.getInt("sizeCap", 0))
		capSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
			override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
				backupSharedPreferences.edit().putInt("sizeCap", position).apply()
				showChangedPrefText()
			}
			override fun onNothingSelected(parent: AdapterView<*>) {}
		}
		val presetNames = resources.getStringArray(R.array.sheet_preset_names)
		val presetSp = findViewById<Spinner>(R.id.presetSp)
		presetSp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, presetNames).also {
			it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
		}
		presetSp.setSelection(this.backupSharedPreferences.getInt("preset", 0))
		presetSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
			override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
				backupSharedPreferences.edit().putInt("preset", position).apply()
				showChangedPrefText()
			}
			override fun onNothingSelected(parent: AdapterView<*>) {}
		}
		seekBar(findViewById(R.id.animSizeSb), findViewById(R.id.animSizeLbl), "animSize", 512, 128)
		val centerNames = resources.getStringArray(R.array.auto_center_names)
		val centerSp = findViewById<Spinner>(R.id.autoCenterSp)
		centerSp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, centerNames).also {
			it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
		}
		centerSp.setSelection(this.backupSharedPreferences.getInt("autoCenter", 0))
		centerSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
			override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
				backupSharedPreferences.edit().putInt("autoCenter", position).apply()
				showChangedPrefText()
			}
			override fun onNothingSelected(parent: AdapterView<*>) {}
		}
		val speedNames = resources.getStringArray(R.array.play_speed_names)
		val speedSp = findViewById<Spinner>(R.id.playSpeedSp)
		speedSp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, speedNames).also {
			it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
		}
		val speedValues = floatArrayOf(0.5f, 1f, 1.5f, 2f)
		speedSp.setSelection(speedValues.indexOfFirst { it == this.backupSharedPreferences.getFloat("playSpeed", 1f) }.takeIf { it >= 0 } ?: 1)
		speedSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
			override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
				backupSharedPreferences.edit().putFloat("playSpeed", speedValues[position]).apply()
				showChangedPrefText()
			}
			override fun onNothingSelected(parent: AdapterView<*>) {}
		}

		val versionText: TextView = findViewById(R.id.versionText)
		var version = getString(R.string.version_text)
		try {
			val packageInfo = packageManager.getPackageInfo(packageName, 0)
			version = packageInfo.versionName ?: version
		} catch (_: PackageManager.NameNotFoundException) {
		}

		versionText.text = version
		XLog.i("Version: $version")

	}

	/**
	 * Handles ACTION_OPEN_DOCUMENT_TREE result and adds stickerDirPath, lastUpdateDate to
	 * this.sharedPreferences and resets recentCache, compatCache
	 */
	private val chooseDirResultLauncher =
		registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
			if (result.resultCode == Activity.RESULT_OK) {
				val editor = sharedPreferences.edit()
				val uri = result.data?.data
				val stickerDirPath = result.data?.data.toString()
				val contentResolver = applicationContext.contentResolver

				val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
					Intent.FLAG_GRANT_WRITE_URI_PERMISSION
				if (uri != null) {
					contentResolver.takePersistableUriPermission(uri, takeFlags)
				}

				editor.putString("stickerDirPath", stickerDirPath)
				editor.putString("lastUpdateDate", Calendar.getInstance().time.toString())
				editor.putString("recentCache", "")
				editor.putString("compatCache", "")
				editor.apply()
				refreshStickerDirPath()
				importStickers(stickerDirPath)
			}
		}

	private val saveFileLauncher =
		registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
			if (result.resultCode == RESULT_OK) {
				result.data?.data?.also { uri ->
					val dateFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)
					val currentDate = Date()
					val logFileName = dateFormatter.format(currentDate)
					val file = File(filesDir, "logs/$logFileName")
					if (file.exists()) {
						contentResolver.openOutputStream(uri)?.use { outputStream ->
							file.inputStream().use { inputStream ->
								inputStream.copyTo(outputStream)
							}
						}
					}
				}
			}
		}

	/**
	 * Called on button press to launch settings
	 *
	 * @param ignoredView: View
	 */
	fun enableKeyboard(ignoredView: View) {
		val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
		startActivity(intent)
	}

	/**
	 * Called on button press to choose a new directory
	 *
	 * @param ignoredView: View
	 */
	fun chooseDir(ignoredView: View) {
		val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
		intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		chooseDirResultLauncher.launch(intent)
	}

	/**
	 * Called on button press to save logs
	 *
	 * @param ignoredView: View
	 */
	fun saveLogs(ignoredView: View) {
		val saveIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
			addCategory(Intent.CATEGORY_OPENABLE)
			type = "text/plain"
			putExtra(Intent.EXTRA_TITLE, "ewesticker.log")
		}
		saveFileLauncher.launch(saveIntent)
	}

	/**
	 * reloadStickers
	 *
	 * Call this function when a user taps the reload stickers button. If we have a set stickerDirPath, call importStickers()
	 *
	 * @param ignoredView: View
	 */
	fun reloadStickers(ignoredView: View) {
		val stickerDirPath = this.sharedPreferences.getString(
			"stickerDirPath",
			null,
		)
		if (stickerDirPath != null) {
			importStickers(stickerDirPath)
		} else {
			this.toaster.toast(
				getString(R.string.imported_034),
			)
		}
	}

	/**
	 * Called on button press: downloads the sticker behind a link into the
	 * "web" pack (direct media, or a Giphy/Tenor page's og:image/og:video).
	 *
	 * @param ignoredView: View
	 */
	fun addFromUrl(ignoredView: View) {
		val field = findViewById<android.widget.EditText>(R.id.urlStickerEt)
		val url = field.text.toString()
		val button = findViewById<Button>(R.id.urlStickerBtn)
		button.isEnabled = false
		lifecycleScope.launch(Dispatchers.IO) {
			val result = com.fredhappyface.ewesticker.utilities.UrlStickerImporter.import(applicationContext, url)
			withContext(Dispatchers.Main) {
				button.isEnabled = true
				when (result) {
					is com.fredhappyface.ewesticker.utilities.UrlStickerImporter.Result.Ok -> {
						field.text.clear()
						toaster.toast(getString(R.string.url_sticker_added))
					}
					is com.fredhappyface.ewesticker.utilities.UrlStickerImporter.Result.Failed -> {
						toaster.toast(getString(R.string.url_sticker_failed, result.reason))
					}
				}
			}
		}
	}

	/** Import files from storage to internal directory */
	private fun importStickers(stickerDirPath: String) {
		toaster.toast(getString(R.string.imported_010))
		val button = findViewById<Button>(R.id.updateStickerPackInfoBtn)
		val button2 = findViewById<Button>(R.id.reloadStickerPackInfoBtn)
		val progressBar = findViewById<LinearProgressIndicator>(R.id.linearProgressIndicator)
		button.isEnabled = false
		button2.isEnabled = false

		lifecycleScope.launch(Dispatchers.IO) {
			val totalStickers =
				StickerImporter(baseContext, toaster, progressBar).importStickers(stickerDirPath)
				// Record what was just synced so the keyboard does not re-sync the same folder.
				val sig = StickerImporter(baseContext, toaster, null).signature(stickerDirPath)
				backupSharedPreferences.edit().putString("syncSig", sig).apply()

			withContext(Dispatchers.Main) {
				if (toaster.messages.size > 0) {
					toaster.toastOnMessages()
				} else {
					toaster.toast(getString(R.string.imported_020, totalStickers))
				}

				val editor = sharedPreferences.edit()
				editor.putInt("numStickersImported", totalStickers)
				editor.apply()
				refreshStickerDirPath()
				button.isEnabled = true
				button2.isEnabled = true
			}
		}
	}

	/**
	 * Add toggle logic for each toggle/ checkbox in the layout
	 *
	 * @param compoundButton CompoundButton
	 * @param sharedPrefKey String - Id/Key of the SharedPreferences to update
	 * @param sharedPrefDefault Boolean - default value (default=false)
	 * @param callback (Boolean) -> Unit - Add custom behaviour with a callback - for instance to
	 * disable some options
	 */
	private fun toggle(
		compoundButton: CompoundButton,
		sharedPrefKey: String,
		sharedPrefDefault: Boolean = false,
		callback: (Boolean) -> Unit,
	) {
		compoundButton.isChecked =
			this.backupSharedPreferences.getBoolean(sharedPrefKey, sharedPrefDefault)
		callback(compoundButton.isChecked)
		compoundButton.setOnCheckedChangeListener { _: CompoundButton?, isChecked: Boolean ->
			showChangedPrefText()
			callback(compoundButton.isChecked)
			val editor = this.backupSharedPreferences.edit()
			editor.putBoolean(sharedPrefKey, isChecked)
			editor.apply()
		}
	}

	/**
	 * Add seekbar logic for each seekbar in the layout
	 *
	 * @param seekBar SeekBar
	 * @param seekBarLabel TextView - the label with a value updated when the progress is changed
	 * @param sharedPrefKey String - Id/Key of the SharedPreferences to update
	 * @param sharedPrefDefault Int - default value
	 * @param multiplier Int - multiplier (used to update SharedPreferences and set the
	 * seekBarLabel)
	 */
	private fun seekBar(
		seekBar: SeekBar,
		seekBarLabel: TextView,
		sharedPrefKey: String,
		sharedPrefDefault: Int,
		multiplier: Int = 1,
	) {
		seekBarLabel.text =
			this.backupSharedPreferences.getInt(sharedPrefKey, sharedPrefDefault).toString()
		seekBar.progress =
			this.backupSharedPreferences.getInt(sharedPrefKey, sharedPrefDefault) / multiplier
		seekBar.setOnSeekBarChangeListener(
			object : OnSeekBarChangeListener {
				var progressMultiplier = sharedPrefDefault
				override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
					progressMultiplier = progress * multiplier
					seekBarLabel.text = progressMultiplier.toString()
				}

				override fun onStartTrackingTouch(seekBar: SeekBar) {}
				override fun onStopTrackingTouch(seekBar: SeekBar) {
					val editor = backupSharedPreferences.edit()
					editor.putInt(sharedPrefKey, progressMultiplier)
					editor.apply()
					showChangedPrefText()
				}
			},
		)
	}

	/** Reads saved sticker dir path from preferences */
	private fun refreshStickerDirPath() {
		findViewById<TextView>(R.id.stickerPackInfoPath).text =
			this.sharedPreferences.getString(
				"stickerDirPath", resources.getString(R.string.update_sticker_pack_info_path),
			)
		findViewById<TextView>(R.id.stickerPackInfoDate).text =
			this.sharedPreferences.getString(
				"lastUpdateDate", resources.getString(R.string.update_sticker_pack_info_date),
			)
		findViewById<TextView>(R.id.stickerPackInfoTotal).text =
			this.sharedPreferences.getInt("numStickersImported", 0).toString()
	}

	/** Reusable function to warn about changing preferences */
	private fun showChangedPrefText() {
		this.toaster.toast(
			getString(R.string.pref_000),
		)
	}
}
