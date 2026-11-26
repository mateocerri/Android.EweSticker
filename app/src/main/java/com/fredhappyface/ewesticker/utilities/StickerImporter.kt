package com.fredhappyface.ewesticker.utilities

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.documentfile.provider.DocumentFile
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.R

import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

private const val MAX_FILES = 4096
private const val MAX_PACK_SIZE = 128
private const val BUFFER_SIZE = 64 * 1024 // 64 KB

/** Library layout shared by the importer, URL importer and keyboard. */
object StickerLibrary {
	/** Live packs: one directory per pack under filesDir/stickers. */
	const val LIVE_DIR = "stickers"
	/** Built here, then swapped in so the keyboard never sees a half-copied library. */
	const val STAGING_DIR = "stickers_staging"
	/** Pack that URL imports land in. Survives folder re-imports. */
	const val WEB_PACK = "web"
	/** Written after every library change; the keyboard reloads when it moves. */
	const val STAMP_FILE = ".stamp"

	/** Serializes library writers (folder import, URL import, auto-sync). */
	val lock = Mutex()

	fun liveDir(context: Context): File = File(context.filesDir, LIVE_DIR)

	fun stamp(context: Context): Long = File(liveDir(context), STAMP_FILE).lastModified()

	fun touchStamp(context: Context) {
		val dir = liveDir(context)
		dir.mkdirs()
		File(dir, STAMP_FILE).writeText(System.currentTimeMillis().toString())
	}
}

/**
 * The StickerImporter class includes a helper function to import stickers from a user-selected
 * stickerDirPath (see importStickers). The class requires the application baseContext and an
 * instance of Toaster (in turn requiring the application baseContext)
 *
 * @property context: application baseContext
 * @property toaster: an instance of Toaster (used to store an error state for later reporting to the
 * user)
 * @property progressBar: LinearProgressIndicator that we update as we import stickers (null when
 * running headless, e.g. the keyboard's background sync)
 */
class StickerImporter(
	private val context: Context,
	private val toaster: Toaster,
	private val progressBar: LinearProgressIndicator?,
) {
	private val supportedMimes = Utils.getSupportedMimes()
	private val packSizes: MutableMap<String, Int> = mutableMapOf()
	private var detectedStickers = 0
	private var totalStickers = 0
	private lateinit var stagingDir: File

	private val mainHandler = Handler(Looper.getMainLooper())

	private fun updateProgressBar(currentProgress: Int, totalStickers: Int) {
		val progressPercentage = (currentProgress.toFloat() / totalStickers.toFloat()) * 100
		progressBar?.progress = progressPercentage.toInt()
	}

	/**
	 * Copies stickers from a stickerDirPath to the application internal storage for access later
	 * on by the keyboard. Copies into a staging folder and swaps it in at the end, so the live
	 * library is never empty while an import runs. The URL pack is carried over.
	 *
	 * @param stickerDirPath a URI to the stickers directory to import into EweSticker
	 */
	suspend fun importStickers(stickerDirPath: String): Int = StickerLibrary.lock.withLock {
		XLog.i("Importing $stickerDirPath into staging...")
		stagingDir = File(context.filesDir, StickerLibrary.STAGING_DIR)
		stagingDir.deleteRecursively()
		stagingDir.mkdirs()
		withContext(Dispatchers.Main) {
			progressBar?.visibility = View.VISIBLE
			progressBar?.isIndeterminate = true
		}

		XLog.i("Walking $stickerDirPath...")
		val leafNodes = fileWalk(DocumentFile.fromTreeUri(context, Uri.parse(stickerDirPath)))
		if (leafNodes.size > MAX_FILES) {
			XLog.w("Found more than $MAX_FILES stickers, notify user")
			toaster.setMessage(context.getString(R.string.imported_031, MAX_FILES))
		}

		withContext(Dispatchers.Main) {
			progressBar?.isIndeterminate = false
		}

		// Perform concurrent file copy operations
		XLog.i("Perform concurrent file copy operations...")
		withContext(Dispatchers.IO) {
			leafNodes.take(MAX_FILES).mapIndexed { index, file ->
				async {
					importSticker(file)
					mainHandler.post {
						updateProgressBar(index + 1, leafNodes.size)
					}
				}
			}.awaitAll()
		}

		withContext(Dispatchers.Main) {
			progressBar?.visibility = View.GONE
		}

		swapIn()
		XLog.i("Copied $totalStickers / $detectedStickers")

		return totalStickers
	}

	/** Replace the live library with the staging one, keeping the URL pack. */
	private fun swapIn() {
		val live = StickerLibrary.liveDir(context)
		val web = File(live, StickerLibrary.WEB_PACK)
		if (web.isDirectory) {
			web.renameTo(File(stagingDir, StickerLibrary.WEB_PACK))
		}
		live.deleteRecursively()
		if (!stagingDir.renameTo(live)) {
			XLog.e("Could not swap staging library into place")
			return
		}
		StickerLibrary.touchStamp(context)
	}

	/**
	 * Cheap fingerprint of a sticker folder (names, sizes, modification times) without copying.
	 * The keyboard compares it with the last synced one to decide whether a sync is needed.
	 */
	suspend fun signature(stickerDirPath: String): String = withContext(Dispatchers.IO) {
		val files = fileWalk(DocumentFile.fromTreeUri(context, Uri.parse(stickerDirPath)))
		val digest = MessageDigest.getInstance("SHA-1")
		files.map { "${it.uri}|${it.length()}|${it.lastModified()}" }
			.sorted()
			.forEach { digest.update(it.toByteArray()) }
		digest.digest().joinToString("") { "%02x".format(it) }
	}

	/**
	 * Copies stickers from source to the staging directory
	 *
	 * @param sticker sticker to copy over
	 *
	 * @return 1 if sticker imported successfully else 0
	 */
	private suspend fun importSticker(sticker: DocumentFile) {
		val parentDir = sticker.parentFile?.name ?: "__default__"
		val packSize = packSizes[parentDir] ?: 0
		if (packSize > MAX_PACK_SIZE) {
			XLog.w("Found more than $MAX_PACK_SIZE stickers in '$parentDir', notify user")
			toaster.setMessage(context.getString(R.string.imported_032, MAX_PACK_SIZE, parentDir))
			return
		}
		if (sticker.type !in supportedMimes) {
			XLog.w("'$parentDir/${sticker.name}' is not a supported mimetype (${sticker.type}), notify user")
			toaster.setMessage(
				context.getString(
					R.string.imported_033,
					sticker.type,
					parentDir,
					sticker.name
				)
			)
			return
		}
		packSizes[parentDir] = packSize + 1

		val contentResolver = context.contentResolver
		try {
			val inputStream = contentResolver.openInputStream(sticker.uri)
			if (inputStream != null) {
				val destSticker = File(stagingDir, "$parentDir/${sticker.name}")
				destSticker.parentFile?.mkdirs()

				withContext(Dispatchers.IO) {
					inputStream.buffered(BUFFER_SIZE).use { input ->
						destSticker.outputStream().buffered(BUFFER_SIZE).use { output ->
							input.copyTo(output)
						}
					}
				}
				withContext(Dispatchers.IO) {
					inputStream.close()
				}
				totalStickers++
			}
		} catch (e: IOException) {
			XLog.e("There was an IOException when copying '${parentDir}/${sticker.name}'!")
			XLog.e(e)
		}
	}

	/**
	 * Get a MutableSet of DocumentFiles from a root node
	 *
	 * @param rootNode parent dir to get all files from
	 * @return MutableSet<DocumentFile> set of files
	 */
	private fun fileWalk(rootNode: DocumentFile?): Set<DocumentFile> {
		val leafNodes = mutableSetOf<DocumentFile>()
		val stack = ArrayDeque<DocumentFile?>()

		rootNode?.let { stack.addLast(it) }

		while (stack.isNotEmpty() && leafNodes.size < MAX_FILES) {
			val currentFile = stack.removeLast()

			currentFile?.listFiles()?.forEach { file ->
				if (file.isFile) {
					leafNodes.add(file)
					detectedStickers++

					if (leafNodes.size > MAX_FILES + 1) {
						XLog.w("Found more than ${MAX_FILES + 1} stickers, so returning early")
						return leafNodes
					}
				} else if (file.isDirectory) {
					stack.addLast(file)
				}
			}
		}
		return leafNodes
	}
}
